package com.gw7.netbridge

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.diagnostics.BleDiagnosticReason
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CONNECT_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.GATT_CLOSE_SETTLE_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SYSPROXY_RECOVERY_START_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.UPGRADE_SCAN_BACKOFF_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.UPGRADE_SCAN_DURATION_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.hasBluetoothConnectPermission
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.hasBluetoothScanPermission

internal class KeepAliveBleConnector(internal val host: BleCentralKeepAliveService) {
    internal var activeGatt: BluetoothGatt? = null
    internal var activeTargetMac: String? = null
    internal var activeTargetSource: CompanionMacSource? = null
    internal var activeIsFallback: Boolean = false
    private var lastSubscribedDevice: BluetoothDevice? = null
    internal var activeScanCallback: ScanCallback? = null
    internal var activeScanner: BluetoothLeScanner? = null
    internal var scanTimeoutRunnable: Runnable? = null
    internal var scanTimeoutAlarmListener: AlarmManager.OnAlarmListener? = null
    internal var preferHighPriorityScanOnce = false
    private var activeUpgradeScanCallback: ScanCallback? = null
    private var activeUpgradeScanner: BluetoothLeScanner? = null
    private var upgradeScanTimerRunnable: Runnable? = null
    private var upgradeScanTimeoutRunnable: Runnable? = null
    private var upgradeScanMissStreak: Int = 0
    internal var pendingRetryRunnable: Runnable? = null
    private var connectTimeoutRunnable: Runnable? = null
    private var pendingUpgradeConnectRunnable: Runnable? = null
    internal var linkConnectedAtElapsedMs: Long = 0L

