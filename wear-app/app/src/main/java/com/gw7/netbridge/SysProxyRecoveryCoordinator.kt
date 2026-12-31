package com.gw7.netbridge

import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.provider.Settings
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SYSPROXY_RECOVERY_HOLD_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SYSPROXY_RECOVERY_START_DELAY_MS

internal class SysProxyRecoveryCoordinator(
    private val context: Context,
    private val mainHandler: Handler,
    private val sdk: Int = Build.VERSION.SDK_INT,
    private val isDestroyed: () -> Boolean
) {
    private var pendingSysProxyRecoveryStartRunnable: Runnable? = null
    private var pendingSysProxyRecoveryFinishRunnable: Runnable? = null
    private var sysProxyRecoveryActive = false
    private var bootKickScheduled = false
    private val bootState by lazy {
        context.createDeviceProtectedStorageContext().getSharedPreferences("sysproxy_boot", Context.MODE_PRIVATE)
    }

    /** Also called on Bluetooth-on if the delayed startup check found the adapter off. */
    fun scheduleAtBootIfNeeded(restartDelay: Boolean = false): Boolean {
        if (ProxyPsmSignal.usesSettingsOnPlatform(sdk)) return false
        val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        if (bootCount < 0 || bootCount == bootState.getInt(LAST_BOOT_KICK, -1)) return false
        if (!bootKickScheduled || restartDelay) {
            bootKickScheduled = false
            schedule(SYSPROXY_RECOVERY_START_DELAY_MS, "boot", bootCount)
        }
        return true
    }

    fun schedule(delayMs: Long, reason: String) = schedule(delayMs, reason, bootCount = null)

    private fun schedule(delayMs: Long, reason: String, bootCount: Int?) {
        if (ProxyPsmSignal.usesSettingsOnPlatform(sdk) || isDestroyed() ||
            sysProxyRecoveryActive || bootKickScheduled
        ) return
        pendingSysProxyRecoveryStartRunnable?.let { mainHandler.removeCallbacks(it) }
        bootKickScheduled = bootCount != null
        val task = Runnable {
            pendingSysProxyRecoveryStartRunnable = null
            bootKickScheduled = false
            if (isDestroyed() || sysProxyRecoveryActive) return@Runnable
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter?.isEnabled != true) {
                Log.i(TAG, "Skipped SysProxy recovery kick ($reason): Bluetooth disabled")
                return@Runnable
            }
            SysProxySettingsJobService.cancel(context)
            val started = WearSysProxySettingsEnforcer.beginSysProxySocketSwitchRecovery(context, afterBoot = bootCount != null)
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
                val restored = complete(reason)
                if (restored && bootCount != null) bootState.edit().putInt(LAST_BOOT_KICK, bootCount).apply()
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

    private fun complete(reason: String): Boolean {
        pendingSysProxyRecoveryFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSysProxyRecoveryFinishRunnable = null
        if (!sysProxyRecoveryActive && !WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress()) return false
        sysProxyRecoveryActive = false
        val status = WearSysProxySettingsEnforcer.finishSysProxySocketSwitchRecovery(context)
        SysProxySettingsJobService.schedule(context)
        Log.i(
            TAG,
            "SysProxy recovery kick finished ($reason): runtimeType=${status.runtimeType}, allApplied=${status.isAllApplied}"
        )
        return status.isRuntimeTypeOk
    }

    fun cancel(reason: String) {
        pendingSysProxyRecoveryStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSysProxyRecoveryStartRunnable = null
        bootKickScheduled = false
        if (sysProxyRecoveryActive || WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress()) {
            complete("cancelled:$reason")
        }
    }

    private companion object {
        const val TAG = "BleCentralKeepAlive"
        const val LAST_BOOT_KICK = "last_boot_kick"
    }
}
