package com.gw7.netbridge.health.activity

import android.content.Context
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.sync.HealthWire
import java.io.File
import java.time.Instant
import java.time.ZoneId

data class TodayActivitySummary(
    val activeMinutes: Int = 0,
    val workoutsCount: Int = 0,
    val completedDaysCount: Int = 0
)

/**
 * Android wrapper around [ActivityDayJournal], persisted atomically in `noBackupFilesDir`.
 */
object DailyActivityTracker {
    private const val FILE_NAME = "loxis_activity_journal_v1.json"
    private val lock = Any()

    private fun journalFile(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, FILE_NAME)

    private fun loadLocked(context: Context): ActivityDayJournal {
        val file = journalFile(context)
        if (!file.exists()) return ActivityDayJournal()
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
        return ActivityDayJournal.fromJson(text)
    }

    private fun saveLocked(context: Context, journal: ActivityDayJournal) {
        val file = journalFile(context)
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "$FILE_NAME.tmp")
        tmp.writeText(journal.toJson(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun onPassiveData(
        context: Context,
        intervals: List<Pair<Long, Long>>,
        zoneId: String = ZoneId.systemDefault().id,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!HealthWire.validTimeZone(zoneId)) return
        synchronized(lock) {
            val journal = loadLocked(context)
            journal.observeDayCoverage(nowMs, zoneId)
            for ((startMs, endMs) in intervals) {
                journal.recordPassiveInterval(
                    startMs = startMs,
                    endMs = endMs,
                    steps = 1,
                    meters = 0.0,
                    zoneId = zoneId,
                    nowMs = nowMs
                )
            }
            saveLocked(context, journal)
        }
    }

    fun onWorkoutCompleted(
        context: Context,
        startMs: Long,
        endMs: Long,
        activeDurationMs: Long,
        zoneId: String = ZoneId.systemDefault().id,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!HealthWire.validTimeZone(zoneId)) return
        synchronized(lock) {
            val journal = loadLocked(context)
            journal.observeDayCoverage(nowMs, zoneId)
            journal.recordWorkoutActiveInterval(startMs, endMs, activeDurationMs, zoneId, nowMs)
            saveLocked(context, journal)
        }
    }

    suspend fun recordPassiveAndFlush(
        context: Context,
        store: HealthRecordStore,
        intervals: List<Pair<Long, Long>>,
        zoneId: String = ZoneId.systemDefault().id,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (!HealthWire.validTimeZone(zoneId)) return 0
        val settings = store.settings()
        val canFlush = settings.enabled && settings.passive
        val pendingRecords = synchronized(lock) {
            val journal = loadLocked(context)
            journal.observeDayCoverage(nowMs, zoneId)
            for ((startMs, endMs) in intervals) {
                journal.recordPassiveInterval(
                    startMs = startMs,
                    endMs = endMs,
                    steps = 1,
                    meters = 0.0,
                    zoneId = zoneId,
                    nowMs = nowMs
                )
            }
            saveLocked(context, journal)
            if (canFlush) journal.completedDays(nowMs, zoneId) else emptyList()
        }
        if (pendingRecords.isEmpty()) return 0
        return appendAndMarkFinalized(context, store, pendingRecords, nowMs)
    }

    suspend fun flushCompletedDays(
        context: Context,
        store: HealthRecordStore,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val settings = store.settings()
        if (!settings.enabled || !settings.passive) return 0
        val zoneId = ZoneId.systemDefault().id
        val pendingRecords = synchronized(lock) {
            val journal = loadLocked(context)
            journal.observeDayCoverage(nowMs, zoneId)
            saveLocked(context, journal)
            journal.completedDays(nowMs, zoneId)
        }
        if (pendingRecords.isEmpty()) return 0
        return appendAndMarkFinalized(context, store, pendingRecords, nowMs)
    }

    private suspend fun appendAndMarkFinalized(
        context: Context,
        store: HealthRecordStore,
        records: List<com.gw7.netbridge.health.sync.HealthRecord>,
        nowMs: Long
    ): Int {
        val appendedDays = mutableListOf<java.time.LocalDate>()
        for (record in records) {
            if (store.append(record)) {
                val dayZone = record.timeZoneIdentifier ?: continue
                appendedDays.add(Instant.ofEpochMilli(record.startMs).atZone(ZoneId.of(dayZone)).toLocalDate())
            } else {
                break
            }
        }
        if (appendedDays.isNotEmpty()) {
            // Re-load under lock so concurrent onPassiveData/onWorkoutCompleted updates are never overwritten.
            synchronized(lock) {
                val journal = loadLocked(context)
                for (day in appendedDays) {
                    journal.markDayFinalized(day)
                }
                journal.pruneCompleted(nowMs)
                saveLocked(context, journal)
            }
        }
        return appendedDays.size
    }

    fun todaySummary(
        context: Context,
        nowMs: Long = System.currentTimeMillis()
    ): TodayActivitySummary {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return synchronized(lock) {
            val journal = loadLocked(context)
            TodayActivitySummary(
                activeMinutes = (journal.activeDurationMsForDay(today) / 60_000L).toInt(),
                workoutsCount = journal.workoutsCountForDay(today),
                completedDaysCount = journal.completedDaysCount()
            )
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            journalFile(context).delete()
            File(context.applicationContext.noBackupFilesDir, "$FILE_NAME.tmp").delete()
        }
    }
}
