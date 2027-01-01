package com.gw7.netbridge

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG
import com.gw7.netbridge.diagnostics.BleDiagnosticReason
import com.gw7.netbridge.diagnostics.WearDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Main-thread lifetime of the service, independent of scanning and the activity. */
internal class KeepAliveLinkMonitor(private val host: BleCentralKeepAliveService) {
    private var observer: Job? = null
    private val validated = mutableSetOf<Network>()
    private var connectivity: ConnectivityManager? = null
    var controlsReady = false
        private set
    var connectedAt: Long? = null
        private set
    var lastFailure: BleDiagnosticReason = BleDiagnosticReason.NONE
        private set
    var failureStatus: Int? = null
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            updateNetwork(network, caps)

        override fun onLost(network: Network) = updateNetwork(network, null)
    }

    @Suppress("DEPRECATION")
    fun start() {
        observer = CoroutineScope(Dispatchers.Main.immediate).launch {
            host.featureClients.featureChannel.connection.collect { updateControls(it.connected) }
        }
        val manager = host.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder().clearCapabilities()
            .addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH).build()
        runCatching {
            manager.registerNetworkCallback(request, callback, host.mainHandler)
            connectivity = manager
            manager.allNetworks.forEach { updateNetwork(it, manager.getNetworkCapabilities(it)) }
        }.onFailure { Log.w(TAG, "Cannot observe SysProxy network", it) }
    }

    internal fun updateNetwork(network: Network, caps: NetworkCapabilities?) {
        if (host.destroyed) return
        val before = validated.isNotEmpty()
        if (WearDiagnostics.isValidatedSysProxy(caps)) validated.add(network) else validated.remove(network)
        if (before == validated.isNotEmpty()) return
        host.refreshLinkNotification()
        if (validated.isNotEmpty()) checkKnownPeer()
    }

    fun checkKnownPeer() {
        if (validated.isEmpty()) return
        val scan = host.bleConnector.activeScanCallback ?: return
        host.mainHandler.post {
            if (!host.destroyed && validated.isNotEmpty() && host.bleConnector.activeScanCallback === scan) {
                host.bleConnector.reconnectKnownPeer()
            }
        }
    }

    internal fun updateControls(ready: Boolean) {
        if (host.destroyed || controlsReady == ready) return
        controlsReady = ready
        if (ready) {
            connectedAt = System.currentTimeMillis()
            releaseRecovery()
        }
        Log.i(TAG, "FeatureChannel ready=$ready, validatedProxy=${validated.isNotEmpty()}")
        val previous = BleCentralKeepAliveState.snapshot.value
        BleCentralKeepAliveState.update(previous.copy(controlsReady = ready, controlsConnectedAt = connectedAt))
        host.refreshLinkNotification()
    }

    fun notification(fallback: String): String {
        if (validated.isEmpty()) return if (controlsReady)
            host.getStringOrFallback(R.string.wear_bluetooth_connected, "Bluetooth connected") else fallback
        return if (controlsReady) host.getStringOrFallback(R.string.wear_link_ready, "Connected")
        else host.getStringOrFallback(R.string.wear_fgs_recovering_controls, "Internet connected · Reconnecting controls…")
    }

    fun recordFailure(reason: BleDiagnosticReason, status: Int?) {
        lastFailure = reason
        failureStatus = status
    }

    internal var recoveryLock: PowerManager.WakeLock? = null
        private set
    private var windowStartMs = 0L
    private var windows = 0

    // Cover a short retry, discovery and the encrypted handshake. Never extend
    // the timeout on repeated failures or hold the CPU while searching indefinitely.
    fun beginRecovery() {
        val now = SystemClock.elapsedRealtime()
        if (host.destroyed || recoveryLock?.isHeld == true) return
        // Allow the second drop seen ~30s after Service Changed, then cool down.
        if (windows == 0 || now - windowStartMs >= 180_000L) {
            windowStartMs = now
            windows = 0
        }
        if (windows >= 2) return
        runCatching {
            val lock = recoveryLock ?: host.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Loxis:GattRecovery")
                ?.apply { setReferenceCounted(false) }
                ?.also { recoveryLock = it } ?: return
            lock.acquire(30_000L)
            windows++
            Log.i(TAG, "GATT recovery window started (max 30s)")
        }.onFailure { Log.w(TAG, "Cannot acquire GATT recovery wake lock", it) }
    }

    fun releaseRecovery() {
        recoveryLock?.takeIf { it.isHeld }?.let { runCatching { it.release() } }
    }

    fun stop() {
        observer?.cancel()
        connectivity?.let { runCatching { it.unregisterNetworkCallback(callback) } }
        connectivity = null
        validated.clear()
        releaseRecovery()
    }
}