    fun handleBluetoothOff() {
        host.batteryServer.stop()
        host.linkMonitor.releaseRecovery()
        host.hfpCalls.onBluetoothStateChanged(false)
        com.gw7.netbridge.map.ClassicIphoneLocator.stopPassiveCarKitSdp()
        host.sysProxyRecovery.cancel("bt_off")
        preferHighPriorityScanOnce = false
        cancelPendingRetry()
        cancelUpgradeScanAndTimer()
        stopBleScan()
        closeActiveGatt(disconnectFirst = true)
        activeTargetMac = null
        activeTargetSource = null
        host.stateMachine.onStopped()
        host.publishSnapshot(errorNote = "Bluetooth off", reason = BleDiagnosticReason.BLUETOOTH_OFF, running = true)
        host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_bt_off, "Bluetooth off"))
    }

    fun handleBluetoothOn() {
        host.linkMonitor.beginRecovery()
        host.hfpCalls.onBluetoothStateChanged(true)
        com.gw7.netbridge.map.ClassicIphoneLocator.startPassiveCarKitSdp(host)
        connectToCompanion(forceReconnect = true)
        if (!host.sysProxyRecovery.scheduleAtBootIfNeeded(restartDelay = true)) {
            host.sysProxyRecovery.schedule(SYSPROXY_RECOVERY_START_DELAY_MS, "bt_state_on")
        }
    }

    fun handleScreenOffDuringScan() = suppressScans("ACTION_SCREEN_OFF", "screen off", "Screen off during scan")

    fun handleDeviceIdleDuringScan() = suppressScans("device idle", "device idle", "Device idle during scan")

    private fun suppressScans(event: String, reason: String, fallbackReason: String) {
        cancelUpgradeScanAndTimer()
        pendingUpgradeConnectRunnable?.let { host.mainHandler.removeCallbacks(it) }
        pendingUpgradeConnectRunnable = null
        Log.d(TAG, "Suppressed fallback upgrade scan ($event)")
        if (activeScanCallback != null) {
            Log.i(TAG, "Stopping initial BLE scan on $reason and checking GATT_SERVER fallback")
            stopBleScan()
            host.getSystemService(BluetoothManager::class.java)?.let {
                fallbackToGattServerOrRetry(it, fallbackReason, BleDiagnosticReason.SCAN_TIMEOUT)
            }
        }
    }

    fun handleScreenOn() {
        if (!host.isScreenInteractiveForUpgradeScan()) return
        if (!hasBluetoothConnectPermission(host)) {
            // A pending background retry cannot use Bluetooth either. Recheck on
            // the next start or unlock after permission has been granted.
            cancelPendingRetry()
            return
        }
        upgradeScanMissStreak = 0
        val gatt = activeGatt
        if (gatt == null && activeScanCallback == null) {
            cancelPendingRetry()
            preferHighPriorityScanOnce = true
            connectToCompanion(forceReconnect = false)
        }
        if (activeGatt == null && activeScanCallback != null) reconnectKnownPeer()
        if (gatt != null && host.getConnectedDevice() != null) {
            host.gattSession.resumeAfterWake(gatt)
            host.featureClients.requestContactSyncOnWake()
        }
        if (host.stateMachine.shouldScheduleUpgradeScan() && activeGatt != null) {
            scheduleUpgradeScan()
        }
    }

    fun destroy() {
        cancelUpgradeScanAndTimer()
        stopBleScan()
        host.mainHandler.removeCallbacksAndMessages(null)
        pendingRetryRunnable = null
        upgradeScanTimerRunnable = null
        upgradeScanTimeoutRunnable = null
        connectTimeoutRunnable = null
        host.gattSession.discoverRetryRunnable = null
        host.gattSession.cccdRetryRunnable = null
        pendingUpgradeConnectRunnable = null
        closeActiveGatt()
    }

    @SuppressLint("MissingPermission")
    fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        host.mainHandler.post {
            if (host.destroyed || gatt !== activeGatt) {
                safeCloseGatt(gatt)
                return@post
            }

            val wasConnected = host.stateMachine.state == BleCentralRoleState.CONNECTED_15MS ||
                host.stateMachine.state == BleCentralRoleState.CONNECTED_FALLBACK
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED &&
                wasConnected
            ) return@post

            cancelConnectTimeout()
            val mac = activeTargetMac ?: gatt.device?.address ?: "unknown"
            when (
                val action = host.stateMachine.onConnectionStateChange(
                    mac = mac,
                    status = status,
                    newState = newState,
                    isFallback = activeIsFallback,
                    isScreenInteractive = host.isScreenInteractiveForUpgradeScan()
                )
            ) {
                is KeepAliveAction.RequestHighPriorityAndConnected -> {
                    cancelPendingRetry()
                    if (action.isFallback) {
                        scheduleUpgradeScan()
                    } else {
                        upgradeScanMissStreak = 0
                        cancelUpgradeScanAndTimer()
                    }
                    linkConnectedAtElapsedMs = SystemClock.elapsedRealtime()

                    val mtuRequested = host.gattSession.onGattConnected(gatt)
                    Log.i(
                        TAG,
                        "Connected (fallback=${action.isFallback}) to $mac " +
                            "(status=$status, mtuRequested=$mtuRequested)"
                    )
                    host.publishSnapshot(
                        lastStatus = status,
                        errorNote = if (action.isFallback) "GATT_SERVER fallback" else null,
                        reason = if (action.isFallback) BleDiagnosticReason.FALLBACK_MODE else BleDiagnosticReason.NONE,
                        running = true
                    )
                    host.featureClients.scheduleFallback(gatt)
                }
                is KeepAliveAction.CloseAndRetryAfter -> {
                    if (wasConnected && (action.delayMs == KeepAliveStateMachine.CLEAN_DISCONNECT_RETRY_MS ||
                            action.delayMs == KeepAliveStateMachine.FAST_LINK_DROP_RETRY_MS)
                    ) {
                        preferHighPriorityScanOnce = true
                    }
                    cancelUpgradeScanAndTimer()
                    Log.w(
                        TAG,
                        "GATT disconnected ($mac, status=${action.errorStatus}); closing and retrying in ${action.delayMs}ms"
                    )
                    if (wasConnected) host.linkMonitor.beginRecovery()
                    closeActiveGatt(disconnectFirst = (newState != BluetoothProfile.STATE_DISCONNECTED))
                    activeTargetMac = null
                    activeTargetSource = null
                    host.publishSnapshot(
                        lastStatus = action.errorStatus,
                        errorNote = "err=${action.errorStatus}, retry ${action.delayMs / 1000}s",
                        reason = BleDiagnosticReason.GATT_DISCONNECTED,
                        running = true
                    )
                    host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_disconnected_err, "Disconnected (err=%1\$d)", action.errorStatus))
                    scheduleReconnect(action.delayMs)
                }
            }
        }
    }

    internal fun reconnectAfterGattSetupFailure(reason: String) {
        host.linkMonitor.beginRecovery()
        cancelUpgradeScanAndTimer()
        closeActiveGatt(preserveAms = true)
        val delayMs = host.stateMachine.onGattSetupFailure(isScreenInteractive = host.isScreenInteractiveForUpgradeScan())
        host.publishSnapshot(errorNote = "$reason; retry ${delayMs / 1000}s", reason = BleDiagnosticReason.GATT_SETUP_FAILED, running = true)
        host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_setup_failed, "Setup failed (%1\$s)", reason))
        scheduleReconnect(delayMs)
    }

    @SuppressLint("MissingPermission")
    internal fun onResetNotification(gatt: BluetoothGatt) {
        lastSubscribedDevice = null
        val mac = activeTargetMac ?: gatt.device?.address ?: "unknown"
        val delayMs = host.stateMachine.onResetNotification()
        preferHighPriorityScanOnce = true
        Log.i(
            TAG,
            "Received RESET from $mac (state=${host.stateMachine.state}); closing activeGatt and " +
                "scheduling LOW_LATENCY scan in ${delayMs}ms"
        )
        cancelPendingRetry()
        cancelUpgradeScanAndTimer()
        stopBleScan()
        closeActiveGatt(disconnectFirst = true)
        activeTargetMac = null
        activeTargetSource = null
        host.publishSnapshot(
            lastStatus = host.stateMachine.lastStatus,
            errorNote = "ACL reset; rescan in ${delayMs}ms",
            reason = BleDiagnosticReason.NONE,
            running = true
        )
        host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_resetting, "Resetting connection..."))
        scheduleReconnect(delayMs)
    }

    @SuppressLint("MissingPermission")
    internal fun connectToCompanion(forceReconnect: Boolean) {
        if (!hasBluetoothConnectPermission(host)) {
            host.batteryServer.stop()
            cancelUpgradeScanAndTimer()
            stopBleScan()
            closeActiveGatt()
            host.linkMonitor.releaseRecovery()
            host.stateMachine.onStopped()
            host.publishSnapshot(
                errorNote = "BLUETOOTH_CONNECT not granted",
                reason = BleDiagnosticReason.MISSING_BLUETOOTH_CONNECT,
                running = true
            )
            host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_no_bt_permission, "No Bluetooth permission"))
            return
        }

        val bluetoothManager = host.getSystemService(BluetoothManager::class.java)
        val adapter = bluetoothManager?.adapter
        if (bluetoothManager == null || adapter == null || !adapter.isEnabled) {
            host.batteryServer.stop()
            cancelUpgradeScanAndTimer()
            stopBleScan()
            closeActiveGatt()
            host.linkMonitor.releaseRecovery()
            host.stateMachine.onStopped()
            host.publishSnapshot(errorNote = "Bluetooth disabled", reason = BleDiagnosticReason.BLUETOOTH_OFF, running = true)
            host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_bt_off, "Bluetooth off"))
            return
        }

        host.batteryServer.start(bluetoothManager)
        val alreadyConnecting = activeScanCallback != null || pendingRetryRunnable != null ||
            (activeGatt != null && host.stateMachine.state != BleCentralRoleState.DISCONNECTED)
        if (!forceReconnect && alreadyConnecting) {
            val current = BleCentralKeepAliveState.snapshot.value
            host.publishSnapshot(errorNote = current.errorNote, reason = current.reason, running = true)
            return
        }

        cancelPendingRetry()
        cancelUpgradeScanAndTimer()
        stopBleScan()
        closeActiveGatt(preserveAms = !forceReconnect && activeGatt == null)
        if (forceReconnect) {
            host.stateMachine.onStopped()
        }

        startBleScanAndConnect(bluetoothManager, adapter)
    }

    internal fun onKeepAliveSubscribed(gatt: BluetoothGatt) {
        if (gatt !== activeGatt) return
        lastSubscribedDevice = gatt.device
        host.batteryServer.resumeSubscription(gatt.device)
        host.publishSnapshot(lastStatus = BluetoothGatt.GATT_SUCCESS, running = true)
        // Discovery by GATT_SERVER and by advertisement can point at the same iPhone.
        // A successful subscription is stronger evidence than a new advertisement.
        cancelUpgradeScanAndTimer()
        host.updateNotification(
            host.getStringOrFallback(R.string.wear_bluetooth_connected, "Bluetooth connected"),
            immediate = true
        )
    }

    // iOS can send a second Service Changed before the first advertisement or
    // network validation. Attach a GATT client while the new LE link is up.
    @SuppressLint("MissingPermission")
    internal fun onLeAclConnected(device: BluetoothDevice) {
        if (host.destroyed || activeGatt != null || device != lastSubscribedDevice) return
        if (activeScanCallback == null && pendingRetryRunnable == null) return
        if (!hasBluetoothConnectPermission(host) ||
            runCatching { device.bondState }.getOrNull() != BluetoothDevice.BOND_BONDED
        ) {
            Log.d(TAG, "Skipping early LE recovery: cannot verify previous peer bond")
            return
        }

        Log.i(TAG, "Previous KeepAlive peer reconnected over LE; attaching GATT before scan or network validation")
        cancelPendingRetry()
        preferHighPriorityScanOnce = false
        stopBleScan()
        connectToDiscoveredDevice(device, isFallback = true)
    }

    @SuppressLint("MissingPermission")
    internal fun reconnectKnownPeer() {
        val peer = lastSubscribedDevice ?: return
        if (activeScanCallback == null || activeGatt != null) return
        val manager = host.getSystemService(BluetoothManager::class.java) ?: return
        val connected = runCatching {
            peer.bondState == BluetoothDevice.BOND_BONDED &&
                manager.getConnectedDevices(BluetoothProfile.GATT_SERVER).contains(peer)
        }.getOrDefault(false)
        if (!connected) return
        // Allow one shortcut per successful subscription. A failed attempt gets a full scan.
        Log.i(TAG, "Previous KeepAlive peer has an active BLE link; ending scan early")
        stopBleScan()
        connectToDiscoveredDevice(peer, isFallback = true)
    }

    private fun scheduleUpgradeScan() {
        cancelUpgradeScanAndTimer()
        if (host.gattSession.keepAliveSubscribedViaCccdForGatt) return
        if (host.destroyed || host.classicCoexistence.isActive ||
            !host.stateMachine.shouldScheduleUpgradeScan() ||
            activeGatt == null ||
            !host.isScreenInteractiveForUpgradeScan()
        ) {
            return
        }
        val delayMs = UPGRADE_SCAN_BACKOFF_MS[upgradeScanMissStreak.coerceIn(0, UPGRADE_SCAN_BACKOFF_MS.lastIndex)]
        val timerTask = Runnable {
            upgradeScanTimerRunnable = null
            if (host.destroyed ||
                !host.stateMachine.shouldScheduleUpgradeScan() ||
                activeGatt == null ||
                !host.isScreenInteractiveForUpgradeScan()
            ) {
                return@Runnable
            }
            startUpgradeBleScan()
        }
        upgradeScanTimerRunnable = timerTask
        host.mainHandler.postDelayed(timerTask, delayMs)
    }

    private fun cancelUpgradeScanAndTimer() {
        upgradeScanTimerRunnable?.let { host.mainHandler.removeCallbacks(it) }
        upgradeScanTimerRunnable = null
        stopUpgradeBleScan()
    }

    @SuppressLint("MissingPermission")
    private fun startUpgradeBleScan() {
        if (host.destroyed || host.classicCoexistence.isActive ||
            !host.stateMachine.shouldScheduleUpgradeScan() ||
            activeGatt == null ||
            !host.isScreenInteractiveForUpgradeScan()
        ) {
            return
        }
        if (!hasBluetoothScanPermission(host)) {
            scheduleUpgradeScan()
            return
        }
        val bluetoothManager = host.getSystemService(BluetoothManager::class.java)
        val adapter = bluetoothManager?.adapter
        val scanner = if (adapter != null && adapter.isEnabled) adapter.bluetoothLeScanner else null
        if (scanner == null) {
            scheduleUpgradeScan()
            return
        }

        stopUpgradeBleScan()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                host.mainHandler.post {
                    if (host.destroyed || activeUpgradeScanCallback !== this) return@post
                    if (!host.stateMachine.shouldScheduleUpgradeScan() || !host.isScreenInteractiveForUpgradeScan()) {
                        stopUpgradeBleScan()
                        return@post
                    }
                    upgradeScanMissStreak = 0
                    Log.i(
                        TAG,
                        "Upgrade scan discovered iPhone KeepAlive RPA ${device.address} (rssi=${result.rssi}); upgrading from fallback"
                    )
                    cancelUpgradeScanAndTimer()
                    closeActiveGatt()
                    pendingUpgradeConnectRunnable?.let { host.mainHandler.removeCallbacks(it) }
                    val settleTask = Runnable {
                        pendingUpgradeConnectRunnable = null
                        if (!host.destroyed) {
                            connectToDiscoveredDevice(device, isFallback = false)
                        }
                    }
                    pendingUpgradeConnectRunnable = settleTask
                    host.mainHandler.postDelayed(settleTask, GATT_CLOSE_SETTLE_DELAY_MS)
                }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                val first = results.firstOrNull() ?: return
                onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, first)
            }

            override fun onScanFailed(errorCode: Int) {
                host.mainHandler.post {
                    if (host.destroyed || activeUpgradeScanCallback !== this) return@post
                    Log.w(TAG, "Upgrade BLE scan failed (errorCode=$errorCode); keeping fallback")
                    stopUpgradeBleScan()
                    upgradeScanMissStreak = (upgradeScanMissStreak + 1).coerceAtMost(UPGRADE_SCAN_BACKOFF_MS.lastIndex)
                    scheduleUpgradeScan()
                }
            }
        }

        activeUpgradeScanCallback = callback
        activeUpgradeScanner = scanner
        if (!tryStartKeepAliveScan(scanner, callback, ScanSettings.SCAN_MODE_LOW_LATENCY)) {
            activeUpgradeScanCallback = null
            activeUpgradeScanner = null
            scheduleUpgradeScan()
            return
        }

        Log.d(TAG, "Started bounded ${UPGRADE_SCAN_DURATION_MS}ms upgrade scan while keeping fallback GATT open")
        val timeoutTask = Runnable {
            upgradeScanTimeoutRunnable = null
            if (host.destroyed || activeUpgradeScanCallback !== callback) return@Runnable
            stopUpgradeBleScan()
            if (host.stateMachine.shouldScheduleUpgradeScan() && activeGatt != null) {
                upgradeScanMissStreak = (upgradeScanMissStreak + 1).coerceAtMost(UPGRADE_SCAN_BACKOFF_MS.lastIndex)
                scheduleUpgradeScan()
            }
        }
        upgradeScanTimeoutRunnable = timeoutTask
        host.mainHandler.postDelayed(timeoutTask, UPGRADE_SCAN_DURATION_MS)
    }

    @SuppressLint("MissingPermission")
    private fun stopUpgradeBleScan() {
        upgradeScanTimeoutRunnable?.let { host.mainHandler.removeCallbacks(it) }
        upgradeScanTimeoutRunnable = null
        val cb = activeUpgradeScanCallback
        activeUpgradeScanCallback = null
        val scanner = activeUpgradeScanner
        activeUpgradeScanner = null
        stopScannerSafely(scanner, cb)
    }

    @SuppressLint("MissingPermission")
    internal fun fallbackToGattServerOrRetry(
        bluetoothManager: BluetoothManager,
        reason: String,
        diagnosticReason: BleDiagnosticReason = BleDiagnosticReason.SCAN_TIMEOUT
    ) {
        val connected = findGattServerConnectedDevice(bluetoothManager)
        val fallbackDevice = connected ?: findBondedIphone(bluetoothManager)
        if (fallbackDevice != null) {
            Log.i(
                TAG,
                "Using Bluetooth peer ${fallbackDevice.address} as fallback ($reason)"
            )
            connectToDiscoveredDevice(fallbackDevice, isFallback = true, directBond = connected == null)
            return
        }

        val delayMs = host.stateMachine.onScanTimeoutOrFailed(isScreenInteractive = host.isScreenInteractiveForUpgradeScan())
        host.publishSnapshot(errorNote = "$reason; retry ${delayMs / 1000}s", reason = diagnosticReason, running = true)
        host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_retry_in, "Retry in %1\$ds", (delayMs / 1000).toInt()))
        scheduleReconnect(delayMs)
    }

    @SuppressLint("MissingPermission")
    private fun findBondedIphone(manager: BluetoothManager): BluetoothDevice? {
        // Without Loxis there may be neither a KeepAlive advertisement nor a
        // reverse GATT connection. Only initiate LE to an identified bonded phone.
        val target = KeepAliveServiceActions.resolveTarget(host) ?: return null
        return try {
            manager.adapter?.bondedDevices.orEmpty().firstOrNull { device ->
                device.address.equals(target.mac, ignoreCase = true) &&
                    device.type != BluetoothDevice.DEVICE_TYPE_CLASSIC &&
                    KeepAliveLinkTuning.isIphoneFallback(target, CompanionTargetResolver.describe(device))
            }
        } catch (_: SecurityException) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    internal fun findGattServerConnectedDevice(bluetoothManager: BluetoothManager): BluetoothDevice? {
        return try {
            val connected = bluetoothManager.getConnectedDevices(BluetoothProfile.GATT_SERVER)
            val target = CompanionTargetResolver.resolveTarget(
                WearSysProxySettingsEnforcer.readCompanionAddressRaw(
                    ContentResolverGlobalSettingsStore(host.contentResolver)
                ),
                pairedDeviceOsType = null, // Only consider addresses connected now, including RPAs.
                candidates = connected.map(CompanionTargetResolver::describe)
            ) ?: return null
            connected.firstOrNull { it.address.equals(target.mac, ignoreCase = true) }
        } catch (se: SecurityException) {
            Log.w(TAG, "getConnectedDevices(GATT_SERVER) SecurityException: ${se.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    internal fun connectToDiscoveredDevice(device: BluetoothDevice, isFallback: Boolean, directBond: Boolean = false) {
        lastSubscribedDevice = null
        host.featureClients.onKeepAliveTargetSelected(device)
        activeTargetMac = device.address
        activeTargetSource = when {
            directBond -> CompanionMacSource.BONDED_DEVICE
            isFallback -> CompanionMacSource.GATT_SERVER_FALLBACK
            else -> CompanionMacSource.BLE_SCAN_CENTRAL
        }
        activeIsFallback = isFallback
        host.stateMachine.onConnectInitiated()
        host.publishSnapshot(
            errorNote = if (isFallback) "GATT_SERVER fallback" else null,
            reason = if (isFallback) BleDiagnosticReason.FALLBACK_MODE else BleDiagnosticReason.NONE,
            running = true
        )
        host.updateNotification(
            if (isFallback) {
                host.getStringOrFallback(R.string.wear_fgs_connecting_fallback, "Connecting (fallback) %1\$s", device.address)
            } else {
                host.getStringOrFallback(R.string.wear_fgs_connecting, "Connecting %1\$s", device.address)
            }
        )

        val gatt = try {
            device.connectGatt(host, false, host.gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (se: SecurityException) {
            Log.w(TAG, "connectGatt SecurityException: ${se.message}")
            null
        } catch (iae: IllegalArgumentException) {
            Log.w(TAG, "connectGatt IllegalArgumentException: ${iae.message}")
            null
        }

        if (gatt == null) {
            host.linkMonitor.releaseRecovery()
            host.stateMachine.onStopped()
            host.publishSnapshot(
                errorNote = "connectGatt returned null; retry 5s",
                reason = BleDiagnosticReason.GATT_DISCONNECTED,
                running = true
            )
            host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_retry_in, "Retry in %1\$ds", 5))
            scheduleReconnect(KeepAliveStateMachine.BASE_BACKOFF_MS)
            return
        }

        host.gattSession.resetLinkTuning()
        activeGatt = gatt
        scheduleConnectTimeout(gatt, device.address)
        Log.i(
            TAG,
            "Issued connectGatt(autoConnect=false, TRANSPORT_LE, fallback=$isFallback) to ${device.address}"
        )
    }

    private fun scheduleConnectTimeout(gatt: BluetoothGatt, mac: String) {
        cancelConnectTimeout()
        val task = Runnable {
            connectTimeoutRunnable = null
            if (host.destroyed || activeGatt !== gatt || host.stateMachine.state != BleCentralRoleState.CONNECTING) {
                return@Runnable
            }
            Log.w(TAG, "connectGatt timed out after ${CONNECT_TIMEOUT_MS}ms for $mac")
            closeActiveGatt()
            val delayMs = host.stateMachine.onConnectTimeout(isScreenInteractive = host.isScreenInteractiveForUpgradeScan())
            host.publishSnapshot(
                errorNote = "Connect timeout; retry ${delayMs / 1000}s",
                reason = BleDiagnosticReason.CONNECT_TIMEOUT,
                running = true
            )
            host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_connect_timeout, "Connect timeout, retrying"))
            scheduleReconnect(delayMs)
        }
        connectTimeoutRunnable = task
        host.mainHandler.postDelayed(task, CONNECT_TIMEOUT_MS)
    }

    private fun cancelConnectTimeout() {
        connectTimeoutRunnable?.let { host.mainHandler.removeCallbacks(it) }
        connectTimeoutRunnable = null
    }

    internal fun scheduleReconnect(delayMs: Long) {
        cancelPendingRetry()
        val scheduledAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "GATT retry scheduled in ${delayMs}ms")
        val task = Runnable {
            Log.i(TAG, "GATT retry after ${SystemClock.elapsedRealtime() - scheduledAt}ms (planned ${delayMs}ms)")
            pendingRetryRunnable = null
            if (!host.destroyed) {
                connectToCompanion(forceReconnect = false)
            }
        }
        pendingRetryRunnable = task
        host.mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelPendingRetry() {
        pendingRetryRunnable?.let { host.mainHandler.removeCallbacks(it) }
        pendingRetryRunnable = null
        pendingUpgradeConnectRunnable?.let { host.mainHandler.removeCallbacks(it) }
        pendingUpgradeConnectRunnable = null
    }

    @SuppressLint("MissingPermission")
    private fun closeActiveGatt(disconnectFirst: Boolean = true, preserveAms: Boolean = false) {
        // Close the shared Feature Channel before resetting KeepAlive link state.
        host.featureClients.closeGatt(preserveAms) {
            host.gattSession.resetLinkTuning()
            host.mediaRoute.clear()
        }
        cancelConnectTimeout()
        host.gattSession.cancelDiscoverAndCccdRetries()
        host.intervalProber.cancelAllTimers()
        host.gattSession.keepAliveRead.clear()
        host.intervalProber.resetState(resetInitialFlag = true)
        val gatt = activeGatt
        activeGatt = null
        activeIsFallback = false
        host.hfpCalls.clearActiveStateOnGattClose()
        host.hfpCalls.onBleDisconnected()
        if (gatt != null) {
            safeCloseGatt(gatt, disconnectFirst = disconnectFirst)
        }
    }

    internal fun onClassicCoexistenceChanged(active: Boolean) {
        if (host.destroyed) return
        host.powerLink.powerGovernor.setClassicRfcommActive(active)
        if (active) cancelUpgradeScanAndTimer() else scheduleUpgradeScan()
    }

    private fun safeCloseGatt(gatt: BluetoothGatt, disconnectFirst: Boolean = true) {
        if (disconnectFirst) {
            try {
                gatt.disconnect()
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        try {
            gatt.close()
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }
}
