package com.gw7.netbridge.health.measure

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Synthetic adversarial evidence fixtures, not patient traces or medical classification. */
class EcgAdaptivePeakAdversarialTest {
    private fun duration(hz: Int) = if (hz == 500) 30 else 25
    private fun waveform(hz: Int, sample: (Int, Double) -> Double): DoubleArray =
        DoubleArray(hz * duration(hz)) { i -> sample(i, i.toDouble() / hz) }
    private fun reject(hz: Int, x: DoubleArray) {
        assertNull("artifact-only waveform at $hz Hz must not become usable just because thresholds adapt",
            EcgPulseEvidence.assess(x, hz, measured = x))
    }

    @Test fun adaptiveThresholdNeverPromotesLowAndBroadbandNoise() {
        for (hz in listOf(250, 500)) {
            var rng = 0x13579bdfL
            fun noise(): Double {
                rng = (rng * 1664525L + 1013904223L) and 0xffffffffL
                return 2.0 * ((rng ushr 8).toDouble() / 16777216.0) - 1.0
            }
            // Nonzero but sub-floor noise can appear repeatable in tiny windows.
            reject(hz, waveform(hz) { _, _ -> .045 * noise() })
            // Adaptive percentile contrast must still distinguish broadband noise.
            reject(hz, waveform(hz) { _, _ -> .30 * noise() })
        }
    }

    @Test fun periodicFiftyHertzBurstsDoNotBecomeSixtyBpmEvents() {
        for (hz in listOf(250, 500)) {
            reject(hz, waveform(hz) { _, t ->
                val phase = t % 1.0
                if (phase >= .25 && phase < .37) .8 * sin(2.0 * PI * 50.0 * t) else 0.0
            })
        }
    }

    @Test fun repeatingAsymmetricSawtoothAndBroadArtifactsFailMorphology() {
        for (hz in listOf(250, 500)) {
            // A recurring sharp transition with a long asymmetric decay may
            // drive threshold and recurrence checks, but is not a narrow pulse.
            reject(hz, waveform(hz) { _, t ->
                val phase = t % 1.0
                when {
                    phase >= .25 && phase < .258 -> .8 * (phase - .25) / .008
                    phase >= .258 && phase < .388 -> .8 * (1.0 - (phase - .258) / .130)
                    else -> 0.0
                }
            })
            reject(hz, waveform(hz) { _, t ->
                val d = (t % 1.0 - .5) / .130
                .7 * exp(-d * d)
            })
        }
    }

    @Test fun uniformlyRapidAlternatingMorphologyIsNotEvidenceOfSecondaryWaves() {
        for (hz in listOf(250, 500)) {
            val seconds = duration(hz)
            // Uniform 244ms gaps, with edge margins to keep count below the
            // existing 4-events/sec cap. Alternate broad low-slope shapes
            // satisfy the morphology and slope heuristics for a secondary,
            // but there is no short/long pairing evidence whatsoever.
            val centers = (750 until seconds * 1000 - 750 step 244).toList()
            val samples = DoubleArray(seconds * hz)
            for ((j, center) in centers.withIndex()) {
                val sigma = if (j % 2 == 0) .011 else .043
                val amplitude = if (j % 2 == 0) .80 else .46
                for (i in samples.indices) {
                    val d = (i.toDouble() / hz - center / 1000.0) / sigma
                    if (d in -5.0..5.0) samples[i] += amplitude * exp(-d * d)
                }
            }
            assertNull("uniform rapid cadence is ambiguous, not a series of proven secondary waves",
                EcgPulseEvidence.assess(samples, hz, measured = samples))
        }
    }
    private fun fastTrain(hz: Int, variable: Boolean): Pair<DoubleArray, Int> {
        val seconds = duration(hz)
        val centers = mutableListOf(250)
        var i = 0
        while (true) {
            val gap = if (!variable) 320 else if (i++ % 2 == 0) 300 else 350
            val next = centers.last() + gap
            if (next >= seconds * 1000 - 150) break
            centers.add(next)
        }
        val signal = DoubleArray(hz * seconds)
        for ((j, center) in centers.withIndex()) {
            // Both are measured narrow pulses. Alternating width makes the
            // second slope less than half the first, despite identical amplitude.
            // Their 300-350ms spacing must not by itself identify a T-wave.
            val sigma = if (j % 2 == 0) .015 else .036
            for (k in signal.indices) {
                val d = (k.toDouble() / hz - center / 1000.0) / sigma
                if (d in -5.0..5.0) signal[k] += .65 * exp(-d * d)
            }
        }
        return signal to centers.size
    }

    @Test fun recurringLowerSlopeFastPulsesCannotBeBlindlySuppressedToHalfRate() {
        for (hz in listOf(250, 500)) for (variable in listOf(false, true)) {
            val (samples, count) = fastTrain(hz, variable)
            val result = requireNotNull(EcgPulseEvidence.assess(samples, hz, measured = samples))
            assertTrue("do not systematically discard alternate real measured deflections at $hz Hz",
                result.deflectionCount * 5 >= count * 4)
            // Ambiguous morphology may withhold the optional estimate. If a
            // rate is supplied, it must not report the false 92-94 BPM half-rate.
            result.bpm?.let { assertTrue("false half/double-rate estimate $it", it in 165.0..205.0) }
        }
    }
}

