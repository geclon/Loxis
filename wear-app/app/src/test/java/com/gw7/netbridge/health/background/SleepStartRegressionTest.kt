package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** Regression fixtures from the independent Test34/35 audit. All values and times are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SleepStartRegressionTest {
    private val start = 12_000_000L
    private fun hr(time: Long, count: Int, interval: Int = 1000) =
        SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, time,
            (listOf(60, 0, 1, count) + List(count) { listOf(interval, 0) }.flatten())
                .map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)

    private fun packedMinute(base: Long, count: Int, interval: Int) =
        List(60) { i -> hr(base + 500L + 1000L*i, if (i == 0) count else 0, interval) }

    // The wire payload contains explicitly measured interval lengths and their local end offsets.
    // Decode independently of the production receiver.
    private fun beats(row: HealthRecord): List<Pair<Long, Int>> {
        val payload = row.payloadBase64 ?: return emptyList()
        val bytes = ByteBuffer.wrap(Base64.getDecoder().decode(payload)).order(ByteOrder.LITTLE_ENDIAN)
        return List(bytes.remaining()/4) { row.startMs + (bytes.short.toInt() and 0xffff) to
            (bytes.short.toInt() and 0xffff) }
    }

    private fun rows(grid: SleepEpochGrid, end: Long): List<HealthRecord> =
        generateSequence { grid.takeElapsed(end) }.toList().also { list ->
            list.forEach { assertEquals(it, HealthWire.decodeRecord(HealthWire.encodeRecord(it))) }
        }

    @Test fun partialMinuteOf55BeatsDoesNotLeakIntoPreviousMinute() {
        val grid = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        grid.samsung(packedMinute(start, 60, 1000), seq, start + 60_000L)
        grid.samsung(packedMinute(start + 60_000L, 55, 990), seq, start + 120_000L)
        val records = rows(grid, start + 120_000L)
        assertEquals(4, records.size)
        val older = records.take(2).flatMap(::beats)
        val current = records.drop(2).flatMap(::beats)
        assertEquals("older minute lost or contaminated", 60, older.size)
        assertTrue(older.all { (_, length) -> length == 1000 })
        assertEquals("partial batch lost", 55, current.size)
        assertTrue(current.all { (_, length) -> length == 990 })
        assertTrue(current.all { (t, _) -> t in start + 60_000L until start + 120_000L })
        assertEquals(current.size, current.map { it.first }.distinct().size)
        assertEquals(0, grid.lateIbi)
    }

    @Test fun aFirstPartialMinuteRetainsThe55MeasuredIntervals() {
        val grid = SleepEpochGrid(start)
        grid.samsung(packedMinute(start, 55, 1000), SamsungBeatSequencer(), start + 60_000L)
        val retained = rows(grid, start + 60_000L).flatMap(::beats)
        assertEquals(55, retained.size)
        assertTrue(retained.all { (t, interval) -> t in start until start + 60_000L && interval == 1000 })
        assertEquals(retained.size, retained.map { it.first }.distinct().size)
        assertEquals(0, grid.lateIbi)
    }

    private fun motion(time: Long, i: Int) =
        SensorSample(HealthTrackers.ACCELEROMETER_CONTINUOUS, time,
            listOf(SensorValue(floatValue = if (i % 2 == 0) 9f else 11f),
                SensorValue(floatValue = 0f), SensorValue(floatValue = 0f)), SensorSource.WEAR)

    @Test fun coldDaytimeStartRoundsUpAndDelayedProvidersMoveOnlyUnpublishedGrid() {
        val floor = 1_800_000_000_000L
        assertEquals(floor + 30_000L, firstDaytimeSleepSlot(floor + 24_000L, floor))
        assertEquals(floor + 90_000L, firstDaytimeSleepSlot(floor + 24_000L, floor + 90_000L))
        val grid = SleepEpochGrid(floor + 30_000L)
        grid.add(motion(floor + 30_000L, 0), floor + 31_000L)
        grid.beginColdCapture(floor + 31_000L)
        val row = requireNotNull(grid.takeElapsed(floor + 90_000L))
        assertEquals(floor + 60_000L, row.startMs)
        assertEquals(0.0, row.values["accSamples"])
        assertEquals("unknown", row.quality)
    }

    @Test fun lateSameSourcePreSlotIsSkippedWhileCompletedHistoryIsPreserved() {
        val start = 60_000L
        val active = start + EPOCH_MS
        val handoff = MotionHistory().apply {
            repeat(750) { add(motion(start + it * 40L, it)) }
            repeat(50) { add(motion(active + 20_000L + it * 40L, it)) }
        }.takeForCapture(active)
        val partial = handoff.active!!
        assertEquals(SensorSource.WEAR, partial.motionSource)
        val readyAt = active + 22_000L
        assertNull(handoff.daytimeActive(SensorSource.WEAR, readyAt))
        val grid = SleepEpochGrid(start, preCount = handoff.prefix.size)
        grid.beginColdCapture(readyAt)
        assertEquals(active + EPOCH_MS, grid.next)
        val prefix = handoff.prefixThrough(grid.session, grid.next)
        assertEquals(2, grid.preCount)
        assertEquals(handoff.prefix.single(), prefix.first())
        assertEquals("unknown", prefix.last().quality)
        assertEquals(grid.next, prefix.last().endMs)
    }

    @Test fun startupHandoffPreservesThePartialFifteenSecondsWithoutDuplicateSamples() = verifyHandoff(replayed = false)

    @Test fun replayedTailFromReregisteredListenerDoesNotDoubleCountOrChangeMotion() = verifyHandoff(replayed = true)

    private fun verifyHandoff(replayed: Boolean) {
        val history = MotionHistory()
        repeat(750) { i -> history.add(motion(start + 40L*i, i)) }
        val slot = start + 30_000L
        repeat(375) { i -> history.add(motion(slot + 40L*i, i)) }

        val handoff = history.takeForCapture(slot, earliest = start)
        val prefix = handoff.prefix
        val grid = SleepEpochGrid(prefix.first().startMs, preCount = prefix.size)
        grid.seedActive(slot, handoff.active)

        // A restarted stream may replay a tail already observed in history. Exact
        // timestamps are duplicated, not new measurements, so the same oracle applies.
        for (i in (if (replayed) 365 else 375) until 750) {
            val sample = motion(slot + 40L*i, i)
            grid.add(sample, slot + 30_000L)
        }

        assertEquals(1, prefix.size)
        assertEquals(start, prefix.single().startMs)
        assertEquals(slot, grid.next)
        val actual = grid.takeElapsed(slot + 30_000L)!!
        val expected = SleepEpoch(slot).also { epoch ->
            repeat(750) { i -> epoch.motion(motion(slot + 40L*i, i)) }
        }.record(start)
        assertEquals(750.0, actual.values["accSamples"])
        assertNotNull(actual.values["motionVariance"])
        assertEquals(expected, actual)
        HealthWire.validate(actual)
    }

    @Test fun partialHistoryDoesNotBecomePrematurePrefixAndIsConsumedOnlyOnce() {
        val history = MotionHistory()
        repeat(375) { i -> history.add(motion(start + 40L*i, i)) }
        val transferred = history.takeForCapture(start, earliest = start)
        assertTrue(transferred.prefix.isEmpty())
        assertNotNull(transferred.active)
        val consumed = history.takeForCapture(start, earliest = start)
        assertTrue(consumed.prefix.isEmpty())
        assertNull(consumed.active)
        val grid = SleepEpochGrid(start)
        grid.seedActive(start, transferred.active)
        for (i in 375 until 750) grid.add(motion(start + 40L*i, i), start + 30_000L)
        val row = grid.takeElapsed(start + 30_000L)!!
        assertEquals(750.0, row.values["accSamples"])
        assertNotNull(row.values["motionVariance"])
        HealthWire.validate(row)
    }

    @Test fun revocationRevisionAndWallClockChangeCannotResurrectRetainedMotion() {
        fun history(origin: Long?, revision: Long?): MotionHistory = MotionHistory().also { h ->
            repeat(750) { i -> h.add(motion(start + 40L*i, i), originMs = origin, revision = revision) }
            repeat(375) { i -> h.add(motion(start + 30_000L + 40L*i, i), originMs = origin, revision = revision) }
        }
        val active = start + 30_000L
        val origin = 1000L
        val revision = 2L
        for (shift in listOf(-5L, 0L, 5L)) {
            val transfer = history(origin, revision).takeForCapture(active, start,
                originMs = origin + shift, revision = revision)
            assertEquals(1, transfer.prefix.size)
            assertNotNull(transfer.active)
        }
        for ((savedOrigin, savedRevision, requestedOrigin, requestedRevision) in listOf(
            listOf(origin, revision, origin + 6, revision),
            listOf(origin, revision, origin - 6, revision),
            listOf(origin, revision, origin, revision + 1),
            listOf(null, revision, origin, revision),
            listOf(origin, null, origin, revision)
        )) {
            val h = history(savedOrigin, savedRevision)
            val transfer = h.takeForCapture(active, start, originMs = requestedOrigin, revision = requestedRevision)
            assertTrue("stale prefix $savedOrigin/$savedRevision", transfer.prefix.isEmpty())
            assertNull(transfer.active)
            val retry = h.takeForCapture(active, start, originMs = savedOrigin, revision = savedRevision)
            assertTrue(retry.prefix.isEmpty())
            assertNull(retry.active)
        }
        // History cannot be re-keyed before the store's earliest writable slot.
        val excluded = history(origin, revision).takeForCapture(active, active + 30_000L,
            originMs = origin, revision = revision)
        assertTrue(excluded.prefix.isEmpty())
        assertNull(excluded.active)
    }

    @Test fun fullRateAlternatingOneMillisecondJitterDoesNotTurnMeasuredMotionUnknown() {
        val epoch = SleepEpoch(start)
        repeat(750) { i ->
            epoch.motion(motion(start + 40L*i + if (i % 2 == 0) 1L else -1L, i))
        }
        val record = epoch.record(start)
        assertEquals(750.0, record.values["accSamples"])
        assertNotNull(record.values["motionVariance"])
        assertTrue(record.values.getValue("motionVariance") > 0)
        assertEquals(record, HealthWire.decodeRecord(HealthWire.encodeRecord(record)))
    }

    @Test fun repeatedTimesAndGenuineMotionGapsNeverManufactureCompleteCoverage() {
        val repeated = SleepEpoch(start)
        repeat(375) { i -> repeat(2) {
            repeated.motion(motion(start + 40L*i, i))
        } }
        val duplicateRow = repeated.record(start)
        assertTrue(duplicateRow.values.getValue("accSamples") <= 375)
        assertNull(duplicateRow.values["motionVariance"])
        HealthWire.validate(duplicateRow)

        val missing = SleepEpoch(start)
        repeat(750) { i -> if (i !in 250 until 350) {
            missing.motion(motion(start + 40L*i, i))
        } }
        val gapRow = missing.record(start)
        assertTrue(gapRow.values.getValue("accSamples") <= 650)
        assertNull(gapRow.values["motionVariance"])
        HealthWire.validate(gapRow)
    }

    @Test fun shortStopAt2223AllowsQuietOnset() = kotlinx.coroutines.runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val zone = java.time.ZoneId.of("Europe/Kyiv")
        val wake = java.time.ZonedDateTime.of(2026, 12, 29, 22, 23, 0, 0, zone).toInstant().toEpochMilli()
        val config = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        val store = HealthRecordStore(app)
        store.configure(config, wake - 60_000L)
        val asleep = wake - 12_000L
        assertTrue(store.applyActivityState(asleep, true, asleep))
        val fence = PendingPreWake.armProvisional(app, wake, java.util.UUID.randomUUID().toString(), asleep)
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(config, wake, zone))
        store.releaseProvisionalWake(fence)
        val next = wake + 30_000L
        assertEquals(PreEligibility.READY, store.preEligibility(config, next, zone))
        assertNull(store.asleepSince())
        val history = MotionHistory()
        repeat(24 * 750) { i ->
            assertFalse(history.add(motion(next + i * 40L, 0)))
        }
        assertTrue(history.add(motion(next + 24 * 30_000L, 0)))
    }

}

