package com.gw7.netbridge.health.background

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

class WakeReviewTest {
    @Test fun missingEpochShouldBreakMotionStreak() {
        val d = WakeDetector()
        assertFalse(d.onEpoch(60, 0.5, 0L))
        assertFalse(d.onEpoch(61, 0.5, 30_000L))
        assertFalse(d.onEpoch(62, null, 60_000L))
        d.onScreenOn(70_000L)
        assertFalse("Only one high epoch after a gap", d.onEpoch(63, 0.5, 90_000L))
    }
    @Test fun missingMotionShouldNotItselfTriggerWake() {
        val d = WakeDetector()
        for(i in 60..62) assertFalse(d.onEpoch(i, 0.5, (i-60)*30_000L))
        d.onScreenOn(70_000L)
        d.onScreenOff()
        assertFalse("Unobserved slot after a brief locked screen-on", d.onEpoch(63, null, 90_000L))
    }
    @Test fun delayedPreScreenMotionCannotCorroborateNewScreenSession() {
        val d = WakeDetector()
        d.onScreenOn(200_000L)
        assertFalse(d.onEpoch(60, 0.5, 100_000L, 200_000L))
        assertFalse(d.onEpoch(61, 0.5, 130_000L, 200_000L))
        assertFalse(d.onEpoch(62, 0.5, 160_000L, 200_000L))
        // A later genuinely high epoch can corroborate; delivery time never did.
        assertTrue(d.onEpoch(63, 0.5, 220_000L, 220_000L))
    }
    @Test fun staleReplayAndMissingSlotsCannotCreateConsecutiveMotion() {
        val d = WakeDetector()
        d.onScreenOn(500_000L)
        assertFalse(d.onEpoch(60, 0.5, 100_000L, 500_000L))
        assertFalse(d.onEpoch(61, 0.5, 130_000L, 500_000L))
        assertFalse(d.onEpoch(62, 0.5, 160_000L, 500_000L))
        assertFalse(d.onUserPresent(501_000L))
        assertFalse(d.onEpoch(63, 0.5, 510_000L, 510_000L))
        assertFalse(d.onEpoch(63, 0.5, 510_000L, 511_000L))
        assertFalse(d.onEpoch(65, 0.5, 570_000L, 570_000L))
        assertFalse(d.onEpoch(66, 0.5, 600_000L, 600_000L))
        assertTrue(d.onEpoch(67, 0.5, 630_000L, 630_000L))
    }
    @Test fun eightHoursHaveExactly960EpochsDespiteSensorGaps() {
        val start = 60000L
        val grid = SleepEpochGrid(start)
        repeat(960) { i ->
            val t = start + i * 30000L
            if (i % 10 != 0) for (beat in 0..36) grid.addBeat(t + beat * 800L, 800, t + 30000L)
            val r = requireNotNull(grid.takeElapsed(t + 30000L))
            assertEquals(t, r.startMs)
            assertEquals(t + 30000L, r.endMs)
            if (i % 10 == 0) assertNull(r.payloadBase64)
            else assertEquals(75.0, r.values["hrMedianBpm"]!!, 0.001)
        }
        assertNull(grid.takeElapsed(start + 960 * 30000L + 29999))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeReviewStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @After fun close() = HealthRecordStore.closeForTest(context)

    @Test fun earlyWakeHoldsBothModesUntilScheduleEndWithoutInventingSensorReadings() = runBlocking {
        val store = HealthRecordStore(context)
        val zone = ZoneId.systemDefault()
        val day = LocalDate.now(zone).minusDays(1)
        val wake = day.atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
        val end = day.atTime(7, 0).atZone(zone).toInstant().toEpochMilli()
        for (v2 in listOf(false, true)) {
            store.configure(HealthSettings(), wake - 100)
            val settings = HealthSettings(enabled = true, passive = true, overnight = true, sleepV2 = v2,
                scheduleStartHour = 22, scheduleEndHour = 7)
            store.configure(settings, wake - 90)
            assertTrue(store.activity(wake - 1, true, wake))
            store.markAwake(wake)
            store.markAwake(wake + 1) // repeated finalization is a control signal, not a measurement
            val reopened = HealthRecordStore(context)
            assertTrue(reopened.holdingWake(end - 1))
            assertFalse(reopened.holdingWake(end))
            assertNull(reopened.asleepSince())
            assertEquals(listOf(1.0), reopened.pending(10).map { it.values["asleep"] })
            // A replay timestamp at/before the recorded wake remains history.
            assertTrue(reopened.activity(wake, true, wake + 2))
            assertNull(reopened.asleepSince())
            // V2 distinguishes a genuinely newer ASLEEP from a late callback.
            // Legacy continues to honour its established schedule-wide hold.
            assertTrue(reopened.activity(wake + 2, true, wake + 2))
            if (v2) {
                assertEquals(wake + 2, reopened.asleepSince())
                assertFalse(reopened.holdingWake(wake + 2))
                assertEquals(PreEligibility.POST_WAKE, reopened.preEligibility(settings, wake + 2, zone))
            } else assertNull(reopened.asleepSince())
            assertTrue(reopened.activity(end, true, end))
            assertEquals(end, reopened.asleepSince())
        }
    }

    @Test fun newOvernightConsentRejectsAnEarlierWakeWithoutRearmingTheHold() = runBlocking {
        val store = HealthRecordStore(context)
        val wake = System.currentTimeMillis() - 600_000L
        val settings = HealthSettings(enabled = true, overnight = true, passive = true)
        store.configure(HealthSettings(), wake - 2)
        store.configure(settings, wake - 1)
        store.markAwake(wake)
        assertTrue(store.holdingWake(wake + 1))
        store.configure(settings.copy(highBpm = 125), wake + 1)
        assertTrue(store.holdingWake(wake + 2))
        store.configure(settings.copy(overnight = false), wake + 3)
        store.configure(settings, wake + 4)
        assertTrue(store.activity(wake + 5, true, wake + 5))
        store.markAwake(wake) // queued before permission was revoked
        assertFalse(store.holdingWake(wake + 6))
        assertEquals(wake + 5, store.asleepSince())
    }
}
