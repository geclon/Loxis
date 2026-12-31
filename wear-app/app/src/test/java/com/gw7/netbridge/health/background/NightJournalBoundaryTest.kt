package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

/** Replay the independent C3 findings against immutable and still-open UTC slots. */
class NightJournalBoundaryTest {
    private val start = 1_800_000L
    private fun report(at: Long, count: Int, ibi: Int = 800) = SensorSample(
        HealthTrackers.HEART_RATE_CONTINUOUS, start + at,
        (listOf(70, 0, 1, count) + List(count) { listOf(ibi, 0) }.flatten())
            .map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)
    private fun packed(first: Long, last: Long, ibi: Int = 800) =
        listOf(report(first, 5, ibi), report(last, 0))
    private fun decode(row: HealthRecord): List<Pair<Long, Int>> {
        val bytes = row.payloadBase64?.let { ByteBuffer.wrap(Base64.getDecoder().decode(it)).order(ByteOrder.LITTLE_ENDIAN) }
            ?: return emptyList()
        return List(bytes.remaining()/4) {
            row.startMs - start + (bytes.short.toInt() and 0xffff) to (bytes.short.toInt() and 0xffff)
        }
    }

    private fun ordinary(at: Long, vararg intervals: Int) = SensorSample(
        HealthTrackers.HEART_RATE_CONTINUOUS, start + at,
        (listOf(70, 0, 1, intervals.size) + intervals.flatMap { listOf(it, 0) })
            .map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)

