package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import org.junit.Assert.*
import org.junit.Test

class MotionHistoryOrderTest {
    private val start = 12_000_000L
    private fun point(time: Long, moving: Boolean = false) = SensorSample(
        HealthTrackers.ACCELEROMETER_CONTINUOUS, time,
        listOf(if (moving && (time / 40) % 2L == 0L) 15f else 9f, 0f, 0f)
            .map { SensorValue(floatValue = it) }, SensorSource.WEAR)

    @Test fun reversedCallbacksWithDuplicatesRecoverOnlyTheMeasuredEpochs() {
        val inOrder = MotionHistory()
        val late = MotionHistory()
        // A true empty third slot and an independent partial fourth slot.
        val samples = (0..3).filter { it != 2 }.flatMap { e ->
            List(if (e == 3) 200 else 750) { point(start + e * EPOCH_MS + it * 40L, true) }
        }
        samples.forEach { inOrder.add(it) }
        samples.chunked(125).asReversed().forEach { batch ->
            batch.forEach { late.add(it) }
            batch.forEach { late.add(it) }
        }
        val at = start + 3 * EPOCH_MS
        val want = inOrder.takeForCapture(at)
        val got = late.takeForCapture(at)
        assertEquals(want.prefix, got.prefix)
        assertEquals(listOf(750.0, 750.0, 0.0), got.prefix.map { it.values["accSamples"] })
        assertNull(got.prefix.last().values["motionVariance"])
        assertEquals(want.active!!.record(start), got.active!!.record(start))
        assertNull(late.takeForCapture(at).active)
    }

    @Test fun tooLateOrWrongSourceAndMalformedFuturePointsCannotReplaceAnEpoch() {
        val h = MotionHistory()
        repeat(750) { h.add(point(start + it * 40L)) }
        val now = start + 8 * EPOCH_MS
        h.add(point(now))
        // The second slot is beyond the six-epoch reorder budget.
        repeat(750) { h.add(point(start + EPOCH_MS + it * 40L)) }
        h.add(point(now + 20 * EPOCH_MS).copy(values = emptyList()))
        h.add(point(now + 20 * EPOCH_MS).copy(source = SensorSource.SAMSUNG))
        repeat(750) { h.add(point(now + it * 40L)) }
        val got = h.takeForCapture(now + EPOCH_MS)
        assertEquals(9, got.prefix.size)
        assertEquals(750.0, got.prefix.first().values["accSamples"])
        assertEquals(750.0, got.prefix.last().values["accSamples"])
        assertTrue(got.prefix.subList(1, 8).all { it.values["motionVariance"] == null })
    }

    @Test fun lateHighVarianceEvidenceCannotTriggerAnotherQuietAdmissionWhileInPreparation() {
        val h = MotionHistory()
        // 23 full quiet epochs plus an initially adequate but quiet subset of epoch 24.
        repeat(23 * 750 + 675) { h.add(point(start + it * 40L)) }
        val edge = start + 24 * EPOCH_MS
        assertTrue(h.add(point(edge)))
        for (i in 675 until 750)
            assertFalse(h.add(point(edge - EPOCH_MS + i * 40L, moving = true)))
        for (i in 1 until 750) assertFalse(h.add(point(edge + i * 40L)))
        assertFalse(h.add(point(edge + EPOCH_MS)))
    }

    @Test fun activeWriterDoesNotSealAnIncompleteEpochBecauseALaterBatchArrived() {
        val g = SleepEpochGrid(start)
        val at = start + 105_000L
        repeat(600) { g.add(point(start + it * 40L), at) }
        g.add(point(start + 70_000L), at)
        val grace = NightHrProfile.A0.graceMs
        assertNull(g.takeElapsed(g.readyThrough(at, grace, false, grace)))
        assertEquals(30_000L, g.waitForEpoch(at, grace, false, 30_000L, grace))
        for (i in 600 until 750) g.add(point(start + i * 40L), at + 1000)
        val row = g.takeElapsed(g.readyThrough(at + 1000, grace, false, grace))!!
        assertEquals(750.0, row.values["accSamples"])
        assertNotNull(row.values["motionVariance"])
    }

    @Test fun activeWriterStillClosesTrueSparseEpochAtBoundedDeadline() {
        val g = SleepEpochGrid(start)
        val at = start + 105_000L
        repeat(600) { g.add(point(start + it * 40L), at) }
        g.add(point(start + 70_000L), at)
        val grace = NightHrProfile.A0.graceMs
        val expires = start + EPOCH_MS + grace + 60_000L
        assertNull(g.takeElapsed(g.readyThrough(expires - 1, grace, false, grace)))
        assertEquals(1L, g.waitForEpoch(expires - 1, grace, false, 30_000L, grace))
        val row = g.takeElapsed(g.readyThrough(expires, grace, false, grace))!!
        assertEquals(600.0, row.values["accSamples"])
        assertNull(row.values["motionVariance"])
    }
}
