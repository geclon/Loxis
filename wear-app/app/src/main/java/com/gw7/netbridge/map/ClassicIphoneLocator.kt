package com.gw7.netbridge.map

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.CompanionAddressState
import com.gw7.netbridge.CompanionTargetResolver
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

@SuppressLint("MissingPermission")
internal object ClassicIphoneLocator {
    val MAP_MSE: UUID = UUID.fromString("00001132-0000-1000-8000-00805f9b34fb")
    val PBAP_PSE: UUID = UUID.fromString("0000112f-0000-1000-8000-00805f9b34fb")
    val PBAP_PCE: UUID = UUID.fromString("0000112e-0000-1000-8000-00805f9b34fb")
    val MAP_MNS: UUID = UUID.fromString("00001133-0000-1000-8000-00805f9b34fb")
    val HFP_AG: UUID = UUID.fromString("0000111f-0000-1000-8000-00805f9b34fb")
    private val HFP_HF: UUID = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")

    private val carKitRecords: List<Pair<String, UUID>> = listOf(
        "PBAP PCE" to PBAP_PCE,
        "MAP MNS" to MAP_MNS
    )

    internal class PassiveSdpRegistrar(
        private val records: List<Pair<String, UUID>> = carKitRecords
    ) {
        private val lock = Any()
        private val sockets = LinkedHashMap<UUID, Closeable>()

        val activeCount: Int
            get() = synchronized(lock) { sockets.size }

        fun start(openRecord: (String, UUID) -> Closeable?) {
            synchronized(lock) {
                for ((name, uuid) in records) {
                    if (sockets.containsKey(uuid)) continue
                    val handle = try {
                        openRecord(name, uuid)
                    } catch (e: IOException) {
                        Log.w("ClassicIphoneLocator", "SDP listen failed for $name ($uuid): ${e.message}")
                        null
                    } catch (e: SecurityException) {
                        Log.w("ClassicIphoneLocator", "SDP listen denied for $name ($uuid): ${e.message}")
                        null
                    }
                    if (handle != null) {
                        sockets[uuid] = handle
                        Log.i("ClassicIphoneLocator", "Published passive Car-Kit SDP record: $name ($uuid)")
                    }
                }
            }
        }

        fun stop() {
            synchronized(lock) {
                for (handle in sockets.values) {
                    runCatching { handle.close() }
                }
                sockets.clear()
            }
        }
    }

    private val passiveSdp = PassiveSdpRegistrar()

