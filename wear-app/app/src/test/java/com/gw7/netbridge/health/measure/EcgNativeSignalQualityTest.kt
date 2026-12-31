package com.gw7.netbridge.health.measure

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Synthetic quality metadata/threshold regressions; not medical validation. */
class EcgNativeSignalQualityTest {
    @Test fun preciseGradeBoundariesAndMeasuredRateRequirement() {
        assertEquals(EcgSignalQuality.GOOD, classifyEcgSignalQuality(4.0, true))
        assertEquals(EcgSignalQuality.FAIR, classifyEcgSignalQuality(15.0, true))
        assertEquals(EcgSignalQuality.POOR, classifyEcgSignalQuality(32.0, true))
        assertEquals(EcgSignalQuality.GOOD, classifyEcgSignalQuality(9.999, true))
        assertEquals(EcgSignalQuality.FAIR, classifyEcgSignalQuality(10.0, true))
        assertEquals(EcgSignalQuality.FAIR, classifyEcgSignalQuality(25.0, true))
        assertEquals(EcgSignalQuality.POOR, classifyEcgSignalQuality(25.001, true))
        for (pct in listOf(0.0, 4.0, 15.0, 25.0, 32.0))
            assertEquals(EcgSignalQuality.POOR, classifyEcgSignalQuality(pct, false))
        assertEquals(EcgSignalQuality.POOR, classifyEcgSignalQuality(Double.NaN, true))
        assertEquals(EcgSignalQuality.POOR, classifyEcgSignalQuality(-1.0, true))
    }

    @Test fun integerMaskFractionDoesNotRoundTenPercentDownToGood() {
        val n = 12_500
        fun pct(clean: Int) = requireNotNull(ecgBadSqiPct(clean.toDouble() / n, n))
        assertEquals(10.0, pct(11_250), 0.0)
        assertEquals(25.0, pct(9_375), 0.0)
        assertEquals(EcgSignalQuality.GOOD, classifyEcgSignalQuality(pct(11_251), true))
        assertEquals(EcgSignalQuality.FAIR, classifyEcgSignalQuality(pct(11_250), true))
        assertEquals(EcgSignalQuality.FAIR, classifyEcgSignalQuality(pct(9_375), true))
        assertEquals(EcgSignalQuality.POOR, classifyEcgSignalQuality(pct(9_374), true))
    }

    @Test fun adaptiveFractionReflectsActualRejectedWindowLength() {
        val hz = 500
        val n = 25 * hz
        val windows = 7 // existing adaptive profile's equal 3–4 s blocks
        val badStart = 3 * n / windows
        val badEnd = 4 * n / windows
        val signal = DoubleArray(n) { i ->
            val t = i.toDouble() / hz
            if (i in badStart until badEnd) .35 * sin(2 * PI * 1.5 * t)
            else .6 * exp(-((t % 1.0 - .5) / .024).pow(2))
        }
        val profile = EcgDetectionProfile.adaptive(signal, hz, null)
        assertFalse(profile.qualifies(badStart, badEnd - 1))
        assertTrue(profile.qualifies(0, badStart - 1))
        assertTrue(profile.qualifies(badEnd, n - 1))
        val expected = 100.0 * (badEnd - badStart) / n
        val pct = requireNotNull(ecgBadSqiPct(profile.qualifiedFraction, n))
        assertEquals(expected, pct, 0.0)
        assertEquals(EcgSignalQuality.FAIR, classifyEcgSignalQuality(pct, true))
    }

    private fun native(ambiguousPolarity: Boolean): List<EcgTrace.Point> = List(15_000) { i ->
        val t = i / 500.0
        val sign = if (ambiguousPolarity && t.toInt() % 2 != 0) -1.0 else 1.0
        val pulse = sign * .7 * exp(-((t % 1.0 - .5) / .024).pow(2))
        EcgTrace.Point(1_000L + 2 * i, 146.0 + pulse, true)
    }

    @Test fun finalNativeGradeUsesExistingEvidenceWithoutChangingWaveformAdmission() {
        val good = requireNotNull(EcgTrace.processFull(native(false)))
        assertEquals(EcgSignalQuality.GOOD, good.signalQuality)
        assertEquals(0.0, good.badSqiPct!!, 0.0)
        assertEquals(60.0, good.bpm!!, .01)
        assertEquals(30_000, good.littleEndianMicrovolts.size)

        // A synthetic waveform with repeated alternating polarities can pass
        // display evidence but lacks the existing dominant-polarity rate
        // evidence. Final native admission must be POOR, never a guessed BPM.
        val poor = requireNotNull(EcgTrace.processFull(native(true)))
        assertEquals(EcgSignalQuality.POOR, poor.signalQuality)
        assertEquals(0.0, poor.badSqiPct!!, 0.0)
        assertNull(poor.bpm)
        assertEquals("withheld", poor.bpmSummary?.bpmStatus)
        assertEquals(30_000, poor.littleEndianMicrovolts.size)
    }

    @Test fun historicalManualResultHasNoInventedQuality() {
        val historical = EcgTrace.Result(ByteArray(12_500), 0, 1_000L,
            durationSec = 25, sampleRateHz = 250)
        assertNull(historical.signalQuality)
        assertNull(historical.badSqiPct)
    }
}
