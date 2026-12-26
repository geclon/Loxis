package com.gw7.netbridge

import com.gw7.netbridge.health.sync.HealthGatt
import com.gw7.netbridge.health.sync.HealthWatchSync
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.UUID

internal fun watchBatteryPercent(level: Int, scale: Int): Int? {
    if (scale <= 0 || level !in 0..scale) return null
    return ((level * 100L + scale / 2) / scale).toInt()
}

/** Bluetooth SIG Battery Service on the existing watch GATT link. No advertising or new connection. */
@SuppressLint("MissingPermission")
internal class WatchBatteryServer(
    private val context: Context,
    private val onHealthMailboxActivity: () -> Unit = {}
) {
    // openGattServer can block. Keep registration, callbacks and closing off the KeepAlive thread.
    private val thread = HandlerThread("Watch battery GATT").apply { start() }
    private val handler = Handler(thread.looper)
    private val subscriptions by lazy { context.getSharedPreferences("battery_cccd", Context.MODE_PRIVATE) }
    private val healthSyncWakeLock by lazy {
        context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Loxis:HealthSync")
            ?.apply { setReferenceCounted(false) }
    }
    private val releaseHealthLock = Runnable { runCatching { if (healthSyncWakeLock?.isHeld == true) healthSyncWakeLock?.release() } }
    private var lastHealthActivityElapsed = 0L
    private var current: Session? = null
    private var percent: Int? = null

    private fun markHealthActivity(notifyBurst: Boolean = true) {
        handler.removeCallbacks(releaseHealthLock)
        runCatching { healthSyncWakeLock?.acquire(15_000L) }
        handler.postDelayed(releaseHealthLock, 2_000L)
        if (notifyBurst) {
            val now = SystemClock.elapsedRealtime()
            if (lastHealthActivityElapsed == 0L || now - lastHealthActivityElapsed !in 0L until 2_000L) {
                lastHealthActivityElapsed = now
                onHealthMailboxActivity()
            }
        }
    }

    private fun releaseHealthActivity() {
        handler.removeCallbacks(releaseHealthLock)
        runCatching { if (healthSyncWakeLock?.isHeld == true) healthSyncWakeLock?.release() }
    }

    fun start(manager: BluetoothManager) {
        handler.post {
            if (current != null) return@post
            val session = Session()
            current = session
            try {
                session.server = manager.openGattServer(context, session)
                if (session.server?.addService(session.service) != true) {
                    Log.w(TAG, "Battery Service registration rejected")
                    close()
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Cannot open Battery Service", e)
                close()
            }
        }
    }

    fun stop() {
        handler.post { close() }
    }

    fun destroy() {
        stop()
        thread.quitSafely()
    }

    private fun close() {
        releaseHealthActivity()
        val old = current
        current = null
        runCatching { old?.server?.close() }
    }

    fun update(value: Int) {
        handler.post {
            if (percent == value) return@post
            percent = value
            current?.let { session -> session.active.toList().forEach(session::notifyLevel) }
        }
    }

    fun forget(device: BluetoothDevice) {
        handler.post {
            subscriptions.edit().remove(device.address).apply()
            current?.remove(device)
        }
    }

    // Bonded clients may cache their CCCD across reconnections and never write it again.
    fun resumeSubscription(device: BluetoothDevice) {
        handler.post {
            current?.resume(device)
        }
    }

    private inner class Session : BluetoothGattServerCallback() {
        var server: BluetoothGattServer? = null
        val service = batteryService()
        private val healthService = HealthGatt.service()
        private val level = service.getCharacteristic(BATTERY_LEVEL)
        val active = mutableSetOf<BluetoothDevice>()
        private val pending = linkedSetOf<BluetoothDevice>()
        private val healthMtus = mutableMapOf<BluetoothDevice,Int>()
        override fun onMtuChanged(device:BluetoothDevice,mtu:Int) = dispatch {healthMtus[device]=mtu.coerceIn(23,517)}
        private var inFlight: BluetoothDevice? = null
        private var ready = false
        private var pendingResume: BluetoothDevice? = null

        private fun dispatch(action: () -> Unit) {
            handler.post {
                if (current !== this) return@post
                try {
                    action()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Battery Service request failed", e)
                }
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) = dispatch {
            if (service.uuid == HealthGatt.serviceId) return@dispatch
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Battery Service unavailable: status=$status")
                close()
            } else {
                Log.i(TAG, "Battery Service ready")
                ready = true
                pendingResume?.let(::resume)
                pendingResume = null
                // Do not tear down the existing battery service if this optional registration fails.
                runCatching { server?.addService(healthService) }
            }
        }

        private fun bonded(device: BluetoothDevice) =
            runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)

        private fun subscribed(device: BluetoothDevice) = subscriptions.getBoolean(device.address, false)

        fun resume(device: BluetoothDevice) {
            if (!ready) pendingResume = device
            else if (subscribed(device) && bonded(device) && active.add(device)) notifyLevel(device)
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = dispatch {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) { releaseHealthActivity(); healthMtus.remove(device); remove(device) }
        }

        fun remove(device: BluetoothDevice) {
            active.remove(device)
            pending.remove(device)
            if (pendingResume == device) pendingResume = null
            if (inFlight == device) {
                inFlight = null
                drain()
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
        ) = dispatch {
            if (characteristic.uuid == HealthGatt.mailbox) {
                val isBonded = bonded(device)
                val data = if (isBonded && characteristic.service?.uuid == HealthGatt.serviceId)
                    runCatching { HealthWatchSync.read(context,device.address,healthMtus[device],offset) }.getOrNull() else null
                if (data != null && data.contentEquals(byteArrayOf(0))) releaseHealthActivity()
                else if (isBonded && data != null) markHealthActivity()
                respondRead(device,requestId,offset,data)
                return@dispatch
            }
            val value = percent?.let { byteArrayOf(it.toByte()) }
            respondRead(device, requestId, offset, value)
            if (offset == 0 && value != null && bonded(device)) Log.d(TAG, "Battery Level read")
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId:Int, characteristic:BluetoothGattCharacteristic,
            preparedWrite:Boolean, responseNeeded:Boolean, offset:Int, value:ByteArray) = dispatch {
            val isBonded = bonded(device)
            if (isBonded && characteristic.uuid == HealthGatt.mailbox && characteristic.service?.uuid == HealthGatt.serviceId) {
                markHealthActivity()
            }
            val ok = responseNeeded && !preparedWrite && offset==0 && isBonded && characteristic.uuid==HealthGatt.mailbox &&
                characteristic.service?.uuid==HealthGatt.serviceId && runCatching { HealthWatchSync.control(context,device.address,value) }.getOrDefault(false)
            // ATT insufficient authorization distinguishes disabled watch consent from a link failure.
            val status = when {
                ok -> BluetoothGatt.GATT_SUCCESS
                characteristic.uuid == HealthGatt.mailbox && bonded(device) && value.contentEquals(byteArrayOf(5)) &&
                    HealthWatchSync.preflightDenied(context,device.address) -> 0x08
                else -> 0x0e // ATT unlikely error
            }
            if(responseNeeded) server?.sendResponse(device,requestId,status,0,null)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor
        ) = dispatch {
            respondRead(device, requestId, offset, if (subscribed(device)) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        }

        private fun respondRead(device: BluetoothDevice, id: Int, offset: Int, bytes: ByteArray?) {
            val status = when {
                !bonded(device) -> BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                bytes == null -> BluetoothGatt.GATT_FAILURE
                offset !in 0..bytes.size -> BluetoothGatt.GATT_INVALID_OFFSET
                else -> BluetoothGatt.GATT_SUCCESS
            }
            val data = if (status == BluetoothGatt.GATT_SUCCESS) bytes?.copyOfRange(offset, bytes.size) else null
            server?.sendResponse(device, id, status, offset, data)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) = dispatch {
            val status = when {
                !bonded(device) -> BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                descriptor.uuid != CCCD || preparedWrite -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
                value.size != 2 -> BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
                !value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) &&
                    !value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) ->
                    BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                else -> BluetoothGatt.GATT_SUCCESS
            }
            if (responseNeeded) server?.sendResponse(device, requestId, status, offset, null)
            if (status != BluetoothGatt.GATT_SUCCESS) return@dispatch
            val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            Log.d(TAG, "Battery notifications enabled=$enabled")
            if (enabled) {
                subscriptions.edit().putBoolean(device.address, true).apply()
                active.add(device)
                notifyLevel(device)
            } else {
                subscriptions.edit().remove(device.address).apply()
                remove(device)
            }
        }

        fun notifyLevel(device: BluetoothDevice) {
            pending.add(device)
            drain()
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) = dispatch {
            if (inFlight == device) {
                if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "Battery notification failed: status=$status")
                inFlight = null
                drain()
            }
        }

        // Android requires waiting for onNotificationSent. Coalesce changes to the latest value.
        private fun drain() {
            if (inFlight != null) return
            val bytes = byteArrayOf(percent?.toByte() ?: return)
            while (pending.isNotEmpty()) {
                val device = pending.first()
                pending.remove(device)
                if (!bonded(device)) {
                    active.remove(device)
                } else if (send(device, bytes)) {
                    inFlight = device
                    return
                } else {
                    Log.w(TAG, "Battery notification rejected")
                }
            }
        }

        @Suppress("DEPRECATION")
        private fun send(device: BluetoothDevice, bytes: ByteArray): Boolean {
            val gatt = server ?: return false
            return runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.notifyCharacteristicChanged(device, level, false, bytes) == BluetoothStatusCodes.SUCCESS
                } else {
                    level.value = bytes
                    gatt.notifyCharacteristicChanged(device, level, false)
                }
            }.getOrDefault(false)
        }
    }

    internal companion object {
        private const val TAG = "WatchBattery"
        private val BATTERY_SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        private val BATTERY_LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun batteryService() = BluetoothGattService(BATTERY_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            val level = BluetoothGattCharacteristic(
                BATTERY_LEVEL,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
            )
            level.addDescriptor(BluetoothGattDescriptor(
                CCCD, BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
            ))
            addCharacteristic(level)
        }
    }
}
