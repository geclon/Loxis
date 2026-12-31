package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthWire
import java.util.Base64
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NightPowerTest {
    private val start = 12_000_000L
    private fun hr(t: Long, n: Int) = SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, t,
        (listOf(60, 0, 1, n) + List(n) { listOf(1000, 0) }.flatten()).map { SensorValue(intValue = it) },
        SensorSource.SAMSUNG)

    @Test fun packedAndIndividualReportsKeepAllBeatsAndPulseOnlyDoesNotInventIntervals() {
        for (mode in 0..2) {
            val grid = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            var beats = 0
            var epochs = 0
            fun drain(until: Long) {
                while (true) {
                    val row = grid.takeElapsed(until) ?: break
                    assertEquals(6.0, row.values["hrBins"])
                    assertFalse(HealthWire.legacySleep(row).values.containsKey("hrBins"))
                    assertEquals(row, HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
                    val count = row.payloadBase64?.let { Base64.getDecoder().decode(it).size / 4 } ?: 0
                    assertEquals(if (mode == 0) 0 else 30, count)
                    beats += count
                    epochs++
                }
            }
            repeat(60) { minute ->
                val base = start + minute * 60_000
                drain(base + 60_000 - 65_000)
                grid.samsung(List(60) { i -> hr(base + 500 + i * 1000,
                    when (mode) { 0 -> 0; 1 -> 1; else -> if (i == 0) 60 else 0 }) }, seq, base + 60_000)
            }
            drain(start + 3_600_000)
            assertEquals(120, epochs)
            assertEquals(if (mode == 0) 0 else 3600, beats)
            assertEquals(0, grid.lateIbi)
            assertEquals(if (mode == 2) 60 else 0, grid.ibiBatches)
        }
    }

    @Test fun prefixIsAlignedAndCappedAndGapsStayUnknown() {
        val history = MotionHistory()
        val axes = listOf(9.81f, 0f, 0f).map { SensorValue(floatValue = it) }
        fun epoch(e: Int): Boolean {
            var quiet = false
            repeat(750) { bin ->
                quiet = history.add(SensorSample(HealthTrackers.ACCELEROMETER_CONTINUOUS,
                    start + 30_000L * e + 40L * bin, axes))
            }
            return quiet
        }
        for (e in 0..240) {
            if (e == 230) continue
            val quiet = epoch(e)
            if (e == 23 || e == 231) assertFalse(quiet)
            if (e == 24) assertTrue(quiet)
        }
        val active = start + 241 * 30_000
        val prefix = history.take(active)
        assertEquals(120, prefix.size)
        val missing = prefix[109]
        assertEquals("unknown", missing.quality)
        assertEquals(mapOf("sessionMs" to prefix.first().startMs.toDouble(), "accSamples" to 0.0), missing.values)
        assertNull(missing.payloadBase64)
        prefix.forEachIndexed { i, row ->
            HealthWire.validate(row)
            assertEquals(prefix.first().startMs + i * 30_000L, row.startMs)
            assertEquals(prefix.first().startMs.toDouble(), row.values["sessionMs"])
            assertNull(row.payloadBase64)
        }
        assertEquals(active, SleepEpochGrid(prefix.first().startMs, preCount = prefix.size).next)
        assertTrue(history.take(active).isEmpty())
        epoch(0); epoch(1)
        assertEquals(1, history.take(start + 60_000, start + 30_000).size)
    }

    @Test fun cpuLockEndsWithTheWriteEvenIfTheSessionIsCancelled() = kotlinx.coroutines.runBlocking {
        val power = SleepPower(org.robolectric.RuntimeEnvironment.getApplication())
        fun latest() = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()
        assertTrue(power.commit { assertTrue(latest().isHeld); true })
        assertFalse(latest().isHeld)
        try {
            power.commit { assertTrue(latest().isHeld); throw kotlinx.coroutines.CancellationException("stop") }
            fail("Cancellation must escape the write")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertFalse(latest().isHeld)
        }
    }

    @Test fun onlyExplicitWristSensorStatesMayTriggerAutomaticCapture() {
        assertEquals(false, WristContact.decodeContact(0f))
        assertEquals(true, WristContact.decodeContact(1f))
        for (invalid in listOf(null, Float.NaN, -1f, 0.5f, 2f, Float.POSITIVE_INFINITY))
            assertNull(WristContact.decodeContact(invalid))
    }

    @Test fun extendedMotionRequiresActualWakeUpAndReservedCapacity() {
        fun plan(max: Int, reserved: Int, wake: Boolean = true, optIn: Boolean = true) =
            MotionPlan.active(max, reserved, wake, optIn)
        assertEquals(120_000_000, plan(3750, 3750).batchUs)
        assertEquals(30_000_000, plan(7500, 3749).batchUs)
        assertEquals(30_000_000, plan(7500, 0).batchUs)
        assertEquals(30_000_000, plan(7500, 7500, wake = false).batchUs)
        assertEquals(30_000_000, plan(7500, 7500, optIn = false).batchUs)
        assertEquals(3_200_000, plan(100, 100).batchUs)
        assertEquals(0, plan(0, 0).batchUs)
        assertEquals(30_000_000, plan(3749, 7500).batchUs)
        assertFalse(plan(7500, 7500, wake = false).wake)
    }

    @Test fun fifoAndReturnToSleep() {
        assertEquals(0, MotionPlan.latency(0, true))
        assertEquals(3_200_000, MotionPlan.latency(100, false))
        assertEquals(30_000_000, MotionPlan.latency(10000, false))
        assertEquals(180_000_000, MotionPlan.latency(10000, true))
        val tail = NightTail()
        assertFalse(tail.finished(start, true))
        assertFalse(tail.finished(start + 300_000, false))
        assertFalse(tail.finished(start + 1_200_000, true))
        assertFalse(tail.finished(start + 2_399_999, true))
        assertTrue(tail.finished(start + 2_400_000, true))
    }

    @Test fun earlyWakeSuppressesScheduledRestartUntilMorningOnly() {
        val s = HealthSettings(enabled = true, overnight = true, sleepV2 = true, scheduleStartHour = 22, scheduleEndHour = 9)
        for (t in listOf("2026-12-26T23:00:00Z", "2026-12-27T08:10:00Z")) {
            assertEquals(Instant.parse("2026-12-27T09:00:00Z").toEpochMilli(),
                wakeHoldUntil(s, Instant.parse(t).toEpochMilli(), ZoneOffset.UTC))
        }
    }

    @Test fun awakeThresholdUsesActiveSlotsAndNapHasItsOwnMinimum() {
        val zone = "Europe/Kyiv"
        for (active in listOf(25, 59, 60)) {
            val context = sleepCaptureContext(active, nap = false, confirmation = 1, eligibleEnd = true, zone = zone)
            val pre = 100
            val record = context.record(start, start + (active + pre) * 30_000L, pre, active)
            HealthWire.validate(record)
            assertEquals((if (active >= 60) 1 else 0).toDouble(), record.values.getValue("role"), 0.0)
            assertEquals(active.toDouble(), record.values.getValue("activeEpochs"), 0.0)
        }
        assertEquals(0, sleepCaptureContext(39, true, 1, true, zone).role)
        assertEquals(2, sleepCaptureContext(40, true, 1, true, zone).role)
        assertEquals(0, sleepCaptureContext(120, false, 0, true, zone).role)
    }

    @Test fun automaticDaytimeNapClassificationMatchesDurationAndStartHour() {
        val zone = java.time.ZoneId.of("Europe/Kyiv")
        val afternoon = java.time.ZonedDateTime.of(2026, 12, 29, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
        val night = java.time.ZonedDateTime.of(2026, 12, 29, 23, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertTrue(isAutoDaytimeNapStart(manualBed = false, isNap = false, scheduleStartHour = null, startMs = afternoon, zoneId = zone.id))
        assertFalse(isAutoDaytimeNapStart(manualBed = false, isNap = false, scheduleStartHour = null, startMs = night, zoneId = zone.id))
        assertFalse(isAutoDaytimeNapStart(manualBed = true, isNap = false, scheduleStartHour = null, startMs = afternoon, zoneId = zone.id))
        assertFalse(isAutoDaytimeNapStart(false, false, 22, afternoon, zone.id, AutomaticSleepMode.SCHEDULED_NIGHT))
        assertTrue(isAutoDaytimeNapStart(false, false, 22, afternoon, zone.id, AutomaticSleepMode.WHS_DAYTIME_NAP))

        val shortAuto = sleepCaptureContext(45, nap = false, confirmation = 2, eligibleEnd = true, zone = zone.id, autoNap = true)
        assertEquals(2, shortAuto.role)
        assertEquals(2, shortAuto.confirmation)
        HealthWire.validate(shortAuto.record(afternoon, afternoon + 45 * 30_000L, 0, 45))

        val mediumAuto = sleepCaptureContext(140, nap = false, confirmation = 2, eligibleEnd = true, zone = zone.id, autoNap = true)
        assertEquals(2, mediumAuto.role)
        assertEquals(2, mediumAuto.confirmation)

        // Long automatic daytime sleep (90+ min) stays main sleep.
        val longAuto = sleepCaptureContext(180, nap = false, confirmation = 2, eligibleEnd = true, zone = zone.id, autoNap = true)
        assertEquals(1, longAuto.role)
        assertEquals(2, longAuto.confirmation)

        // Brief automatic sleep (20-29 min) at night also classifies as nap.
        val briefNightAuto = sleepCaptureContext(45, nap = false, confirmation = 2, eligibleEnd = true, zone = zone.id, autoNap = false)
        assertEquals(2, briefNightAuto.role)
        assertEquals(2, briefNightAuto.confirmation)

        // Under 20 min stays diagnostic.
        assertEquals(0, sleepCaptureContext(39, nap = false, confirmation = 2, eligibleEnd = true, zone = zone.id, autoNap = true).role)
        // Unconfirmed or ineligible end stays diagnostic.
        assertEquals(0, sleepCaptureContext(100, nap = false, confirmation = 0, eligibleEnd = true, zone = zone.id, autoNap = true).role)
        assertEquals(0, sleepCaptureContext(100, nap = false, confirmation = 2, eligibleEnd = false, zone = zone.id, autoNap = true).role)
        // Overnight auto 60+ epochs stays main sleep.
        assertEquals(1, sleepCaptureContext(100, nap = false, confirmation = 2, eligibleEnd = true, zone = zone.id, autoNap = false).role)
    }

    @Test fun scheduledWakeUsesLocalEndAcrossSpringDst() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val settings = HealthSettings(enabled = true, overnight = true, sleepV2 = true,
            scheduleStartHour = 22, scheduleEndHour = 7)
        val wake = Instant.parse("2026-03-28T23:30:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-03-29T05:00:00Z").toEpochMilli(), wakeHoldUntil(settings, wake, zone))
        assertEquals(Instant.parse("2026-03-29T19:00:00Z").toEpochMilli(), nextPreWindowAfterWake(settings, wake, zone))
    }

}
