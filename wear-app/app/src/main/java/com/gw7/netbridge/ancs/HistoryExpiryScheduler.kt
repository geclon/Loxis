package com.gw7.netbridge.ancs

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log

/** Best-effort physical cleanup. The ledger itself enforces the exact cutoff on every read. */
internal object HistoryExpiryScheduler {
    internal const val EXPIRE = "com.loxis.wear.action.PRUNE_LOCAL_NOTIFICATION_HISTORY"
    internal const val WINDOW_MS = 10L * 60 * 1000
    private const val REQUEST = 0x4849

    /** [expiresAtMillis] is the earliest expiry across the store, or null when it is empty. */
    fun schedule(context: Context, expiresAtMillis: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, HistoryExpiryReceiver::class.java).setAction(EXPIRE)
        val flags = PendingIntent.FLAG_IMMUTABLE or
            (if (expiresAtMillis == null) PendingIntent.FLAG_NO_CREATE else 0)
        try {
            val operation = PendingIntent.getBroadcast(context, REQUEST, intent, flags) ?: return
            if (expiresAtMillis == null) {
                alarms.cancel(operation)
                operation.cancel()
            } else {
                // One per app, no extras, no wake-up, no repeating or exact-alarm permission.
                alarms.setWindow(AlarmManager.RTC, expiresAtMillis, WINDOW_MS, operation)
            }
        } catch (_: RuntimeException) {
            // OS refusal must not disable read-time expiry or break notification delivery.
            Log.w("LoxisHistoryExpiry", "History cleanup could not be scheduled")
        }
    }
}

/** Private entry point, separate from the direct-boot-aware bridge receiver. */
class HistoryExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!accepts(intent?.action)) return
        val app = context.applicationContext
        if (app.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
        val pending = goAsync()
        Thread({
            try {
                WearNotificationHistory.reconcile(app)
            } catch (_: Exception) {
                // Log no causes, identifiers, notification contents, or store paths.
                Log.w("LoxisHistoryExpiry", "History cleanup deferred until next reconciliation")
            } finally {
                pending.finish()
            }
        }, "LoxisHistoryExpiry").start()
    }

    internal companion object {
        fun accepts(action: String?) = when (action) {
            HistoryExpiryScheduler.EXPIRE, Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED -> true
            else -> false
        }
    }
}
