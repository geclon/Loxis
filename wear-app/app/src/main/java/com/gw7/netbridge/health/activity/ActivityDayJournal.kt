package com.gw7.netbridge.health.activity

import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

internal data class ActivityInterval(val startMs: Long, val endMs: Long) {
    init {
        require(startMs >= 0L && endMs > startMs)
    }
    val durationMs: Long get() = endMs - startMs
}

internal data class ActivityDayEntry(
    val day: LocalDate,
    val zoneId: String,
    val intervals: MutableList<ActivityInterval> = mutableListOf(),
    var workoutsCount: Int = 0,
    var observed: Boolean = false,
    var invalidated: Boolean = false,
    var finalized: Boolean = false
)

/**
 * Pure, testable, reboot-safe local calendar day accumulator for `activityDayV1`.
 * Tracks only genuinely observed movement intervals and valid IANA time zones.
 */
internal class ActivityDayJournal {
    private val days = linkedMapOf<LocalDate, ActivityDayEntry>()

    fun observeDayCoverage(timestampMs: Long, zoneId: String) {
        if (timestampMs < 0L || !HealthWire.validTimeZone(zoneId)) return
        val zone = ZoneId.of(zoneId)
        val day = Instant.ofEpochMilli(timestampMs).atZone(zone).toLocalDate()
        val entry = days[day]
        if (entry == null) {
            days[day] = ActivityDayEntry(day = day, zoneId = zoneId, observed = true)
            return
        }
        if (entry.finalized || entry.invalidated) return
        if (entry.zoneId != zoneId) {
            entry.invalidated = true
            entry.intervals.clear()
            return
        }
        entry.observed = true
    }

    fun recordPassiveInterval(
        startMs: Long,
        endMs: Long,
        steps: Int,
        meters: Double,
        zoneId: String,
        nowMs: Long
    ) {
        if (steps <= 0 && (!meters.isFinite() || meters <= 0.0)) return
        recordActiveInterval(startMs, endMs, zoneId, nowMs, isWorkout = false)
    }

    fun recordWorkoutActiveInterval(
        startMs: Long,
        endMs: Long,
        activeDurationMs: Long,
        zoneId: String,
        nowMs: Long
    ) {
        if (startMs < 0L || endMs <= startMs || endMs > nowMs || activeDurationMs <= 0L) return
        if (!HealthWire.validTimeZone(zoneId)) return
        val clampedActive = activeDurationMs.coerceAtMost(endMs - startMs)
        val activeEnd = (startMs + clampedActive).coerceAtMost(endMs)
        recordActiveInterval(startMs, activeEnd, zoneId, nowMs, isWorkout = true)
    }

    private fun recordActiveInterval(
        startMs: Long,
        endMs: Long,
        zoneId: String,
        nowMs: Long,
        isWorkout: Boolean
    ) {
        if (startMs < 0L || endMs <= startMs || endMs > nowMs) return
        if (!HealthWire.validTimeZone(zoneId)) return
        val zone = ZoneId.of(zoneId)
        val firstDay = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
        val lastDay = Instant.ofEpochMilli(endMs - 1L).atZone(zone).toLocalDate()

        var cursor = firstDay
        var countedWorkout = false
        while (!cursor.isAfter(lastDay)) {
            val dayStart = cursor.atStartOfDay(zone).toInstant().toEpochMilli()
            val dayEnd = cursor.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val segStart = maxOf(startMs, dayStart)
            val segEnd = minOf(endMs, dayEnd)
            if (segEnd > segStart) {
                val entry = days.getOrPut(cursor) {
                    ActivityDayEntry(day = cursor, zoneId = zoneId, observed = true)
                }
                if (!entry.finalized && !entry.invalidated) {
                    if (entry.zoneId != zoneId) {
                        entry.invalidated = true
                        entry.intervals.clear()
                    } else {
                        entry.observed = true
                        mergeInterval(entry.intervals, ActivityInterval(segStart, segEnd))
                        if (isWorkout && !countedWorkout) {
                            entry.workoutsCount += 1
                            countedWorkout = true
                        }
                    }
                }
            }
            cursor = cursor.plusDays(1)
        }
    }

    fun markDayFinalized(day: LocalDate) {
        days[day]?.let { entry ->
            if (!entry.invalidated) { entry.finalized = true }
        }
    }

