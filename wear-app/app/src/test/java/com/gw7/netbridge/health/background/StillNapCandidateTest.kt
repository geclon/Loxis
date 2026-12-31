package com.gw7.netbridge.health.background

import org.junit.Assert.*
import org.junit.Test
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StillNapCandidateTest {
    private val minute = 60_000L
    private val identity = StepIdentity(StepAccessScope(9, "2026-12-29", "UTC", 0, "consent"), "step")
    private fun step(minuteOfCheck: Int) =
        StepWakeObservation(identity, 100, minuteOfCheck * minute, StepWakeScale.HARDWARE, "counter")

    private fun observe(prior: StillNapCandidate?, whenMinutes: Int,
                        step: StepWakeObservation? = step(whenMinutes), revision: Long = 1,
                        screenOff: Boolean = true, hr: Boolean = true) =
        StillNapCandidate.advance(prior, whenMinutes * minute, revision, screenOff, hr, step)

    @Test fun qualifiesOnThreeChecksWithTwentyMinuteSpanAndInclusiveGaps() {
        val one = observe(null, 1).candidate
        val two = observe(one, 8).candidate
        assertEquals(2, two?.streak)
        val qualified = observe(two, 21)
        assertEquals(3, qualified.candidate?.streak)
        assertEquals(SleepReason.QUALIFIED, qualified.reason)
        assertEquals(SleepReason.QUALIFIED, observe(observe(one, 19).candidate, 26).reason)
    }

    @Test fun shortSpanRollsForwardAndBadGapsOrRevisionStartFresh() {
        val one = observe(null, 1).candidate
        val two = observe(one, 8).candidate
        assertEquals(2, observe(two, 15).candidate?.streak)
        assertEquals(1, observe(one, 7).candidate?.streak)
        assertEquals(1, observe(one, 20).candidate?.streak)
        assertEquals(1, observe(one, 8, revision = 2).candidate?.streak)
        assertEquals(1, observe(one, 0).candidate?.streak)
    }

    @Test fun briefScreenInteractionInvalidatesFirstSampleAndIdleReceiverIsReleased() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(PowerManager::class.java)
        shadowOf(power).setIsInteractive(false)
        StillNapOwner.reset(SleepReason.INELIGIBLE)
        try {
            val first = StillNapOwner.beginSample(app) { true }!!
            shadowOf(power).setIsInteractive(true)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(power).setIsInteractive(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(power.isInteractive)
            assertFalse(StillNapOwner.isCurrent(first))
            val next = StillNapOwner.beginSample(app) { true }!!
            StillNapOwner.endSample(next)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(StillNapOwner.isCurrent(next))
        } finally {
            StillNapOwner.reset(SleepReason.INELIGIBLE)
        }
    }

    @Test fun invalidStepsScreenOrContactClearTheCandidate() {
        val one = observe(null, 1).candidate
        val current = step(8)
        for ((sample, reason) in listOf(
            null to SleepReason.NO_FRESH_STEPS,
            step(1) to SleepReason.NO_FRESH_STEPS,
            current.copy(observedElapsedMs = 8 * minute + 1) to SleepReason.NO_FRESH_STEPS,
            current.copy(count = 99) to SleepReason.NO_FRESH_STEPS,
            current.copy(count = 101) to SleepReason.STEP_INCREASE,
            current.copy(identity = identity.copy(generation = "other")) to SleepReason.NO_FRESH_STEPS,
            current.copy(scaleGeneration = "other") to SleepReason.NO_FRESH_STEPS,
            current.copy(scale = StepWakeScale.WHS_DAILY) to SleepReason.NO_FRESH_STEPS,
            current.copy(scale = StepWakeScale.WHS_DELTA) to SleepReason.NO_FRESH_STEPS,
        )) {
            val result = observe(one, 8, sample)
            assertNull(result.candidate)
            assertEquals(reason, result.reason)
        }
        assertEquals(SleepReason.SCREEN_ON, observe(one, 8, screenOff = false).reason)
        assertEquals(SleepReason.NO_CONTACT_HR, observe(one, 8, hr = false).reason)
    }
}
