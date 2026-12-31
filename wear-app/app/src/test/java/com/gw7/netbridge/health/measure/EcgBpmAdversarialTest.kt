package com.gw7.netbridge.health.measure

import kotlin.math.exp
import org.junit.Assert.*
import org.junit.Test

/** Synthetic, adversarial evidence tests. No patient data or medical classifications. */
class EcgBpmAdversarialTest {
    private fun train(hz: Int, seconds: Int, centersMs: List<Int>, amplitude: (Int) -> Double = { .55 }, width: (Int) -> Double): DoubleArray {
        val result = DoubleArray(hz * seconds)
        for ((index, center) in centersMs.withIndex()) {
            val sigma = width(index)
            for (i in result.indices) {
                val dt = (i.toDouble() / hz - center / 1000.0) / sigma
                if (dt in -5.0..5.0) result[i] += amplitude(index) * exp(-dt * dt)
            }
        }
        return result
    }

    @Test fun repeatedRawRejectedCandidatesCannotTurnHalfTheEventsIntoSixtyBpm() {
        for (hz in listOf(250, 500)) {
            val seconds = if (hz == 250) 25 else 30
            val centers = (250 until seconds * 1000 step 500).toList()
            val filtered = train(hz, seconds, centers) { .022 }
            // Every second deflection has only a single actual raw sample. It can
            // look plausible after filtering but cannot support a measured beat.
            val measured = train(hz, seconds, centers.filterIndexed { i, _ -> i % 2 == 0 }) { .022 }
            centers.filterIndexed { i, _ -> i % 2 != 0 }.forEach { center ->
                measured[center * hz / 1000] = .55
            }
            val result = requireNotNull(EcgPulseEvidence.assess(filtered, hz, measured = measured))
            assertTrue("waveform quality remains independent", result.deflectionCount >= seconds - 1)
            assertNull("do not bridge systematically rejected candidates to infer a half rate at $hz Hz", result.bpm)
        }
    }

    @Test fun broadRejectedCandidatesDoNotDisappearFromBpmAdjacency() {
        for (hz in listOf(250, 500)) {
            val seconds = if (hz == 250) 25 else 30
            val centers = (250 until seconds * 1000 step 500).toList()
            // Alternating narrow actual deflections and broad 174ms excursions.
            // The latter cannot pass the waveform candidate width gate. Existing
            // SQI still accepts the distributed narrow deflections.
            val samples = train(hz, seconds, centers, amplitude = { if (it % 2 == 0) .55 else .33 }) { if (it % 2 == 0) .022 else .105 }
            val result = requireNotNull(EcgPulseEvidence.assess(samples, hz, measured = samples))
            assertTrue(result.deflectionCount >= seconds - 1)
            assertNull("a rejected wide event cannot be bridged at $hz Hz", result.bpm)
        }
    }

    @Test fun competingCadenceShortMinorityOfElapsedTimeCannotSupplyRate() {
        for (hz in listOf(250, 500)) {
            val seconds = if (hz == 250) 25 else 30
            val centers = mutableListOf(400)
            val gaps = intArrayOf(500, 500, 1100)
            var index = 0
            while (centers.last() + gaps[index % gaps.size] < seconds * 1000 - 200) {
                centers.add(centers.last() + gaps[index++ % gaps.size])
            }
            val samples = train(hz, seconds, centers) { .022 }
            val result = requireNotNull(EcgPulseEvidence.assess(samples, hz, measured = samples))
            assertTrue(result.deflectionCount >= 10)
            // 500ms pairs dominate by count but not by elapsed coverage. It is
            // dishonest to discard the longer class and report only 120 BPM.
            assertNull("insufficient retained adjacent-pair time coverage at $hz Hz", result.bpm)
        }
    }
}

