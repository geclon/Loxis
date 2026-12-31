package com.gw7.netbridge.health.background

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import org.json.JSONObject

enum class HeartRateMode(val label: String) {
    CONTINUOUS("Continuously"), EVERY_10_MIN_STILL("Every 10 mins while still"), MANUAL_ONLY("Manual only")
}
enum class StressMode(val label: String) { CONTINUOUS("Continuously"), MANUAL_ONLY("Manual only") }

internal fun lowBattery(battery: Int): Boolean = battery in 0..15
internal fun powerPaused(saver: Boolean, battery: Int): Boolean = saver || lowBattery(battery)
internal fun sleepPowerPaused(battery: Int): Boolean = battery !in 16..100
internal fun sleepPowerPaused(c: Context): Boolean = sleepPowerPaused(
    c.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        ?: Int.MIN_VALUE
)
internal fun powerPaused(c: Context) = powerPaused(c.getSystemService(PowerManager::class.java).isPowerSaveMode,
    c.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))

/** Independent consent for passive history, overnight windows, and research samples. */
data class HealthSettings(
    val enabled: Boolean = false,
    val passive: Boolean = false,
    val overnight: Boolean = false,
    val rawPpg: Boolean = false,
    val scheduleStartHour: Int? = null,
    val scheduleEndHour: Int? = null,
    val heartRateMode: HeartRateMode = HeartRateMode.EVERY_10_MIN_STILL,
    val stressMode: StressMode = StressMode.MANUAL_ONLY,
    val sleepSpo2: Boolean = true,
    val sleepSkinTemp: Boolean = true,
    val highAlert: Boolean = false,
    val lowAlert: Boolean = false,
    val highBpm: Int = 120,
    val lowBpm: Int = 40,
    val sleepV2: Boolean = false,
    // Independent wearer opt-in; legacy spot flags never imply continuous access.
    val nightTemperature: Boolean = false,
    val shareNightTemperature: Boolean = false,
    val daytimeNaps: Boolean = false
) {
    init {
        require(highBpm in 100..200 && lowBpm in 30..60)
        require((scheduleStartHour == null && scheduleEndHour == null) ||
            (scheduleStartHour != null && scheduleEndHour != null &&
                scheduleStartHour in 0..23 && scheduleEndHour in 0..23 && scheduleStartHour != scheduleEndHour))
    }

    internal val whsActivityDesired get() = enabled && (passive ||
        overnight && (scheduleStartHour == null || sleepV2 && daytimeNaps))

    internal fun daytimeNapAllowed(hour: Int) = enabled && overnight && sleepV2 &&
        hour in 10..19 && !insideSchedule(hour) && (scheduleStartHour == null || daytimeNaps)

    internal val nightTemperatureSharing get() = enabled && overnight && sleepV2 &&
        nightTemperature && shareNightTemperature
    internal val continuous get() = enabled && heartRateMode == HeartRateMode.CONTINUOUS
    internal val checkStill get() = enabled && !continuous &&
        (heartRateMode == HeartRateMode.EVERY_10_MIN_STILL || stressMode == StressMode.CONTINUOUS)
    internal val background get() = enabled && (passive || overnight || continuous || checkStill)
    internal val alerts get() = continuous && (highAlert || lowAlert)

    /** Phone proposals use the legacy schema. Only the wearer can enable capture or sharing. */
    internal fun withWatchConsent(current: HealthSettings) = copy(
        enabled = current.enabled, passive = current.passive,
        rawPpg = overnight && current.rawPpg, sleepV2 = overnight && current.sleepV2,
        nightTemperature = current.enabled && overnight && current.sleepV2 && current.nightTemperature,
        shareNightTemperature = overnight && current.nightTemperatureSharing,
        daytimeNaps = current.daytimeNaps
    )

    internal fun json() = JSONObject().put("on", enabled).put("passive", passive).put("night", overnight)
        .put("raw", rawPpg).put("start", scheduleStartHour ?: -1).put("end", scheduleEndHour ?: -1)
        .put("daytimeNaps", daytimeNaps).put("sleepV2", sleepV2).put("hrMode",heartRateMode.name).put("stressMode",stressMode.name)
        .put("sleepSpo2",sleepSpo2).put("sleepTemp",sleepSkinTemp)
        .put("nightTemperature", enabled && overnight && sleepV2 && nightTemperature)
        .put("shareNightTemperatureV1", nightTemperatureSharing)
        .put("highAlert",highAlert).put("lowAlert",lowAlert).put("highBpm",highBpm).put("lowBpm",lowBpm)

    companion object {
        /** Applied only when the wearer chooses Enable Health, never during migration. */
        fun samsungDefaults() = HealthSettings(enabled = true, passive = true, overnight = true)

        internal fun fromJson(j: JSONObject): HealthSettings {
            val activity = j.getBoolean("passive")
            val night = j.getBoolean("night")
            // Previously passive HR was optional. Never opt local-only users into background sensors.
            val oldMode = if (activity) HeartRateMode.EVERY_10_MIN_STILL else HeartRateMode.MANUAL_ONLY
            return HealthSettings(j.getBoolean("on"), activity, night, j.getBoolean("raw"),
                j.optInt("start",-1).takeIf { it >= 0 }, j.optInt("end",-1).takeIf { it >= 0 },
                HeartRateMode.valueOf(j.optString("hrMode",oldMode.name)),
                StressMode.valueOf(j.optString("stressMode",StressMode.MANUAL_ONLY.name)),
                j.optBoolean("sleepSpo2",!night), j.optBoolean("sleepTemp",true),
                j.optBoolean("highAlert"), j.optBoolean("lowAlert"),
                j.optInt("highBpm",120), j.optInt("lowBpm",40),
                j.getBoolean("on") && night && j.opt("sleepV2") == true,
                j.getBoolean("on") && night && j.opt("sleepV2") == true && j.opt("nightTemperature") == true,
                j.opt("shareNightTemperatureV1") == true, j.opt("daytimeNaps") == true)
        }
    }

    internal fun insideSchedule(hour: Int): Boolean {
        val a = scheduleStartHour ?: return false
        val b = scheduleEndHour ?: return false
        return if (a < b) hour in a until b else hour >= a || hour < b
    }
}

internal const val FIVE_MINUTES = 300_000L
internal const val DAY = 86_400_000L
internal fun bucket(time: Long) = time - time % FIVE_MINUTES
internal fun stableId(key: String): String =
    java.util.UUID.nameUUIDFromBytes(("loxis.health.v1/" + key).toByteArray(Charsets.UTF_8)).toString()