    fun startPassiveCarKitSdp(context: Context) {
        if (!canConnect(context)) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) return
        passiveSdp.start { name, uuid -> adapter.listenUsingRfcommWithServiceRecord(name, uuid) }
    }

    fun stopPassiveCarKitSdp() {
        passiveSdp.stop()
    }

    private val sessionLock = ReentrantLock()
    private val timeouts = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "Bluetooth OBEX timeout").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    fun find(
        context: Context,
        preferred: BluetoothDevice? = null,
        macOverride: String? = null,
        profile: UUID? = null
    ): BluetoothDevice? {
        if (!canConnect(context)) return null
        return try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
            selectObexDevice(adapter.bondedDevices, preferred, macOverride, profile)
        } catch (_: SecurityException) {
            null
        }
    }

    internal fun selectObexDevice(
        bonded: Set<BluetoothDevice>,
        preferred: BluetoothDevice?,
        macOverride: String?,
        profile: UUID?
    ): BluetoothDevice? {
        // The registered Wear companion address can be stale or refer to a separate LE address.
        val classic = bonded.filter { it.bondState == BluetoothDevice.BOND_BONDED && isDeviceClassicOrDual(it) }
        if (macOverride != null) {
            require(BluetoothAdapter.checkBluetoothAddress(macOverride.uppercase())) { "Invalid Bluetooth address" }
            return classic.firstOrNull { it.address.equals(macOverride, ignoreCase = true) }
        }
        val preferredBond = classic.firstOrNull { it.address == preferred?.address }
            ?: preferred?.name?.takeIf { it.isNotBlank() }?.let { name -> classic.singleOrNull { it.name == name } }
        if (preferredBond != null) return preferredBond
        val iphones = classic.filter { it.name.orEmpty().contains("iPhone", ignoreCase = true) }
        val candidates = iphones.ifEmpty { classic }
        return candidates.singleOrNull { device -> device.uuids.orEmpty().any { it.uuid == profile } }
            ?: candidates.singleOrNull { device -> device.uuids.orEmpty().any { it.uuid in iphoneProfiles } }
            ?: iphones.singleOrNull()
    }

    fun findHfp(
        bonded: Set<BluetoothDevice>,
        preferred: BluetoothDevice?,
        companionAddress: CompanionAddressState,
        unverifiedGattPeer: BluetoothDevice? = null
    ): BluetoothDevice? {
        if (companionAddress == CompanionAddressState.Unreadable) return null
        val companionMac = CompanionTargetResolver.normalizeValidMac(
            (companionAddress as? CompanionAddressState.Found)?.address
        )
        val classic = bonded.filter { it.bondState == BluetoothDevice.BOND_BONDED && isDeviceClassicOrDual(it) }
        if (companionMac != null) {
            return classic.firstOrNull { it.address.equals(companionMac, ignoreCase = true) }
                ?: classic.firstOrNull { it.address == preferred?.address }
        }
        classic.firstOrNull { it.address == preferred?.address }?.let { return it }
        preferred?.name?.let { name -> classic.singleOrNull { it.name == name } }?.let { return it }

        val gateways = classic.filter { device -> device.uuids.orEmpty().any { it.uuid == HFP_AG } }
        if (gateways.isNotEmpty()) return gateways.singleOrNull()

        return classic.singleOrNull { device -> device.uuids.orEmpty().any { it.uuid in iphoneProfiles } }
            ?: classic.singleOrNull { it.name.orEmpty().contains("iphone", ignoreCase = true) }
            // With no SDP records, the GATT peer can corroborate a single Classic bond.
            ?: classic.singleOrNull()?.takeIf { it.uuids.isNullOrEmpty() && it.address == unverifiedGattPeer?.address }
    }

    fun isDeviceClassicOrDual(device: BluetoothDevice): Boolean = when (device.type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC, BluetoothDevice.DEVICE_TYPE_DUAL -> true
        BluetoothDevice.DEVICE_TYPE_UNKNOWN -> device.uuids.orEmpty().any {
            it.uuid == HFP_AG || it.uuid == HFP_HF || it.uuid in iphoneProfiles
        }
        else -> false
    }

    fun <T> withObex(
        context: Context,
        profile: UUID,
        target: UUID,
        deadline: Long,
        preferred: BluetoothDevice?,
        macOverride: String?,
        onRfcommConnected: (() -> Unit)? = null,
        beforeRfcommConnect: (() -> Unit)? = null,
        operation: (ObexClient) -> T
    ): T {
        val device = find(context, preferred, macOverride, profile)
            ?: throw IOException("No bonded iPhone available for Bluetooth")
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            throw IOException("No bonded iPhone available for Bluetooth")
        }
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0 || !sessionLock.tryLock(remaining, TimeUnit.MILLISECONDS)) {
            throw SocketTimeoutException("Bluetooth OBEX session is busy")
        }
        var releaseCoexistence: (() -> Unit)? = null
        try {
            releaseCoexistence = BleCentralKeepAliveService.prepareForClassicRfcomm()
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            return connect(device, profile, adapter, deadline, beforeRfcommConnect).use { socket ->
                onRfcommConnected?.invoke()
                exchange(socket, target, deadline, operation)
            }
        } finally {
            try {
                releaseCoexistence?.invoke()
            } finally {
                sessionLock.unlock()
            }
        }
    }

    private fun <T> exchange(
        socket: BluetoothSocket,
        target: UUID,
        deadline: Long,
        operation: (ObexClient) -> T
    ): T {
        val timeout = closeAt(socket, deadline)
        try {
            val obex = ObexClient(socket.inputStream, socket.outputStream)
            obex.connect(target.toObexBytes())
            try {
                return operation(obex)
            } finally {
                runCatching {
                    val cleanup = closeAt(socket, minOf(deadline, SystemClock.elapsedRealtime() + 500))
                    try {
                        obex.disconnect()
                    } finally {
                        cleanup.cancel(false)
                    }
                }
            }
        } finally {
            timeout.cancel(false)
        }
    }

    private fun connect(
        device: BluetoothDevice,
        profile: UUID,
        adapter: BluetoothAdapter?,
        deadline: Long,
        beforeRfcommConnect: (() -> Unit)?
    ): BluetoothSocket = retryRfcomm(deadline, SystemClock::elapsedRealtime, Thread::sleep) { attemptDeadline ->
        try {
            adapter?.cancelDiscovery()
        } catch (_: SecurityException) {
        }
        beforeRfcommConnect?.invoke()
        val socket = device.createRfcommSocketToServiceRecord(profile)
        try {
            val timeout = closeAt(socket, attemptDeadline)
            try {
                socket.connect()
                socket
            } finally {
                timeout.cancel(false)
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    internal fun <T> retryRfcomm(
        deadline: Long,
        now: () -> Long,
        sleep: (Long) -> Unit,
        attempt: (Long) -> T
    ): T {
        var failure: IOException? = null
        for (delay in longArrayOf(0L, 750L, 1_400L)) {
            if (deadline - now() <= delay) break
            if (delay > 0) sleep(delay)
            val start = now()
            if (start >= deadline) break
            try {
                return attempt(minOf(deadline, start + 5_000L))
            } catch (e: IOException) {
                failure?.let(e::addSuppressed)
                failure = e
            }
        }
        throw failure ?: SocketTimeoutException("Bluetooth RFCOMM timed out")
    }

    private fun closeAt(socket: BluetoothSocket, deadline: Long): ScheduledFuture<*> {
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) throw SocketTimeoutException("Bluetooth OBEX timed out")
        return timeouts.schedule(Runnable { runCatching { socket.close() } }, remaining, TimeUnit.MILLISECONDS)
    }

    private fun canConnect(context: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private val iphoneProfiles = setOf(MAP_MSE, PBAP_PSE)
}
