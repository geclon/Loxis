package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class NightCardiacCoverageTest {
    private val start = 30_000L
    private fun point(offset: Long, ibi: Int? = 1000, bpm: Int = 60, ibiStatus: Int = 0) =
        SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, start + offset,
            (listOf(bpm, 0, 1, if (ibi != null) 1 else 0) +
                (if (ibi != null) listOf(ibi, ibiStatus) else emptyList()))
                .map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)

    @Test fun onlySustainedFreshRealHeartAndIbiCallbacksMaySkipPeriodicFlush() {
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        val tick = start + 60_000
        assertTrue(g.needsPeriodicHrFlush(tick, 60_000))
        for (s in 1..60) {
            val p = point(s * 1000L, if (s % 2 == 0) 1000 else null)
            g.samsung(listOf(p), seq, p.timestampMs)
        }
        assertFalse(g.needsPeriodicHrFlush(tick, 60_000))
        assertTrue(g.needsPeriodicHrFlush(tick + 2_001, 60_000))
        // Even a fresh subsequent callback doesn't cover the missed interval.
        g.samsung(listOf(point(75_000)), seq, start + 75_000)
        assertTrue(g.needsPeriodicHrFlush(start + 75_000, 60_000))
        for (s in 76..140) {
            val p = point(s * 1000L, ibiStatus = -1)
            g.samsung(listOf(p), seq, p.timestampMs)
        }
        assertTrue(g.needsPeriodicHrFlush(start + 140_000, 60_000))
    }

    @Test fun localizedOrdinaryConflictCannotEraseOtherRealHeartbeatsOrReappearOnReplay() {
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        val a = point(1000); val b = point(2000); val c = point(3000)
        val conflicting = b.copy(values = point(2000, 900).values)
        g.samsung(listOf(a, b, conflicting, c), seq, start + 3500)
        g.samsung(listOf(b), seq, start + 3600)
        val row = g.takeElapsed(start + EPOCH_MS)!!
        val payload = ByteBuffer.wrap(Base64.getDecoder().decode(row.payloadBase64)).order(ByteOrder.LITTLE_ENDIAN)
        val endpoints = List(payload.remaining()/4) { payload.short.toInt() to payload.short.toInt() }
        assertEquals(listOf(1000 to 1000, 3000 to 1000), endpoints)
        assertEquals(1, g.ambiguousIbiBatches)
    }

    @Test fun publicLateReportsSurviveShortSuspendWithoutFillingAbsentEpochs() {
        val g = SleepEpochGrid(start)
        val arrival = start + 75_000
        val grace = PUBLIC_NIGHT_CARDIAC_GRACE_MS
        assertNull(g.takeElapsed(g.readyThrough(arrival, grace, false)))
        val beat = SensorSample(HealthTrackers.HEART_BEAT_CONTINUOUS, start + 22_000,
            listOf(null, null, 1, 1, 800, 0).map { SensorValue(intValue = it) }, SensorSource.WEAR)
        g.add(beat, arrival)
        g.add(point(21_000, null, 73).copy(source = SensorSource.WEAR), arrival)
        val ready = g.readyThrough(start + 130_000, grace, false)
        val first = g.takeElapsed(ready)!!
        assertEquals(73.0, first.values.getValue("hrMedianBpm"), 0.0)
        assertEquals(4, Base64.getDecoder().decode(first.payloadBase64).size)
        val gap = g.takeElapsed(ready)!!
        assertEquals("unknown", gap.quality)
        assertNull(gap.payloadBase64)
    }
}
