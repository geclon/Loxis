package com.gw7.netbridge.health.background

/** Independent consent for passive history, overnight windows, and research samples. */
data class HealthSettings(
    val enabled: Boolean = false,
    val passive: Boolean = false,
    val overnight: Boolean = false,
    val rawPpg: Boolean = false,
    val scheduleStartHour: Int? = null,
    val scheduleEndHour: Int? = null,
    val activeMinutes: Int = 3,
    val restMinutes: Int = 12
) {
    init {
        require(activeMinutes in 1..5 && restMinutes in 5..60)
        require((scheduleStartHour == null && scheduleEndHour == null) ||
            (scheduleStartHour != null && scheduleEndHour != null &&
                scheduleStartHour in 0..23 && scheduleEndHour in 0..23 && scheduleStartHour != scheduleEndHour))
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