    @Test fun differentOrdinaryAnchorsConflictingAtOneEndpointCannotQualifySixBeats() {
        val a = ordinary(1000, 800)
        val b = ordinary(1800, 900, 800)
        val tail = (1..4).map { ordinary(1800 + it * 800L, 800) }
        for (arrival in listOf(listOf(a,b), listOf(b,a))) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            (arrival + arrival.reversed() + tail).forEach { g.samsung(listOf(it), seq, start+6000) }
            val row = g.takeElapsed(start+30_000)!!
            assertEquals(listOf(1800L,2600L,3400L,4200L,5000L).map { it to 800 }, decode(row))
            assertEquals(5, decode(row).size)
            assertTrue(g.ambiguousIbiBatches > 0)
        }
    }

    @Test fun equalEndpointIntervalsDeduplicateButSameDurationAtDifferentTimesSurvives() {
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        val a = ordinary(1000,800)
        val b = ordinary(1800,800,800)
        listOf(b,a,a,b,ordinary(2600,800)).forEach { g.samsung(listOf(it),seq,start+3000) }
        assertEquals(listOf(1000L,1800L,2600L).map { it to 800 },decode(g.takeElapsed(start+30_000)!!))
    }

    @Test fun conflictingEndpointAtUtcBoundaryNeverChangesCommittedPrefix() {
        for (offset in listOf(29_999L,30_000L)) {
            val a = ordinary(offset,800)
            val b = ordinary(offset+800,900,800)
            for (arrival in listOf(listOf(a,b),listOf(b,a))) {
                val g=SleepEpochGrid(start)
                val seq=SamsungBeatSequencer()
                (arrival+arrival.reversed()).forEach{g.samsung(listOf(it),seq,start+32_000)}
                val sealed=g.takeElapsed(start+30_000)!!
                assertTrue(decode(sealed).isEmpty())
                (arrival+arrival.reversed()).forEach { g.samsung(listOf(it),seq,start+35_000) }
                assertEquals(listOf((offset+800) to 800),decode(g.takeElapsed(start+60_000)!!))
                assertTrue(decode(sealed).isEmpty())
            }
        }
    }

    @Test fun sealedWindowBeforeCrossingPackedWindowConflictsInBothOrders() {
        val a = packed(24_000, 29_000)
        val b = packed(28_000, 33_000)
        for (order in listOf(listOf(a,b), listOf(b,a))) {
            for (expiry in listOf(0L, 1L)) {
                val g = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
                val seq = SamsungBeatSequencer()
                val sealed = g.takeElapsed(start+30_000)!!
                val now = start + 29_000 + 900_000L + expiry
                (order + order.reversed()).forEach { g.samsung(it, seq, now) }
                val open = decode(g.takeElapsed(start+60_000, now)!!)
                val expected = if (expiry == 0L) emptyList() else
                    listOf(30_600L,31_400L,32_200L,33_000L).map { it to 800 }
                assertEquals(expected, open)
                assertTrue(decode(sealed).isEmpty())
            }
        }
    }

    @Test fun packedWindowSealedEarlierRemainsConflictEvidenceForTheNextSlot() {
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        val a = packed(24_000,29_000)
        val b = packed(28_000,33_000)
        g.samsung(a, seq, start + 29_500)
        val sealed = g.takeElapsed(start+30_000)!!
        assertEquals(5, decode(sealed).size)
        g.samsung(b, seq, start+34_000)
        assertTrue(decode(g.takeElapsed(start+60_000)!!).isEmpty())
        assertEquals(5, decode(sealed).size)
    }

    @Test fun repeatedPackedTombstoneCannotDefeatCapacityAccounting() {
        val j = SleepSamsungReportJournal(16)
        val seq = SamsungBeatSequencer()
        fun insert(first:Long,last:Long,ibi:Int) = j.packed(start+first, report(last,5,ibi), seq,
            start, start, start+120_000, start+120_000, start+40_000) { _,_ -> }
        assertFalse(insert(1000,6000,800))
        assertTrue(insert(1000,6000,900))
        val weight = j.weightForTest()
        repeat(2000) {
            assertTrue(insert(1000,6000,if(it % 2 == 0) 800 else 900))
            assertEquals(weight, j.weightForTest())
        }
        assertFalse(insert(7000,12000,800))
        try {
            insert(13000,18000,800)
            fail("Capacity must not be bypassed after conflicting replays")
        } catch (e: HealthClientException) {
            assertEquals(HealthFailure.SENSOR_UNAVAILABLE, e.reason)
        }
        j.seal(start,start+30_000,start+120_000,start+120_000) { _,_ -> }
        j.confirmThrough(start+90_000,seq,start+30_000,start+20_000,start+120_000,start+120_000) { _,_ -> }
        assertEquals(0,j.weightForTest())
        assertFalse(insert(31_000,36_000,800))
        assertTrue(j.weightForTest() in 1..16)
    }

    @Test fun conflictingFrozenOrdinaryAnchorRetractsOnlyTheOpenDependentTail() {
        for (a in listOf(800,900)) {
            val b = if (a == 800) 900 else 800
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            val first = report(30_400,2,a)
            g.samsung(listOf(first), seq, start+31_000)
            val sealed = g.takeElapsed(start+30_000)!!
            assertEquals(listOf((30_400L-a) to a),decode(sealed))
            g.samsung(listOf(first), seq,start+32_000)
            g.samsung(listOf(report(30_400,2,b)),seq,start+32_000)
            g.samsung(listOf(first),seq,start+32_000)
            g.samsung(listOf(report(32_000,1,800)),seq,start+32_500)
            assertEquals(listOf(32_000L to 800),decode(g.takeElapsed(start+60_000)!!))
            assertEquals(listOf((30_400L-a) to a),decode(sealed))
        }
    }

    @Test fun ordinaryDuplicateAtFrozenAnchorPreservesItsOpenMeasuredEndpoint() {
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        val first = report(30_400,2)
        g.samsung(listOf(first),seq,start+31_000)
        val sealed = g.takeElapsed(start+30_000)!!
        g.samsung(listOf(first),seq,start+32_000)
        assertEquals(listOf(30_400L to 800),decode(g.takeElapsed(start+60_000)!!))
        assertEquals(listOf(29_600L to 800),decode(sealed))
    }

    @Test fun postStopFuturePackedNeverDestroysPreStopOrdinaryAnchor() {
        val ordinary = listOf(report(30_400,2))
        val future = packed(29_000,35_600,2000)
        for (beforeStop in listOf(false,true))
            for (order in listOf(listOf(ordinary,future),listOf(future,ordinary))) {
                val g = SleepEpochGrid(start)
                val seq = SamsungBeatSequencer()
                if (!beforeStop) g.stopAt(start+35_000)
                order.forEach { g.samsung(it,seq,start + if(beforeStop) 34_900 else 36_000) }
                if(beforeStop) g.stopAt(start+35_000)
                assertEquals(listOf(29_600L to 800), decode(g.takeElapsed(start+35_000,start+36_000)!!))
                assertNull(g.takeElapsed(start+60_000))
            }
    }

    @Test fun confirmedFuturePackedDoesReplaceOnlyStillOpenOrdinaryEvidence() {
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        g.samsung(listOf(report(30_400,2)),seq,start+34_900)
        g.samsung(packed(29_000,35_600,800),seq,start+34_900)
        val sealed = g.takeElapsed(start+30_000,start+35_000)!!
        assertEquals(listOf(29_600L to 800),decode(sealed))
        // The actual anchor is confirmed by elapsed time, not by a later callback.
        val open = g.takeElapsed(start+60_000,start+60_000)!!
        assertEquals(listOf(32_400L,33_200L,34_000L,34_800L,35_600L).map { it to 800 },decode(open))
        assertEquals(listOf(29_600L to 800),decode(sealed))
    }

    @Test fun delayedManualWakeProcessingUsesCommandCutoffNotDrainStart() = runBlocking {
        val grid = SleepEpochGrid(start)
        var now = start
        val wake = start + 60*30_000L + 29_800L
        val execution = wake + 700L // crosses another 30 s edge while SQL is delayed
        val beat = PublicBeatControl()
        val batches = mutableListOf<List<HealthRecord>>()
        var cutoff:Long? = null
        captureSleepEpochs(grid,{ now },{
            if(now>=execution) SleepV2State.GRACEFUL_END else SleepV2State.ACTIVE
        },{ tracker -> flow {
            if (tracker == HealthTrackers.HEART_BEAT_CONTINUOUS) {
                beat.request.await(); beat.flushed.complete(true)
            } else awaitCancellation()
        }},{ error("expected atomic write") },waitMs={
            now = execution; yield()
        },publicBeat=beat,emitHrWindow=false,
            manualStopAt={ wake.takeIf { now >= execution } },
            onStopping={ cutoff = it },
            appendBatch={ rows,_ -> batches.add(rows);true },
            appendTerminal={ rows,_,gate -> if(gate()) {batches.add(rows);true} else false })
        val rows=batches.flatten()
        assertEquals(wake, cutoff)
        assertEquals(60,rows.count{it.kind=="sleepEpoch"})
        assertEquals("sleepSession",rows.last().kind)
        assertEquals(start+60*30_000L, rows.last().endMs)
    }
}
