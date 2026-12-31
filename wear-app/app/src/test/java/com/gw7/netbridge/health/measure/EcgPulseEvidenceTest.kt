package com.gw7.netbridge.health.measure

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Synthetic evidence checks only, not clinical validation or user health data. */
class EcgPulseEvidenceTest {
    private fun pulses(hz: Int, polarity: Double = 1.0, amplitude: Double = 1.0,
                       times: List<Double> = List(25) { it + .5 }): DoubleArray =
        DoubleArray(25 * hz) { i ->
            val t = i.toDouble() / hz
            times.sumOf { polarity * amplitude * exp(-((t - it) / .024).pow(2)) }
        }

    @Test fun repeatedProminentMeasuredDeflectionsRetainRateAtBothRatesAndPolarities() {
        for (hz in listOf(250, 500)) for (sign in listOf(-1.0, 1.0)) {
            val signal = pulses(hz, sign, .15)
            val result = requireNotNull(EcgPulseEvidence.assess(signal, hz, measured = signal))
            assertEquals(25, result.deflectionCount)
            assertEquals(60.0, result.bpm!!, .01)
        }
    }

    @Test fun variableTimingCanUseActualAdjacentIntervalsWithoutInventingPeaks() {
        for (hz in listOf(250, 500)) {
            val times = List(25) { it + if (it % 2 == 0) .25 else .65 }
            val signal = pulses(hz, times = times)
            val result = requireNotNull(EcgPulseEvidence.assess(signal, hz, measured = signal))
            assertEquals(25, result.deflectionCount)
            // 24 actual intervals alternate 0.6 and 1.4s, giving their median of 1s.
            assertEquals(60.0, requireNotNull(result.bpm), .05)
        }
    }

    @Test fun broadOscillationFlatNoiseAndSparseJumpsDoNotSupportARecording() {
        for (hz in listOf(250, 500)) {
            for (signal in listOf(
                DoubleArray(25 * hz) { .001 },
                DoubleArray(25 * hz) { .5 * sin(2 * PI * it / hz) },
                DoubleArray(25 * hz) { i -> .08 * sin(2 * PI * 13 * i / hz) + .06 * sin(2 * PI * 21 * i / hz) },
                pulses(hz, amplitude = .01),
                pulses(hz, times = listOf(2.5, 3.5, 4.5)),
                DoubleArray(25 * hz) { i ->
                    val t = i.toDouble() / hz
                    if (t in 2.0..3.0 || t in 10.0..11.0 || t in 20.0..21.0)
                        exp(-(t % 1.0) / .18) else .02 * sin(2 * PI * 13 * t)
                }
            )) assertNull(EcgPulseEvidence.assess(signal, hz, measured = signal))
        }
    }

    @Test fun ringingCannotSubstituteForActualMultipointDeflections() {
        for (hz in listOf(250, 500)) {
            // A deliberately plausible filtered pulse train, but original
            // observations contain only isolated spikes or only plateaus.
            val filtered = pulses(hz)
            val spikes = DoubleArray(filtered.size) { i -> if (i % hz == hz / 2) 3.8 else 0.0 }
            val plateau = DoubleArray(filtered.size) { i -> if (i % hz >= hz / 2) 1.0 else 0.0 }
            assertNull(EcgPulseEvidence.assess(filtered, hz, measured = spikes))
            assertNull(EcgPulseEvidence.assess(filtered, hz, measured = plateau))
        }
    }

    @Test fun deliberatelyExcludedNoisySecondDoesNotMakeARateIntervalAcrossIt() {
        for (hz in listOf(250, 500)) {
            val x = pulses(hz)
            val clean = BooleanArray(25) { it != 10 }
            val result = requireNotNull(EcgPulseEvidence.assess(x, hz, clean, x))
            assertEquals(24, result.deflectionCount)
            assertEquals(60.0, result.bpm!!, .01)
            assertNull(EcgPulseEvidence.assess(x, hz, BooleanArray(25) { it < 5 }, x))
        }
    }
}
