package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.background.StressBaseline.Observation
import org.junit.Assert.*
import org.junit.Test

class StressBaselineTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private fun sample(i: Int, bpm: Double = 70.0, rmssd: Double = 40.0, source: String = "wear"): Observation {
        val start = now - (90 - i) * 120_000L
        return Observation("session-$i", start, start + 30_000L, source, bpm, rmssd)
    }

    @Test fun requiresSevenPriorCompletePairedSessions() {
        val history = (1..6).map { sample(it) }
        val current = sample(10)
        assertEquals(6, StressBaseline.assess(current, history, now).pairs)
        assertNull(StressBaseline.assess(current, history, now).score)
        val enough = StressBaseline.assess(current, history + sample(7), now)
        assertEquals(7, enough.pairs)
        assertEquals(50.0, enough.score!!, 0.0)
        // One observation with a duplicated ID cannot meet the threshold.
        assertNull(StressBaseline.assess(current, history + history.last().copy(startMs = sample(7).startMs,
            endMs = sample(7).endMs), now).score)
    }

    @Test fun equalFeaturesRankAtMidpointInsteadOfExtreme() {
        val assessment = StressBaseline.assess(sample(10), (1..7).map { sample(it) }, now)
        assertEquals(50.0, assessment.score!!, 0.0)
        assertEquals(0.0, assessment.relativeRmssdPercent!!, 0.0)
    }

    @Test fun higherHeartRateAndLowerRmssdRaisesOnlyRelativeEstimate() {
        val history = (1..7).map { sample(it, bpm = 60.0 + it, rmssd = 40.0 + it) }
        assertEquals(100.0, StressBaseline.assess(sample(10, 90.0, 20.0), history, now).score!!, 0.0)
        assertEquals(0.0, StressBaseline.assess(sample(10, 55.0, 65.0), history, now).score!!, 0.0)
        // A conflicting pair ranks in the middle, rather than ignoring one feature.
        assertEquals(50.0, StressBaseline.assess(sample(10, 90.0, 65.0), history, now).score!!, 0.0)
        val notAnExactPercentile = StressBaseline.assess(sample(10, 65.0, 45.0), history, now)
        assertEquals(0.0, notAnExactPercentile.score!! % 5.0, 0.0)
    }

    @Test fun anotherSensorSourceDoesNotCountTowardMinimum() {
        val history = (1..6).map { sample(it) } + sample(7, source = "samsung")
        val assessment = StressBaseline.assess(sample(10), history, now)
        assertEquals(6, assessment.pairs)
        assertNull(assessment.score)
        val unsupported = sample(10, source = "estimated")
        assertEquals(StressBaseline.Assessment(0), StressBaseline.assess(unsupported, history, now))
    }

    @Test fun invalidOrMissingCurrentPairProducesNoScore() {
        val history = (1..7).map { sample(it) }
        val current = sample(10)
        for (invalid in listOf(null, current.copy(source = "manual"), current.copy(id = ""),
            current.copy(bpm = Double.NaN), current.copy(bpm = Double.POSITIVE_INFINITY),
            current.copy(bpm = 29.0), current.copy(bpm = 201.0),
            current.copy(rmssdMs = Double.NaN), current.copy(rmssdMs = Double.POSITIVE_INFINITY),
            current.copy(rmssdMs = 0.0), current.copy(rmssdMs = -1.0), current.copy(rmssdMs = 1701.0),
            current.copy(endMs = current.startMs + 1000L), current.copy(startMs = -1L))) {
            assertEquals(StressBaseline.Assessment(0), StressBaseline.assess(invalid, history, now))
        }
    }

    @Test fun staleFutureCurrentAndOverlapCannotTrainOrScore() {
        val current = sample(10)
        val stale = sample(1).copy(startMs = now - 15 * day, endMs = now - 15 * day + 30_000L)
        val future = sample(1).copy(startMs = now + 10_000L, endMs = now + 40_000L)
        val overlap = sample(1).copy(startMs = current.startMs - 1_000L, endMs = current.endMs)
        val selfPrior = sample(5).copy(id = current.id)
        val malformed = sample(7).copy(bpm = Double.NaN)
        val historical = (1..4).map { sample(it) } + listOf(stale, future, overlap, selfPrior,
            malformed, sample(11)) // later than current, but not wall-clock future
        val assessment = StressBaseline.assess(current, historical, now)
        assertEquals(4, assessment.pairs)
        assertNull(assessment.score)
        assertEquals(StressBaseline.Assessment(0), StressBaseline.assess(future, historical, now))
        assertEquals(StressBaseline.Assessment(0), StressBaseline.assess(stale, historical, now))
    }

    @Test fun sameTimeAndOverlappingHistoryDoNotCountAsIndependentPairs() {
        val history = (1..6).map { sample(it) }
        val last = history.last()
        val duplicateTime = last.copy(id = "different-id")
        val overlapTime = last.copy(id = "overlap", startMs = last.startMs + 500L,
            endMs = last.endMs + 500L)
        assertEquals(6, StressBaseline.assess(sample(10), history + duplicateTime + overlapTime, now).pairs)
        assertEquals(history, StressBaseline.remember(history, duplicateTime, now))
        assertEquals(history, StressBaseline.remember(history, overlapTime, now))
        assertEquals(history, StressBaseline.remember(history, last, now))
    }

    @Test fun lateDeliveryCannotDisplaceRecentPairsOrOtherSensorSources() {
        val h = (1..45).map { sample(it) }
        val s = (1..40).map { sample(it, source = "samsung").copy(id = "samsung-$it") }
        val retained = StressBaseline.retained(h + s, now)
        assertEquals(60, retained.size)
        assertEquals(h.takeLast(30), retained.filter { it.source == "wear" })
        assertEquals(s.takeLast(30), retained.filter { it.source == "samsung" })
        val old = sample(0)
        assertEquals(retained, StressBaseline.remember(retained, old, now))
        assertEquals(30, StressBaseline.assess(sample(70), retained, now).pairs)
        assertTrue(StressBaseline.retained(retained, now + 15 * day).isEmpty())
    }
}
