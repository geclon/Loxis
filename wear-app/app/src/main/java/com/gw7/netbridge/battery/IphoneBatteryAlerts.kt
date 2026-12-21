package com.gw7.netbridge.battery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.gw7.netbridge.R
import com.gw7.netbridge.ancs.AncsNotificationPoster
import com.gw7.netbridge.getStringOrFallback

internal enum class BatteryAlert { LOW, HIGH }

internal data class BatteryLimits(val low: Int = 20, val high: Int = 100) {
    init { require(low in 1..99 && high in (low + 1)..100) }

    // Require a three-point recovery before repeating the same alert.
    fun evaluate(level: Int, previous: BatteryAlert?): BatteryAlert? = when {
        level <= low -> BatteryAlert.LOW
        level >= high -> BatteryAlert.HIGH
        previous == BatteryAlert.LOW && level < low + 3 -> previous
        previous == BatteryAlert.HIGH && level > high - 3 -> previous
        else -> null
    }
}

// The first reading establishes a baseline. Ignore repeated levels, reconnections
// and edits while already beyond a threshold.
internal class BatteryCrossings {
    private var initialized = false
    private var active: BatteryAlert? = null

    fun update(level: Int?, limits: BatteryLimits): BatteryAlert? {
        if (level == null) {
            initialized = false
            active = null
            return null
        }
        if (level !in 0..100) return null
        val next = limits.evaluate(level, active)
        val event = next.takeIf { initialized && next != active }
        initialized = true
        active = next
        return event
    }
}

internal class IphoneBatteryAlerts(private val context: Context) {
    private val crossings = BatteryCrossings()
    private var current: Int? = null
    private val prefs = context.getSharedPreferences("iphone_battery", Context.MODE_PRIVATE)
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    var enabled: Boolean
        get() = prefs.getBoolean(ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(ENABLED, value).apply()
            resetBaseline()
            if (!value) manager?.cancel(CHANNEL, 1)
        }

    var limits: BatteryLimits
        get() = BatteryLimits(prefs.getInt("low", 20), prefs.getInt("high", 100))
        set(value) {
            prefs.edit().putInt("low", value.low).putInt("high", value.high).apply()
            resetBaseline()
        }

    private fun resetBaseline() {
        crossings.update(null, limits)
        crossings.update(current, limits)
    }

    fun accept(level: Int?) {
        if (level != null && level !in 0..100) return
        current = level
        val event = crossings.update(level, limits) ?: return
        if (enabled && level != null) post(event, level)
    }

    private fun post(alert: BatteryAlert, level: Int) {
        if (!AncsNotificationPoster.canPostNotifications(context)) return
        val notifications = manager ?: return
        if (!notifications.areNotificationsEnabled()) return
        val title = context.getStringOrFallback(R.string.iphone_battery, "iPhone battery")
        val text = when (alert) {
            BatteryAlert.LOW -> context.getStringOrFallback(R.string.iphone_battery_low_alert, "Low battery · %1\$d%%", level)
            BatteryAlert.HIGH -> context.getStringOrFallback(R.string.iphone_battery_high_alert, "Charge reached %1\$d%%", level)
        }
        try {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_HIGH))
            if (notifications.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
            val open = PendingIntent.getActivity(context, 0, Intent(context, BatteryAlertsActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            notifications.notify(CHANNEL, 1, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_phone_battery)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setCategory(Notification.CATEGORY_STATUS)
                .setLocalOnly(true)
                .setAutoCancel(true)
                .build())
        } catch (_: SecurityException) {
            // Permission may be revoked between the check and posting.
        }
    }

    private companion object {
        const val ENABLED = "enabled"
        private const val CHANNEL = "iphone_battery"
    }
}
