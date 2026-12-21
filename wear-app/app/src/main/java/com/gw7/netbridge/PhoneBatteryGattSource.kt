package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CCCD_UUID
import java.util.UUID

/** Optional Battery Service client. Access is serialized on the KeepAlive main handler. */
@SuppressLint("MissingPermission")
internal class PhoneBatteryGattSource(
    private val handler: Handler,
    private val activeGatt: () -> BluetoothGatt?,
    private val canStartGattOp: () -> Boolean,
    private val updateLevel: (Int?) -> Unit,
    private val onOpFinished: () -> Unit,
    private val isInteractive: () -> Boolean = { true },
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val attTimeoutMs: Long = ATT_TIMEOUT_MS,
    private val maxDeferrals: Int = MAX_DEFERRALS,
    private val refreshIntervalMs: Long = PERIODIC_REFRESH_MS
) {
    private enum class Operation { SUBSCRIBE, READ }

    private class Link(
        val gatt: BluetoothGatt,
        val levelCharacteristic: BluetoothGattCharacteristic,
        val cccd: BluetoothGattDescriptor?
    ) {
        var next: Operation? = if (cccd != null) Operation.SUBSCRIBE else Operation.READ
        var deferrals = 0
        var localNotifications = false
        var subscribed = false
        var subscribeAttempted = false
        var readRetries = 0
        var level: Int? = null
        var notifyVersion = 0
        var initialReadDone = false
    }

    private class Pending(val link: Link, val operation: Operation, val notifyVersion: Int)

    private var link: Link? = null
    private var pending: Pending? = null
    private var timeoutCooldownGatt: BluetoothGatt? = null
    private var timeoutCooldownUntilMs: Long = 0L
    private var consecutiveTimeouts: Int = 0
    private val pumpTask = Runnable { pump() }
    private val retryReadTask = Runnable {
        val current = link ?: return@Runnable
        if (!isBusy && current.next == null) {
            current.next = Operation.READ
            pump()
        }
    }
    private val periodicRefreshTask = Runnable {
        if (isInteractive() || link?.subscribed == false) requestRefresh()
    }
    private val timeoutTask = Runnable {
        pending?.let {
            Log.w(TAG, "Battery Service ${it.operation} callback timed out")
            consecutiveTimeouts++
            timeoutCooldownGatt = it.link.gatt
            timeoutCooldownUntilMs = clockMs() + if (consecutiveTimeouts >= MAX_CONSECUTIVE_TIMEOUTS) {
                BACKGROUND_REFRESH_MS
            } else TIMEOUT_COOLDOWN_MS
            if (it.operation == Operation.SUBSCRIBE && link === it.link) {
                disableLocalNotifications(it.link)
                it.link.subscribeAttempted = true
                // Fall back to direct characteristic reads if CCCD write stalls.
                it.link.next = Operation.READ
            }
            finishOperation()
            if (link === it.link && !it.link.subscribed) schedulePeriodicRefresh()
        }
    }

    val isBusy: Boolean get() = pending != null

    fun prepare(gatt: BluetoothGatt) {
        if (link != null || gatt !== activeGatt() || !isBonded(gatt)) return
        if (isInTimeoutCooldown(gatt)) return
        val candidates = gatt.services.filter { it.uuid == SERVICE }.asReversed()
            .flatMap { it.characteristics.filter { ch -> ch.uuid == LEVEL }.asReversed() }
        val characteristic = candidates.firstOrNull { ch ->
            (ch.properties and READ_NOTIFY_MASK == READ_NOTIFY_MASK) && ch.getDescriptor(CCCD_UUID) != null
        } ?: candidates.firstOrNull { ch ->
            ch.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0
        } ?: run {
            Log.d(TAG, "Battery Service 0x180F/0x2A19 not exposed")
            return
        }
        val cccd = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            characteristic.getDescriptor(CCCD_UUID)
        } else {
            null
        }
        link = Link(gatt, characteristic, cccd)
        Log.i(TAG, "Prepared Battery Service (mode=${if (cccd != null) "notify+read" else "read-only"})")
        handler.post(pumpTask)
    }

    fun requestRefresh() {
        val gatt = activeGatt() ?: return
        val current = link
        if (current == null) {
            clearCooldownIfMatches(gatt)
            prepare(gatt)
            return
        }
        if (current.gatt !== gatt || !isBonded(current.gatt)) return
        clearCooldownIfMatches(gatt)
        if (isBusy) return
        handler.removeCallbacks(retryReadTask)
        if (current.next == null) {
            current.next = if (current.cccd != null && !current.subscribeAttempted && !current.subscribed) {
                Operation.SUBSCRIBE
            } else {
                Operation.READ
            }
        }
        handler.removeCallbacks(pumpTask)
        handler.post(pumpTask)
    }

    fun onGattIdle() {
        val current = link ?: return
        if (!isBusy && current.next != null && canStartGattOp()) {
            handler.removeCallbacks(pumpTask)
            handler.post(pumpTask)
        }
    }

    fun onScreenOff() {
        handler.removeCallbacks(periodicRefreshTask)
        if (link?.subscribed == false) handler.postDelayed(periodicRefreshTask, BACKGROUND_REFRESH_MS)
    }

    fun onBondStateChanged(device: BluetoothDevice) {
        val current = link
        if (current != null) {
            if (current.gatt.device == device && !isBonded(current.gatt)) invalidate()
            return
        }
        val gatt = activeGatt() ?: return
        if (gatt.device == device && isBonded(gatt)) {
            clearCooldownIfMatches(gatt)
            prepare(gatt)
        }
    }

    fun invalidate() {
        handler.removeCallbacks(pumpTask)
        handler.removeCallbacks(retryReadTask)
        handler.removeCallbacks(periodicRefreshTask)
        val obsolete = link ?: return
        link = null
        disableLocalNotifications(obsolete)
        if (obsolete.level != null) updateLevel(null)
        // Leave any submitted operation fenced until its callback or deadline.
    }

    fun clear() {
        invalidate()
        handler.removeCallbacks(timeoutTask)
        pending = null
        timeoutCooldownGatt = null
        timeoutCooldownUntilMs = 0L
        consecutiveTimeouts = 0
    }

    fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int): Boolean {
        val submitted = pending ?: return false
        val current = submitted.link
        val matchesDescriptor = descriptor === current.cccd ||
            (descriptor.uuid == CCCD_UUID && descriptor.characteristic?.uuid == LEVEL)
        if (gatt !== current.gatt || !matchesDescriptor || submitted.operation != Operation.SUBSCRIBE) {
            return false
        }
        consecutiveTimeouts = 0
        if (current === link) {
            current.subscribeAttempted = true
            if (status == BluetoothGatt.GATT_SUCCESS && isBonded(gatt)) {
                current.subscribed = true
                current.next = Operation.READ
            } else {
                Log.w(TAG, "Battery Service subscription failed (status=$status); falling back to direct reads")
                disableLocalNotifications(current)
                current.next = Operation.READ
            }
        }
        finishOperation()
        return true
    }

    fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int
    ): Boolean {
        val submitted = pending ?: return false
        val current = submitted.link
        val matchesChar = characteristic === current.levelCharacteristic ||
            (characteristic.uuid == LEVEL && characteristic.service?.uuid == SERVICE)
        if (gatt !== current.gatt || !matchesChar || submitted.operation != Operation.READ) return false
        consecutiveTimeouts = 0
        if (current === link) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handler.removeCallbacks(retryReadTask)
                current.readRetries = 0
                current.initialReadDone = true
                // Ignore a stale read if a newer notification arrived while the read was in flight.
                if (current.notifyVersion == submitted.notifyVersion) {
                    acceptValue(current, value, confirmRead = true)
                }
                schedulePeriodicRefresh()
            } else {
                Log.w(TAG, "Battery Service read failed (status=$status, retries=${current.readRetries})")
                if (current.readRetries < MAX_READ_RETRIES && isBonded(gatt)) {
                    val delayMs = READ_RETRY_DELAYS_MS[current.readRetries++]
                    handler.removeCallbacks(retryReadTask)
                    handler.postDelayed(retryReadTask, delayMs)
                } else schedulePeriodicRefresh()
            }
        }
        finishOperation()
        return true
    }

    fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean {
        val current = link ?: return false
        val matchesChar = characteristic === current.levelCharacteristic ||
            (characteristic.uuid == LEVEL && characteristic.service?.uuid == SERVICE)
        if (gatt !== current.gatt || !matchesChar) return false
        if (current.subscribed) {
            current.notifyVersion++
            current.initialReadDone = true
            acceptValue(current, value)
            schedulePeriodicRefresh()
        }
        return true
    }

    private fun pump() {
        val current = link ?: return
        val operation = current.next ?: return
        if (isBusy || current.gatt !== activeGatt()) return
        if (isInTimeoutCooldown(current.gatt)) {
            handler.removeCallbacks(pumpTask)
            handler.postDelayed(pumpTask, (timeoutCooldownUntilMs - clockMs()).coerceAtLeast(1L))
            return
        }
        if (!isBonded(current.gatt)) {
            invalidate()
            return
        }
        if (!canStartGattOp()) {
            if (current.deferrals++ < maxDeferrals) handler.postDelayed(pumpTask, SETUP_DEFER_MS)
            else {
                current.next = null
                current.deferrals = 0
                schedulePeriodicRefresh()
            }
            return
        }
        current.next = null
        current.deferrals = 0
        if (operation == Operation.READ && !current.initialReadDone && current.level != null) {
            schedulePeriodicRefresh()
            return
        }
        val started = try {
            when (operation) {
                Operation.SUBSCRIBE -> {
                    current.subscribeAttempted = true
                    subscribe(current)
                }
                Operation.READ -> current.gatt.readCharacteristic(current.levelCharacteristic)
            }
        } catch (error: RuntimeException) {
            Log.d(TAG, "Battery Service ${operation.name} failed", error)
            false
        }
        if (started) {
            pending = Pending(current, operation, current.notifyVersion)
            handler.postDelayed(timeoutTask, attTimeoutMs)
        } else if (operation == Operation.SUBSCRIBE) {
            Log.w(TAG, "Battery Service subscribe() returned false; falling back to direct reads")
            disableLocalNotifications(current)
            current.next = Operation.READ
            handler.postDelayed(pumpTask, SETUP_DEFER_MS)
        } else schedulePeriodicRefresh()
    }

    @Suppress("DEPRECATION")
    private fun subscribe(current: Link): Boolean {
        val cccd = current.cccd ?: return false
        current.localNotifications = current.gatt.setCharacteristicNotification(current.levelCharacteristic, true)
        if (!current.localNotifications) return false
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            current.gatt.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.value = value
            current.gatt.writeDescriptor(cccd)
        }
    }

    private fun disableLocalNotifications(current: Link) {
        if (!current.localNotifications) return
        current.localNotifications = false
        runCatching { current.gatt.setCharacteristicNotification(current.levelCharacteristic, false) }
    }

    private fun acceptValue(current: Link, value: ByteArray, confirmRead: Boolean = false) {
        if (!isBonded(current.gatt)) {
            invalidate()
            return
        }
        val level = value.singleOrNull()?.toInt()?.and(0xff) ?: return
        // A fresh read restores GATT priority after a stale sample fell back to UIKit.
        if (level > 100 || (!confirmRead && current.level == level)) return
        current.level = level
        updateLevel(level)
    }

    private fun finishOperation() {
        handler.removeCallbacks(timeoutTask)
        pending = null
        onOpFinished()
        if (link?.next != null && !isInTimeoutCooldown(link?.gatt)) {
            handler.post(pumpTask)
        }
    }

    private fun schedulePeriodicRefresh() {
        handler.removeCallbacks(periodicRefreshTask)
        if (refreshIntervalMs <= 0L || link == null) return
        if (isInteractive()) handler.postDelayed(periodicRefreshTask, refreshIntervalMs)
        else if (link?.subscribed == false) handler.postDelayed(periodicRefreshTask, BACKGROUND_REFRESH_MS)
    }

    private fun isInTimeoutCooldown(gatt: BluetoothGatt?): Boolean =
        gatt != null && gatt === timeoutCooldownGatt && clockMs() < timeoutCooldownUntilMs

    private fun clearCooldownIfMatches(gatt: BluetoothGatt) {
        if (gatt === timeoutCooldownGatt && consecutiveTimeouts < MAX_CONSECUTIVE_TIMEOUTS) {
            timeoutCooldownGatt = null
            timeoutCooldownUntilMs = 0L
        }
    }

    private fun isBonded(gatt: BluetoothGatt): Boolean =
        runCatching { gatt.device?.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)

    companion object {
        val SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        private const val READ_NOTIFY_MASK =
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY
        private const val TAG = "PhoneBatteryGatt"
        private const val ATT_TIMEOUT_MS = 1_500L
        private const val SETUP_DEFER_MS = 500L
        private const val MAX_DEFERRALS = 12
        private const val MAX_READ_RETRIES = 3
        private val READ_RETRY_DELAYS_MS = longArrayOf(1_500L, 3_000L, 5_000L)
        private const val TIMEOUT_COOLDOWN_MS = 15_000L
        private const val MAX_CONSECUTIVE_TIMEOUTS = 3
        private const val BACKGROUND_REFRESH_MS = 180_000L
        private const val PERIODIC_REFRESH_MS = 60_000L
    }
}
