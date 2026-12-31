package com.gw7.netbridge.health.sync

import com.gw7.netbridge.health.background.ExplicitSleepBoundary
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import kotlinx.coroutines.runBlocking
import com.gw7.netbridge.health.background.ManualNightBounds
import com.gw7.netbridge.health.background.SleepCaptureContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepContextWireTest {
    private val id = "31415926-0000-4000-8000-000000000000"

    @Test fun sidecarRoundTripRejectsUnknownFieldsRangesAndGridMismatch() {
        val row = SleepCaptureContext(2, 1, "Europe/Kyiv").record(30_000L, 42 * 30_000L, 1, 40)
        assertEquals(row, HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
        val noZone = row.copy(timeZoneIdentifier = null)
        assertEquals(noZone, HealthWire.decodeRecord(HealthWire.encodeRecord(noZone)))
        for (invalid in listOf(
            row.copy(source = "samsung"), row.copy(quality = "unknown"), row.copy(payloadBase64 = "AA=="),
            row.copy(timeZoneIdentifier = "+03:00"), row.copy(timeZoneIdentifier = "Europe/\u041a\u0438\u0457\u0432"),
            row.copy(timeZoneIdentifier = "x".repeat(65)), row.copy(startMs = 30_001L), row.copy(endMs = row.endMs + 1),
            row.copy(values = row.values + ("unknown" to 0.0)), row.copy(values = row.values - "preEpochs"),
            row.copy(values = row.values + ("activeEpochs" to 39.5)), row.copy(values = row.values + ("role" to 3.0)),
            row.copy(values = row.values + ("confirmation" to -1.0))
        )) assertThrows(IllegalArgumentException::class.java) { HealthWire.validate(invalid) }
        val json = HealthWire.encodeRecord(row)
        assertThrows(IllegalArgumentException::class.java) {
            HealthWire.decodeRecord(json.replace("\"version\":1", "\"version\":1,\"version\":1"))
        }
    }

    @Test fun captureZoneDoesNotBecomeAuthoritativeAgainAfterSwitchingBack() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Kyiv"))
            val bounds = ManualNightBounds(ExplicitSleepBoundary(10L, 100L))
            assertEquals("Europe/Kyiv", bounds.captureTimeZone())
            bounds.observeTimeZone("Asia/Tokyo")
            assertNull(bounds.captureTimeZone())
        } finally { TimeZone.setDefault(original) }
    }

    @Test fun activityDayUsesActualLocalMidnightsIncludingDst() {
        val zone = ZoneId.of("America/New_York")
        for ((date, hours) in listOf("2026-03-08" to 23, "2026-11-01" to 25, "2026-11-02" to 24)) {
            val day = LocalDate.parse(date)
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val expected = hours * 3_600_000.0
            assertEquals(expected, (end - start).toDouble(), 0.0)
            val row = HealthRecord(id, HealthWire.ACTIVITY_DAY_V1, start, end,
                mapOf("version" to 1.0, "provider" to 1.0, "policy" to 0.0, "maxActiveDurationMs" to 41.0,
                    "observedMs" to expected, "expectedMs" to expected, "complete" to 1.0),
                "wear", "measured", timeZoneIdentifier = zone.id)
            assertEquals(row, HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
            for (invalid in listOf(
                row.copy(timeZoneIdentifier = null), row.copy(startMs = start + 1, endMs = end + 1),
                row.copy(values = row.values + ("observedMs" to expected - 1)),
                row.copy(values = row.values + ("maxActiveDurationMs" to 41.5)),
                row.copy(values = row.values + ("maxActiveDurationMs" to expected + 1)),
                row.copy(values = row.values + ("provider" to 2.0)),
                row.copy(values = row.values + ("complete" to 0.0))
            )) assertThrows(IllegalArgumentException::class.java) { HealthWire.validate(invalid) }
        }
    }

    @Test fun hiddenActivityEvidenceCannotConsumeTheFirstLegacyQueueSlot() = runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val store = HealthRecordStore(app)
        val zone = ZoneId.of("America/New_York")
        val now = java.time.Instant.now()
        val day = now.atZone(zone).toLocalDate().minusDays(1)
        val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val duration = (end - start).toDouble()
        val settings = HealthSettings(enabled = true, passive = true)
        val activity = HealthRecord(id, HealthWire.ACTIVITY_DAY_V1, start, end,
            mapOf("version" to 1.0, "provider" to 1.0, "policy" to 0.0, "maxActiveDurationMs" to 0.0,
                "observedMs" to duration, "expectedMs" to duration, "complete" to 1.0),
            "wear", "measured", timeZoneIdentifier = zone.id)
        val vital = HealthRecord("31415926-0000-4000-8000-000000000001", "heartRate",
            end, end, mapOf("bpm" to 70.0), "wear", "measured")
        try {
            store.configure(settings, start - 1L)
            assertTrue(store.append(activity))
            assertTrue(store.append(vital))
            assertEquals(listOf(vital), store.pending(1))
            assertEquals(listOf(activity), store.pending(1, includeEnergyContext = true))
            store.configure(settings.copy(passive = false), now.toEpochMilli())
            assertEquals(listOf(vital), store.pending(1, includeEnergyContext = true))
        } finally { HealthRecordStore.closeForTest(app) }
    }
}
