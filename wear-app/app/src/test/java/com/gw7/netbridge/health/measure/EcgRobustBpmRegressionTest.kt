package com.gw7.netbridge.health.measure

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Known synthetic deflection times only. A wellness-rate regression, not diagnostic validation. */
class EcgRobustBpmRegressionTest {
    private data class Beat(val seconds: Double, val sign: Double = 1.0, val amplitude: Double = 1.0)
    private fun signal(hz: Int, beats: List<Beat>, duration: Int = 25): DoubleArray =
        DoubleArray(duration * hz) { i ->
            val t = i.toDouble() / hz
            beats.sumOf { b -> b.sign * b.amplitude * exp(-((t - b.seconds) / .024).pow(2)) }
        }

    private fun median(values: List<Double>): Double {
        val ordered = values.sorted()
        return (ordered[(ordered.size - 1)/2] + ordered[ordered.size/2]) / 2.0
    }

    private fun expectedRate(hz: Int, intervals: List<Pair<Double, Double>>): Double {
        // Independent oracle from the known synthetic events and actual sample quantization,
        // never the detector's candidate list or a nominal number inferred from waveform shape.
        val rr = intervals.map { (a, b) -> ((b*hz).roundToInt() - (a*hz).roundToInt()) / hz.toDouble() }
        val first = median(rr)
        return 60.0 / median(rr.filter { it in .250..2.000 && it <= 1.55*first })
    }

    private fun assessUnchanged(filtered: DoubleArray, measured: DoubleArray, hz: Int,
                               clean: BooleanArray? = null,
                               diagnostics: MutableList<EcgPulseEvidence.Diagnostic> = mutableListOf()): EcgPulseEvidence.Assessment {
        val beforeFiltered = filtered.copyOf()
        val beforeMeasured = measured.copyOf()
        val result = requireNotNull(EcgPulseEvidence.assess(filtered, hz, cleanWindows = clean,
            measured = measured, diagnostic = { diagnostics.add(it) })) { "measured waveform rejected" }
        assertArrayEquals("estimator altered the filtered waveform", beforeFiltered, filtered, 0.0)
        assertArrayEquals("estimator altered actual samples", beforeMeasured, measured, 0.0)
        return result
    }

    @Test fun actualVariableAdjacentIntervalsSupportARateDespiteTwoOppositePolarityArtifacts() {
        val intervals = doubleArrayOf(.72, 1.08, .86, 1.26, .91, .67)
        val times = mutableListOf<Double>()
        var t = .5
        var index = 0
        while (t < 24.55) {
            times.add(t); t += intervals[index++ % intervals.size]
        }
        val obstructed = setOf(3, 9) // both 1.26s genuine RR, each split by a separate artifact
        val validPairs = times.zipWithNext().filterIndexed { k, _ -> k !in obstructed }
        for (hz in listOf(250, 500)) for (polarity in listOf(-1.0, 1.0)) {
            val beats = times.mapIndexed { k, time -> Beat(time, polarity, if (k % 2 == 0) .95 else 1.05) } +
                obstructed.map { k -> Beat((times[k] + times[k+1])/2.0, -polarity, 1.0) }
            val observed = signal(hz, beats)
            val result = assessUnchanged(observed, observed.copyOf(), hz)
            assertEquals("trace must retain the actual evidence", beats.size, result.deflectionCount)
            assertEquals(expectedRate(hz, validPairs), requireNotNull(result.bpm), 1.0)
            assertEquals(validPairs.size, requireNotNull(result.bpmSummary).adjacentPairs)
        }
    }

    @Test fun aLongMissedIntervalIsDiscardedWithoutInventingAnIntermediateBeatOrDeletingTheRate() {
        val allTimes = List(25) { it + .5 }
        val times = allTimes.filterIndexed { i, _ -> i != 11 }
        for (hz in listOf(250, 500)) {
            val observed = signal(hz, times.map { Beat(it) })
            val result = assessUnchanged(observed, observed.copyOf(), hz)
            assertEquals(24, result.deflectionCount)
            assertEquals(23, requireNotNull(result.bpmSummary).adjacentPairs)
            assertEquals(22, requireNotNull(result.bpmSummary).validRrCount)
            assertEquals(60.0, requireNotNull(result.bpm), .02)
        }
    }

