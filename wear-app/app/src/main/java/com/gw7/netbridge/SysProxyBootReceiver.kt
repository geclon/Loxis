package com.gw7.netbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Direct-boot-aware receiver that restores native Wear SysProxy `Settings.Global` flags and
 * arms [SysProxySettingsJobService] right after watch boot, app update, or unlock.
 *
 * Must NOT touch Credential-Encrypted (CE) storage because [Intent.ACTION_LOCKED_BOOT_COMPLETED]
 * is delivered before the user unlocks the watch.
 */
class SysProxyBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val shuttingDown = action == Intent.ACTION_SHUTDOWN || action == ACTION_QUICKBOOT_POWEROFF
        if (
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            !shuttingDown
        ) {
            return
        }

        WearSysProxySettingsEnforcer.setSetupSkipped(context, false)
        if (shuttingDown) return

        Log.i(TAG, "Received $action; enforcing Wear SysProxy settings and scheduling watcher")
        WearSysProxySettingsEnforcer.ensureApplied(context)
        SysProxySettingsJobService.schedule(context)

        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val started = BleCentralKeepAliveService.startIfEligible(context)
            Log.i(TAG, "BleCentralKeepAliveService.startIfEligible -> $started")
        }
    }

    companion object {
        internal const val ACTION_QUICKBOOT_POWEROFF = "android.intent.action.QUICKBOOT_POWEROFF"
        private const val TAG = "SysProxyBootReceiver"
    }
}
