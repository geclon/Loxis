package com.gw7.netbridge.health.activity

import com.gw7.netbridge.health.sync.HealthWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActivityDayJournalTest {

    @Test
    fun mergesOverlappingIntervalsAndRejectsInvalidOnes() {
        val zone = "Europe/Kyiv"
        val zid = ZoneId.of(zone)
        val dayStart = LocalDate.of(2026, 3, 15).atStartOfDay(zid).toInstant().toEpochMilli()
        val nowMs = dayStart + 12 * 3_600_000L

        val journal = ActivityDayJournal()
        journal.observeDayCoverage(dayStart + 1_000L, zone)
        // Overlapping intervals: [10m..30m] and [20m..45m] -> merged 35m
        journal.recordPassiveInterval(dayStart + 600_000L, dayStart + 1_800_000L, steps = 1200, meters = 800.0, zoneId = zone, nowMs = nowMs)
        journal.recordPassiveInterval(dayStart + 1_200_000L, dayStart + 2_700_000L, steps = 1500, meters = 1000.0, zoneId = zone, nowMs = nowMs)
        // Zero-step / negative / future intervals must be ignored
        journal.recordPassiveInterval(dayStart + 3_000_000L, dayStart + 3_600_000L, steps = 0, meters = 0.0, zoneId = zone, nowMs = nowMs)
        journal.recordPassiveInterval(dayStart + 4_000_000L, dayStart + 3_900_000L, steps = 100, meters = 50.0, zoneId = zone, nowMs = nowMs)
        journal.recordPassiveInterval(nowMs + 10_000L, nowMs + 60_000L, steps = 100, meters = 50.0, zoneId = zone, nowMs = nowMs)

        assertEquals(2_100_000L, journal.activeDurationMsForDay(LocalDate.of(2026, 3, 15)))
        // Incomplete day must not be emitted yet
        assertTrue(journal.closeCompletedDays(nowMs, zone).isEmpty())
    }

    @Test
    fun dstSpringForward23HourDayEmitsExactDurationAndPassesWireValidation() {
        val zone = "America/New_York"
        val zid = ZoneId.of(zone)
        // 2026-03-08 is DST spring-forward in America/New_York (23-hour civil day)
        val dstDay = LocalDate.of(2026, 3, 8)
        val startMs = dstDay.atStartOfDay(zid).toInstant().toEpochMilli()
        val endMs = dstDay.plusDays(1).atStartOfDay(zid).toInstant().toEpochMilli()
        val expectedDuration = 23L * 3_600_000L
        assertEquals(expectedDuration, endMs - startMs)

        val journal = ActivityDayJournal()
        journal.observeDayCoverage(startMs + 60_000L, zone)
        journal.recordWorkoutActiveInterval(startMs + 3_600_000L, startMs + 5_400_000L, 1_800_000L, zone, endMs + 1_000L)

        val closed = journal.closeCompletedDays(endMs + 1_000L, zone)
        assertEquals(1, closed.size)
        val record = closed.single()
        HealthWire.validate(record)
        assertEquals(HealthWire.ACTIVITY_DAY_V1, record.kind)
        assertEquals(zone, record.timeZoneIdentifier)
        assertEquals(expectedDuration.toDouble(), record.values["observedMs"]!!, 0.0)
        assertEquals(expectedDuration.toDouble(), record.values["expectedMs"]!!, 0.0)
        assertEquals(1_800_000.0, record.values["maxActiveDurationMs"]!!, 0.0)
        assertEquals(1.0, record.values["complete"]!!, 0.0)

        // Never duplicated on subsequent flush
        assertTrue(journal.closeCompletedDays(endMs + 60_000L, zone).isEmpty())
    }

    @Test
    fun rejectsFixedOffsetAndInvalidatesMidDayZoneChange() {
        val journal = ActivityDayJournal()
        val t0 = ZonedDateTime.of(2026, 4, 10, 10, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        journal.observeDayCoverage(t0, "GMT+3")
        journal.recordPassiveInterval(t0, t0 + 60_000L, 100, 70.0, "GMT+3", t0 + 120_000L)
        assertTrue(journal.closeCompletedDays(t0 + 100_000_000L, "UTC").isEmpty())

        // Valid zone, then mid-day zone change invalidates that civil day
        journal.observeDayCoverage(t0, "Europe/London")
        journal.recordPassiveInterval(t0, t0 + 600_000L, 500, 350.0, "Europe/London", t0 + 700_000L)
        journal.observeDayCoverage(t0 + 3_600_000L, "Europe/Paris")
        assertTrue(journal.closeCompletedDays(t0 + 200_000_000L, "Europe/Paris").isEmpty())
    }

    @Test
    fun jsonRoundTripPreservesState() {
        val zone = "Europe/Berlin"
        val t0 = ZonedDateTime.of(2026, 5, 1, 9, 0, 0, 0, ZoneId.of(zone)).toInstant().toEpochMilli()
        val j1 = ActivityDayJournal()
        j1.observeDayCoverage(t0, zone)
        j1.recordWorkoutActiveInterval(t0, t0 + 1_200_000L, 1_200_000L, zone, t0 + 1_300_000L)

        val j2 = ActivityDayJournal.fromJson(j1.toJson())
        assertEquals(1_200_000L, j2.activeDurationMsForDay(LocalDate.of(2026, 5, 1)))
        assertEquals(1, j2.workoutsCountForDay(LocalDate.of(2026, 5, 1)))
    }
}
