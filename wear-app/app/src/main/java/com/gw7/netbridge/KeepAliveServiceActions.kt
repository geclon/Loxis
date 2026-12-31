package com.gw7.netbridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG
import java.net.SocketTimeoutException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal object KeepAliveServiceActions {
    fun prepareForClassicRfcomm(service: BleCentralKeepAliveService): (() -> Unit)? {
        val token = Any()
        val acquire: () -> Unit = {
            if (!service.destroyed) service.classicCoexistence.acquire(token)
        }
        val release: () -> Unit = {
            service.runOnMain { service.classicCoexistence.release(token) }
        }
        if (Looper.myLooper() == service.mainHandler.looper) {
            acquire()
            return release
        }

        // Wait for the handler to request BALANCED before paging the iPhone.
        val prepare = FutureTask<Unit> { acquire() }
        if (!service.mainHandler.post(prepare)) return null
        try {
            prepare.get(1_000L, TimeUnit.MILLISECONDS)
            return release
        } catch (error: Exception) {
            release()
            if (error is TimeoutException) {
                throw SocketTimeoutException("Bluetooth keep-alive preparation timed out")
            }
            throw error
        } finally {
            prepare.cancel(false)
        }
    }

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_CONNECT
        } else {
            Manifest.permission.BLUETOOTH
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun resolveTarget(context: Context): CompanionTarget? {
        val store = ContentResolverGlobalSettingsStore(context.contentResolver)
        val candidates = if (hasBluetoothConnectPermission(context)) {
            try {
                val manager = context.getSystemService(BluetoothManager::class.java)
                val connected = runCatching { manager?.getConnectedDevices(BluetoothProfile.GATT_SERVER) }.getOrNull()
                manager?.adapter?.bondedDevices.orEmpty().map {
                    CompanionTargetResolver.describe(it).copy(activeBleLink = connected?.contains(it) == true)
                }
            } catch (se: SecurityException) {
                emptyList()
            }
        } else {
            emptyList()
        }
        return CompanionTargetResolver.resolveTarget(store, candidates)
    }

    fun startServiceWithAction(context: Context, action: String): Boolean {
        val intent = Intent(context, BleCentralKeepAliveService::class.java).setAction(action)
        return try {
            context.startForegroundService(intent)
            true
        } catch (se: SecurityException) {
            Log.w(TAG, "Cannot start BleCentralKeepAliveService ($action): ${se.message}")
            false
        } catch (ise: IllegalStateException) {
            Log.w(TAG, "Cannot start BleCentralKeepAliveService ($action) from background: ${ise.message}")
            false
        }
    }
}
