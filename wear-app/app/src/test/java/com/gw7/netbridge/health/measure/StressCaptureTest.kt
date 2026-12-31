package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import org.junit.Assert.*
import org.junit.Test

/** In the manual stress estimate, mean rate must describe the SAME accepted IBI
 * window as RMSSD and SDNN. These are synthetic interval sequences only. */
class StressCaptureTest {
    @Test fun meanRateUsesAcceptedWindowNotWholeCaptureDiagnostics() {
        val cleanWindow = List(30) { if (it % 2 == 0) 790 else 810 }
        // A separate short cluster of plausible intervals is too far from the
        // clean window and too brief to qualify on its own. Global diagnostics
        // nevertheless keep some of those intervals after median filtering.
        val mixed = cleanWindow + List<Int?>(50) { null } + List(12) { if (it % 2 == 0) 1_000 else 1_020 }
        val global = Intervals.diagnose(mixed)
        assertTrue(global.kept > cleanWindow.size)
        val globalBpm = 60_000.0 * global.kept / global.goodSumMs
        val chosen = requireNotNull(Intervals.analyze(mixed))
        val reference = requireNotNull(Intervals.analyze(cleanWindow))
        assertEquals(reference.sdnnMs, chosen.sdnnMs, 1e-9)
        assertEquals(reference.rmssdMs, chosen.rmssdMs, 1e-9)
        assertEquals(75.0, requireNotNull(chosen.meanBpm), 1e-9)
        assertTrue(kotlin.math.abs(globalBpm - requireNotNull(chosen.meanBpm)) > 1.0)
    }

    @Test fun noValidIntervalsNoMeanAndOutliersCannotAlterMeasuredMean() {
        assertNull(Intervals.analyze(List<Int?>(60) { null }))
        assertNull(Intervals.analyze(List(23) { 800 }))
        val values = List<Int?>(40) { if (it % 10 == 0) 1_800 else if (it % 2 == 0) 795 else 805 }
        val kept = values.filterNotNull().filter { it < 1000 }
        val result = requireNotNull(Intervals.analyze(values))
        // This is the inverse mean interval, NOT the mean of instantaneous rates.
        assertEquals(60_000.0 / kept.average(), requireNotNull(result.meanBpm), 1e-9)
        val steady = requireNotNull(Intervals.analyze(List(40) { 900 }))
        assertEquals(0.0, steady.rmssdMs, 0.0) // valid raw HRV; no fabricated nonzero value
        assertEquals(60_000.0 / 900.0, requireNotNull(steady.meanBpm), 1e-9)
    }

    @Test fun genuineFractionalPublicPeakTimestampsDoNotFailFromIntegerRounding() {
        val start = 10_000L
        val collector = SpotCollector(Measure.STRESS, start)
        // Public decoder floors the timestamp to ms but rounds each measured
        // interval to nearest ms. Across 40 real beats these can differ by >10ms.
        for (i in 1..40) {
            val actualElapsed = (i * 800.51).toLong()
            collector.add(SensorSample(HealthTrackers.HEART_BEAT_CONTINUOUS, start + actualElapsed,
                listOf(SensorValue(), SensorValue(), SensorValue(intValue = 1), SensorValue(intValue = 1),
                    SensorValue(intValue = 801), SensorValue(intValue = 0)), SensorSource.WEAR), actualElapsed)
        }
        val (recordStart, values) = collector.finish(start + 40 * 801L)
        assertEquals(start, recordStart)
        assertEquals(40, collector.beatCount)
        assertEquals(60_000.0 / 801.0, values.getValue("stressIbiMeanBpm"), 1e-9)
        assertEquals(0.0, values.getValue("rmssdMs"), 0.0)
    }
}
