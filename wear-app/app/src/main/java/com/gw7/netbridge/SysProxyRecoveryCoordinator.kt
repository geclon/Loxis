package com.gw7.netbridge

import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Handler
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SYSPROXY_RECOVERY_HOLD_MS

internal class SysProxyRecoveryCoordinator(
    private val context: Context,
    private val mainHandler: Handler,
    private val isDestroyed: () -> Boolean
) {
    private var pendingSysProxyRecoveryStartRunnable: Runnable? = null
    private var pendingSysProxyRecoveryFinishRunnable: Runnable? = null
    private var sysProxyRecoveryActive = false

    fun schedule(delayMs: Long, reason: String) {
        pendingSysProxyRecoveryStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSysProxyRecoveryStartRunnable = null
        if (isDestroyed() || sysProxyRecoveryActive) return
        val task = Runnable {
            pendingSysProxyRecoveryStartRunnable = null
            if (isDestroyed() || sysProxyRecoveryActive) return@Runnable
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter?.isEnabled != true) {
                Log.i(TAG, "Skipped SysProxy recovery kick ($reason): Bluetooth disabled")
                return@Runnable
            }
            SysProxySettingsJobService.cancel(context)
            val started = WearSysProxySettingsEnforcer.beginSysProxySocketSwitchRecovery(context)
            if (!started) {
                SysProxySettingsJobService.schedule(context)
                Log.i(TAG, "Skipped SysProxy recovery kick ($reason)")
                return@Runnable
            }
            sysProxyRecoveryActive = true
            Log.i(
                TAG,
                "SysProxy recovery kick active ($reason); restoring runtime_type=3 in ${SYSPROXY_RECOVERY_HOLD_MS}ms"
            )
            val finishTask = Runnable {
                pendingSysProxyRecoveryFinishRunnable = null
                complete(reason)
            }
            pendingSysProxyRecoveryFinishRunnable = finishTask
            mainHandler.postDelayed(finishTask, SYSPROXY_RECOVERY_HOLD_MS)
        }
        pendingSysProxyRecoveryStartRunnable = task
        if (delayMs > 0L) {
            mainHandler.postDelayed(task, delayMs)
        } else {
            mainHandler.post(task)
        }
    }

    fun complete(reason: String) {
        pendingSysProxyRecoveryFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSysProxyRecoveryFinishRunnable = null
        if (!sysProxyRecoveryActive && !WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress()) return
        sysProxyRecoveryActive = false
        val status = WearSysProxySettingsEnforcer.finishSysProxySocketSwitchRecovery(context)
        SysProxySettingsJobService.schedule(context)
        Log.i(
            TAG,
            "SysProxy recovery kick finished ($reason): runtimeType=${status.runtimeType}, allApplied=${status.isAllApplied}"
        )
    }

    fun cancel(reason: String) {
        pendingSysProxyRecoveryStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSysProxyRecoveryStartRunnable = null
        if (sysProxyRecoveryActive || WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress()) {
            complete("cancelled:$reason")
        }
    }

    private companion object {
        const val TAG = "BleCentralKeepAlive"
    }
}