    fun completedDays(nowMs: Long, zoneId: String): List<HealthRecord> {
        if (!HealthWire.validTimeZone(zoneId)) return emptyList()
        val closed = mutableListOf<HealthRecord>()
        val sortedDays = days.keys.sorted()
        for (day in sortedDays) {
            val entry = days[day] ?: continue
            if (entry.finalized || entry.invalidated || !entry.observed) continue
            if (!HealthWire.validTimeZone(entry.zoneId)) {
                entry.invalidated = true
                continue
            }
            val dayZone = ZoneId.of(entry.zoneId)
            val startMs = day.atStartOfDay(dayZone).toInstant().toEpochMilli()
            val endMs = day.plusDays(1).atStartOfDay(dayZone).toInstant().toEpochMilli()
            val duration = endMs - startMs
            if (duration <= 0L || nowMs < endMs) continue

            val activeMs = entry.intervals.sumOf { it.durationMs }.coerceIn(0L, duration)
            val id = UUID.nameUUIDFromBytes(
                "loxis.health.v1/activityDayV1/$day/${entry.zoneId}".toByteArray(Charsets.UTF_8)
            ).toString()
            val record = HealthRecord(
                id = id,
                kind = HealthWire.ACTIVITY_DAY_V1,
                startMs = startMs,
                endMs = endMs,
                values = mapOf(
                    "version" to 1.0,
                    "provider" to 1.0,
                    "policy" to 0.0,
                    "maxActiveDurationMs" to activeMs.toDouble(),
                    "observedMs" to duration.toDouble(),
                    "expectedMs" to duration.toDouble(),
                    "complete" to 1.0
                ),
                source = "wear",
                quality = "measured",
                payloadBase64 = null,
                timeZoneIdentifier = entry.zoneId
            )
            HealthWire.validate(record)
            closed.add(record)
        }
        return closed
    }

    fun closeCompletedDays(nowMs: Long, zoneId: String): List<HealthRecord> {
        val closed = completedDays(nowMs, zoneId)
        for (record in closed) {
            val dayZone = record.timeZoneIdentifier ?: continue
            val day = Instant.ofEpochMilli(record.startMs).atZone(ZoneId.of(dayZone)).toLocalDate()
            markDayFinalized(day)
        }
        pruneOldDays(nowMs)
        return closed
    }

    internal fun pruneCompleted(nowMs: Long) = pruneOldDays(nowMs)

    fun activeDurationMsForDay(day: LocalDate): Long {
        val entry = days[day] ?: return 0L
        if (entry.invalidated) return 0L
        return entry.intervals.sumOf { it.durationMs }
    }

    fun workoutsCountForDay(day: LocalDate): Int {
        val entry = days[day] ?: return 0
        if (entry.invalidated) return 0
        return entry.workoutsCount
    }

    fun completedDaysCount(): Int = days.values.count { it.finalized && !it.invalidated }

    private fun pruneOldDays(nowMs: Long) {
        val cutoff = Instant.ofEpochMilli(nowMs).atZone(ZoneId.of("UTC")).toLocalDate().minusDays(30)
        val iter = days.entries.iterator()
        while (iter.hasNext()) {
            val (day, entry) = iter.next()
            if ((entry.finalized || entry.invalidated) && day.isBefore(cutoff)) {
                iter.remove()
            }
        }
    }

    fun toJson(): String {
        val arr = JSONArray()
        for (entry in days.values) {
            val ivArr = JSONArray()
            for (iv in entry.intervals) {
                ivArr.put(JSONArray().put(iv.startMs).put(iv.endMs))
            }
            arr.put(
                JSONObject()
                    .put("day", entry.day.toString())
                    .put("zone", entry.zoneId)
                    .put("intervals", ivArr)
                    .put("workouts", entry.workoutsCount)
                    .put("observed", entry.observed)
                    .put("invalidated", entry.invalidated)
                    .put("finalized", entry.finalized)
            )
        }
        return JSONObject().put("v", 1).put("days", arr).toString()
    }

    companion object {
        private fun mergeInterval(list: MutableList<ActivityInterval>, added: ActivityInterval) {
            list.add(added)
            list.sortBy { it.startMs }
            val merged = ArrayList<ActivityInterval>(list.size)
            for (iv in list) {
                if (merged.isEmpty()) {
                    merged.add(iv)
                } else {
                    val last = merged.last()
                    if (iv.startMs <= last.endMs) {
                        merged[merged.lastIndex] = ActivityInterval(last.startMs, maxOf(last.endMs, iv.endMs))
                    } else {
                        merged.add(iv)
                    }
                }
            }
            list.clear()
            list.addAll(merged)
        }

        fun fromJson(text: String): ActivityDayJournal {
            val journal = ActivityDayJournal()
            if (text.isBlank()) return journal
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return journal
            if (root.optInt("v", 0) != 1) return journal
            val arr = root.optJSONArray("days") ?: return journal
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val day = runCatching { LocalDate.parse(obj.getString("day")) }.getOrNull() ?: continue
                val zone = obj.optString("zone", "")
                if (!HealthWire.validTimeZone(zone)) continue
                val ivs = mutableListOf<ActivityInterval>()
                val ivArr = obj.optJSONArray("intervals")
                if (ivArr != null) {
                    for (j in 0 until ivArr.length()) {
                        val pair = ivArr.optJSONArray(j) ?: continue
                        if (pair.length() < 2) continue
                        val s = pair.optLong(0, -1L)
                        val e = pair.optLong(1, -1L)
                        if (s >= 0L && e > s) {
                            mergeInterval(ivs, ActivityInterval(s, e))
                        }
                    }
                }
                journal.days[day] = ActivityDayEntry(
                    day = day,
                    zoneId = zone,
                    intervals = ivs,
                    workoutsCount = obj.optInt("workouts", 0).coerceAtLeast(0),
                    observed = obj.optBoolean("observed", false),
                    invalidated = obj.optBoolean("invalidated", false),
                    finalized = obj.optBoolean("finalized", false)
                )
            }
            return journal
        }
    }
}