    @Test fun badWindowNeverCreatesAnAdjacentIntervalAcrossTheExcludedMeasurement() {
        val times = List(25) { it + .5 }
        for (hz in listOf(250, 500)) {
            val observed = signal(hz, times.map { Beat(it, -1.0) })
            val clean = BooleanArray(25) { it != 10 && it != 11 }
            val result = assessUnchanged(observed, observed.copyOf(), hz, clean)
            assertEquals(23, result.deflectionCount)
            assertEquals(21, requireNotNull(result.bpmSummary).adjacentPairs)
            assertEquals(21, requireNotNull(result.bpmSummary).validRrCount)
            assertEquals(60.0, requireNotNull(result.bpm), .02)
        }
    }

    @Test fun insufficientActualAdjacentEvidenceWithDominantPolarityKeepsWaveformButWithholdsBpm() {
        val times = List(25) { it + .5 }
        // Eight interleaved opposite-polarity artifacts interrupt eight of the
        // 24 genuine intervals. Dominant polarity is 25/33 (~76%), but only
        // sixteen genuine adjacent RR seconds actually remain (64% coverage).
        // Dropping the artifact and joining its neighbors would falsely claim
        // 96% coverage of this recording.
        val obstructed = (0 until 24 step 3).toList()
        val beats = times.map { Beat(it) } + obstructed.map { k ->
            Beat((times[k] + times[k+1])/2.0, -1.0)
        }
        for (hz in listOf(250, 500)) {
            val observed = signal(hz, beats)
            val result = assessUnchanged(observed, observed.copyOf(), hz)
            assertEquals(33, result.deflectionCount)
            assertEquals(16, requireNotNull(result.bpmSummary).adjacentPairs)
            assertEquals(16, requireNotNull(result.bpmSummary).validRrCount)
            assertNull("rejected candidates must not create fictitious RR", result.bpm)
        }
    }

    @Test fun aSparseValidLookingWaveformCannotInventEnoughPlausibleRrPairs() {
        val times = List(10) { it * 2.5 + 1.0 }
        for (hz in listOf(250, 500)) {
            val observed = signal(hz, times.map { Beat(it) })
            val result = assessUnchanged(observed, observed.copyOf(), hz)
            assertEquals(10, result.deflectionCount)
            assertNull(result.bpm)
        }
    }

    @Test fun highMeasuredRateIsNotClampedIntoTheWireAllowedRange() {
        val times = generateSequence(.35) { it + .280 }.takeWhile { it < 24.7 }.toList()
        for (hz in listOf(250, 500)) {
            val observed = signal(hz, times.map { Beat(it) })
            val result = assessUnchanged(observed, observed.copyOf(), hz)
            assertEquals(times.size, result.deflectionCount)
            if (hz == 250) assertEquals(60.0/.280, requireNotNull(result.bpm), .5)
            else assertNull("unsupported >200 bpm native wire result must not be clamped", result.bpm)
        }
    }

    @Test fun periodicImpulsesBroadNoiseAndDenseCadenceCannotBecomeARewardForDroppingPeaks() {
        for (hz in listOf(250, 500)) {
            val ideal = signal(hz, List(25) { Beat(it + .5) })
            val sampledOnlySpikes = DoubleArray(ideal.size) { i -> if (i % hz == hz/2) 3.8 else 0.0 }
            assertNull(EcgPulseEvidence.assess(ideal, hz, measured = sampledOnlySpikes))
            val broadNoise = DoubleArray(ideal.size) { i -> .16*sin(2*PI*i/hz) + .04*sin(2*PI*9.7*i/hz) }
            assertNull(EcgPulseEvidence.assess(broadNoise, hz, measured = broadNoise))
            // Repeated 200ms events cannot be selectively dropped to a plausible 150bpm.
            val rapid = signal(hz, generateSequence(.3) { it + .20 }.takeWhile { it < 24.7 }.map { Beat(it) }.toList())
            val rejected = EcgPulseEvidence.assess(rapid, hz, measured = rapid)
            assertTrue("dense waveform yielded an invented rate", rejected == null || rejected.bpm == null)
        }
    }
}

