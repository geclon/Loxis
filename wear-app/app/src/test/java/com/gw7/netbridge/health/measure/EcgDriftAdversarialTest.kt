package com.gw7.netbridge.health.measure

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import org.junit.Assert.*
import org.junit.Test

/** Deliberately non-physiological synthetic disturbances; no patient data. */
class EcgDriftAdversarialTest {
    private val hz = 500
    private fun trace(change: (Int, Double, Double) -> Double): List<EcgTrace.Point> =
        List(28 * hz) { i ->
            val t = i.toDouble() / hz
            val x = (t % 1.0 - .45) / .024
            val pulse = .85 * exp(-x * x)
            EcgTrace.Point(1000L + i * 2L, 146.0 + change(i, t, pulse), true)
        }

    private fun reject(points: List<EcgTrace.Point>) {
        // The full-rate qualified fallback is the ONLY path allowed to excuse
        // a false global-median clipping threshold. It must not rescue these.
        assertNull(EcgTrace.processQualifiedFallback(points, hz))
    }

    @Test fun sustainedClippedPlateauWithoutMeasuredPulsatilityNeverBecomesDrift() {
        reject(trace { _, t, pulse ->
            when {
                t >= 7.0 && t < 8.0 -> pulse + 4.0 * (1.0 - cos(PI * (t - 7.0)))
                t >= 8.0 && t < 14.0 -> 8.0 // flat rail-like interval, no real pulse
                t >= 14.0 && t < 15.0 -> pulse + 4.0 * (1.0 + cos(PI * (t - 14.0)))
                else -> pulse
            }
        })
    }

    @Test fun aBriefOverRangeImpulseCannotBeExcusedAsBaselineWander() {
        reject(trace { i, _, pulse -> pulse + if (i == 6_123) 7.0 else 0.0 })
        // Also exercise a true local excursion that evades the old 5mV
        // adjacent-jump check and the new 4mV raw-jump exception guard.
        // Its 7.4mV peak has no supporting slow local median.
        reject(trace { i, _, pulse ->
            pulse + when (i) {
                6_122, 6_124 -> 3.7
                6_123 -> 7.4
                else -> 0.0
            }
        })
    }

    @Test fun anAbruptEightMillivoltStepInTwoSubFiveMillivoltJumpsIsNotDrift() {
        val first = 5_000
        val end = 7_500
        // Each individual step is only 4mV. The old 5mV adjacent-jump
        // check alone is not evidence of a gradual baseline.
        reject(trace { i, _, pulse ->
            pulse + when (i) {
                first, end -> 4.0
                in (first + 1) until end -> 8.0
                else -> 0.0
            }
        })
    }

    @Test fun oppositeSignLocalArtifactOnAnElevatedBaselineCannotCancelItsWayPastTheGuard() {
        // The clean linear drift is a valid input. At 26s the legacy
        // global-centered baseline exceeds +5mV, so a true opposite local
        // excursion can land inside global ±5mV despite exceeding local ±5mV.
        fun offset(t: Double) = -8.0 + 16.0 * t / 28.0
        val clean = trace { _, t, pulse -> pulse + offset(t) }
        assertNotNull(EcgTrace.processQualifiedFallback(clean, hz))
        val corrupted = trace { i, t, pulse ->
            pulse + offset(t) - when (i) {
                12_999, 13_001 -> 3.7
                13_000 -> 7.4
                else -> 0.0
            }
        }
        val gates = mutableListOf<String>()
        assertNull(EcgTrace.processQualifiedFallback(corrupted, hz) { gate, _, _ -> gates.add(gate) })
        assertTrue("reject the local excursion, not only the global amplitude: $gates",
            gates.contains("legacy250.clippingLocalAbsMv"))

        // Test44 may retain a genuine prefix that excludes this *trailing*
        // soft/local-only artifact. It still must not save the corrupted
        // sample. The legacy full-buffer qualification above remains strict.
        assertNotNull(EcgTrace.processNative25(clean, hz))
        val native = requireNotNull(EcgTrace.processNative25(corrupted, hz))
        val start = ((native.startMs - corrupted.first().timeMs) / 2L).toInt()
        assertTrue("window must exclude actual corrupted indices", start + 12_500 <= 12_999 || start > 13_001)
        val exact = requireNotNull(EcgTrace.processNative25(corrupted.subList(start, start+12_500),hz))
        assertArrayEquals(exact.littleEndianMicrovolts,native.littleEndianMicrovolts)
    }
    @Test fun aBroadSmoothLocalArtifactCannotBorrowTheSlowBaselineException() {
        for (height in listOf(6.0, 9.0, 10.0)) {
            reject(trace { _, t, pulse ->
                val x = (t - 12.15) / .18
                pulse + height * exp(-x * x)
            })
        }
    }
}



