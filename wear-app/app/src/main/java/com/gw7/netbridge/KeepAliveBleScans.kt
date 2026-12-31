package com.gw7.netbridge

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.diagnostics.BleDiagnosticReason
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_SERVICE_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.hasBluetoothScanPermission

@SuppressLint("MissingPermission")
internal fun KeepAliveBleConnector.startBleScanAndConnect(
    bluetoothManager: BluetoothManager,
    adapter: BluetoothAdapter
) {
    val highPriorityOnce = preferHighPriorityScanOnce
    preferHighPriorityScanOnce = false
    val interactive = host.isScreenInteractiveForUpgradeScan()
    if (KeepAliveLinkTuning.shouldPreferGattServerFallbackBeforeScan(interactive, highPriorityOnce)) {
        val fallbackDevice = findGattServerConnectedDevice(bluetoothManager)
        if (fallbackDevice != null) {
            Log.i(
                TAG,
                "Skipping initial BLE scan (screen off or device idle); using GATT_SERVER ${fallbackDevice.address}"
            )
            connectToDiscoveredDevice(fallbackDevice, isFallback = true)
            return
        }
    }

    if (!hasBluetoothScanPermission(host)) {
        Log.w(TAG, "Scan permission not granted; falling back to GATT_SERVER connected devices")
        fallbackToGattServerOrRetry(bluetoothManager, "Scan permission missing", BleDiagnosticReason.MISSING_BLUETOOTH_SCAN)
        return
    }

    val scanner = adapter.bluetoothLeScanner
    if (scanner == null) {
        Log.w(TAG, "BluetoothLeScanner unavailable; falling back to GATT_SERVER connected devices")
        fallbackToGattServerOrRetry(bluetoothManager, "BLE scanner unavailable", BleDiagnosticReason.SCANNER_UNAVAILABLE)
        return
    }

    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            host.mainHandler.post {
                if (host.destroyed || activeScanCallback !== this) return@post
                Log.i(
                    TAG,
                    "Discovered iPhone KeepAlive RPA ${device.address} (rssi=${result.rssi}); stopping scan"
                )
                stopBleScan()
                connectToDiscoveredDevice(device, isFallback = false)
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            val first = results.firstOrNull() ?: return
            onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, first)
        }

        override fun onScanFailed(errorCode: Int) {
            host.mainHandler.post {
                if (host.destroyed || activeScanCallback !== this) return@post
                Log.w(TAG, "BLE scan failed (errorCode=$errorCode); trying GATT_SERVER fallback")
                stopBleScan()
                fallbackToGattServerOrRetry(bluetoothManager, "Scan failed ($errorCode)", BleDiagnosticReason.SCAN_FAILED)
            }
        }
    }

    activeScanCallback = callback
    activeScanner = scanner
    val scanMode = KeepAliveLinkTuning.computeInitialScanMode(interactive, highPriorityOnce)
    val timeoutMs = KeepAliveLinkTuning.computeInitialScanTimeoutMs(interactive, highPriorityOnce)
    if (!tryStartKeepAliveScan(scanner, callback, scanMode)) {
        activeScanCallback = null
        activeScanner = null
        fallbackToGattServerOrRetry(bluetoothManager, "startScan failed", BleDiagnosticReason.SCAN_FAILED)
        return
    }

    activeTargetMac = null
    activeTargetSource = null
    activeIsFallback = false
    host.stateMachine.onScanStarted()
    val retrying = host.stateMachine.consecutiveErrors > 0
    if (retrying) {
        val previous = BleCentralKeepAliveState.snapshot.value
        host.publishSnapshot(errorNote = previous.errorNote, reason = previous.reason, running = true)
    } else {
        host.publishSnapshot(errorNote = null, reason = BleDiagnosticReason.NONE, running = true)
    }
    host.updateNotification(host.getStringOrFallback(R.string.wear_fgs_scanning, "Scanning for iPhone..."))
    host.linkMonitor.checkKnownPeer()

    val timeoutTask = Runnable {
        if (host.destroyed || activeScanCallback !== callback) return@Runnable
        Log.i(TAG, "BLE scan timed out after ${timeoutMs}ms; checking GATT_SERVER fallback")
        stopBleScan()
        fallbackToGattServerOrRetry(bluetoothManager, "iPhone KeepAlive not found", BleDiagnosticReason.SCAN_TIMEOUT)
    }
    scanTimeoutRunnable = timeoutTask
    host.mainHandler.postDelayed(timeoutTask, timeoutMs)

    val alarmManager = host.getSystemService(AlarmManager::class.java) ?: return
    val alarmListener = AlarmManager.OnAlarmListener { timeoutTask.run() }
    scanTimeoutAlarmListener = alarmListener
    runCatching {
        alarmManager.setWindow(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + timeoutMs,
            1_000L,
            "NetBridge:ScanTimeout",
            alarmListener,
            host.mainHandler
        )
    }.onFailure { error ->
        scanTimeoutAlarmListener = null
        Log.w(TAG, "AlarmManager.setWindow failed for BLE scan timeout", error)
    }
}

@SuppressLint("MissingPermission")
internal fun KeepAliveBleConnector.stopBleScan() {
    scanTimeoutRunnable?.let { host.mainHandler.removeCallbacks(it) }
    scanTimeoutRunnable = null
    scanTimeoutAlarmListener?.let { listener ->
        runCatching { host.getSystemService(AlarmManager::class.java)?.cancel(listener) }
    }
    scanTimeoutAlarmListener = null
    val cb = activeScanCallback
    activeScanCallback = null
    val scanner = activeScanner
    activeScanner = null
    stopScannerSafely(scanner, cb)
}

@SuppressLint("MissingPermission")
internal fun KeepAliveBleConnector.tryStartKeepAliveScan(
    scanner: BluetoothLeScanner,
    callback: ScanCallback,
    scanMode: Int
): Boolean {
    val filter = ScanFilter.Builder()
        .setServiceUuid(ParcelUuid(KEEPALIVE_SERVICE_UUID))
        .build()
    val settings = ScanSettings.Builder()
        .setScanMode(scanMode)
        .build()
    return try {
        scanner.startScan(listOf(filter), settings, callback)
        true
    } catch (se: SecurityException) {
        Log.w(TAG, "startScan SecurityException: ${se.message}")
        false
    } catch (ise: IllegalStateException) {
        Log.w(TAG, "startScan IllegalStateException: ${ise.message}")
        false
    } catch (e: Exception) {
        Log.w(TAG, "startScan failed: ${e.message}")
        false
    }
}

@SuppressLint("MissingPermission")
internal fun KeepAliveBleConnector.stopScannerSafely(scanner: BluetoothLeScanner?, callback: ScanCallback?) {
    if (callback != null && scanner != null) {
        try {
            scanner.stopScan(callback)
        } catch (_: SecurityException) {
        } catch (_: IllegalStateException) {
        } catch (_: Exception) {
        }
    }
}
