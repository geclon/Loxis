package com.gw7.netbridge.health.ipc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

object HealthPermissions {
    const val ADDITIONAL = "com.samsung.android.hardware.sensormanager.permission.READ_ADDITIONAL_HEALTH_DATA"
    const val BACKGROUND = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    fun background(sdk: Int, target: Int) = if (sdk >= 36 && target >= 36) BACKGROUND else "android.permission.BODY_SENSORS_BACKGROUND"
    fun requiredFor(context: Context, trackerType: String, source: SensorSource = SensorSource.SAMSUNG): Set<String> =
        requiredFor(trackerType, Build.VERSION.SDK_INT, context.applicationInfo.targetSdkVersion, source)
    internal fun requiredFor(trackerType: String, sdk: Int, target: Int, source: SensorSource = SensorSource.SAMSUNG): Set<String> {
        val granular = sdk >= 36 && target >= 36
        val body = Manifest.permission.BODY_SENSORS
        val activity = Manifest.permission.ACTIVITY_RECOGNITION
        return when (trackerType) {
            HealthTrackers.HEART_RATE_CONTINUOUS, HealthTrackers.HEART_BEAT_CONTINUOUS -> setOf(if (granular) "android.permission.health.READ_HEART_RATE" else body)
            HealthTrackers.ACCELEROMETER_CONTINUOUS -> if (source == SensorSource.SAMSUNG) setOf(activity) else emptySet()
            HealthTrackers.SPO2_ON_DEMAND -> setOf(if (granular) "android.permission.health.READ_OXYGEN_SATURATION" else body)
            HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS -> setOf(if (granular) "android.permission.health.READ_SKIN_TEMPERATURE" else body)
            HealthTrackers.SWEAT_LOSS -> setOf(activity, if (granular) ADDITIONAL else body)
            in HealthTrackers.samsungTypes -> setOf(if (granular) ADDITIONAL else body)
            else -> emptySet()
        }
    }
    /** Request foreground and background in separate interactions. A restricted grant
     * missing from the system settings page must remain unavailable. */
    internal fun nextHeartGrant(sdk: Int, target: Int, granted: (String) -> Boolean): String? {
        val foreground = requiredFor(HealthTrackers.HEART_RATE_CONTINUOUS, sdk, target, SensorSource.WEAR).single()
        if (!granted(foreground)) return foreground
        return if (sdk >= 33) background(sdk, target).takeUnless(granted) else null
    }
    internal fun nextHeartGrant(context: Context) =
        nextHeartGrant(Build.VERSION.SDK_INT, context.applicationInfo.targetSdkVersion) {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    fun backgroundAllowedFor(context: Context, tracker: String, source: SensorSource): Boolean {
        if (tracker in HealthTrackers.foregroundOnly) return false
        val required = requiredFor(context, tracker, source)
        if (required.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) return false
        val body = required.any { it == Manifest.permission.BODY_SENSORS || it.startsWith("android.permission.health.") || it == ADDITIONAL }
        return !body || Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(background(Build.VERSION.SDK_INT,context.applicationInfo.targetSdkVersion)) == PackageManager.PERMISSION_GRANTED
    }
    fun missingFor(context: Context, trackerType: String, source: SensorSource = SensorSource.SAMSUNG): Set<String> =
        requiredFor(context, trackerType, source).filterTo(mutableSetOf()) { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
}
