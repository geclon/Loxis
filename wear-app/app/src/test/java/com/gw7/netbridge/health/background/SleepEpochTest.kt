package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SleepEpochTest {
    private val start = 60_000L
    private fun beat(time: Long, ibi: Int) = SensorSample(HealthTrackers.HEART_BEAT_CONTINUOUS, time,
        listOf(null, null, 1, 1, ibi, 0).map { SensorValue(intValue = it) })
    private fun motion(time: Long, x: Float) = SensorSample(HealthTrackers.ACCELEROMETER_CONTINUOUS, time,
        listOf(x, 0f, 0f).map { SensorValue(floatValue = it) })

    @Test fun captureUsesOccupiedBinsAndKeepsMeasuredBeatEndpoints() {
        val epoch = SleepEpoch(start)
        repeat(675) { bin ->
            val x = if (bin % 2 == 0) 9f else 11f
            for (offset in listOf(1, 21)) epoch.motion(motion(start + bin * 40 + offset, x))
        }
        epoch.beat(beat(start + 900, 810))
        epoch.beat(beat(start + 1700, 800))
        epoch.beat(beat(start + 1700, 300))
        epoch.beat(beat(start + 30_000, 800))
        val record = epoch.record(start)
        assertEquals(675.0, record.values.getValue("accSamples"), 0.0)
        assertEquals(1.00148, record.values.getValue("motionVariance"), 0.00001)
        assertEquals(30_000, record.endMs - record.startMs)
        assertEquals("wear", record.source)
        assertArrayEquals(byteArrayOf(0x84.toByte(), 3, 0x2a, 3, 0xa4.toByte(), 6, 0x20, 3),
            Base64.getDecoder().decode(record.payloadBase64))
        assertEquals(record, HealthWire.decodeRecord(HealthWire.encodeRecord(record)))
    }

    @Test fun onlyPublicValidBeatEventsCountAndThereIsNoBpmFallback() {
        val epoch = SleepEpoch(start)
        val p = beat(start + 1000, 820)
        epoch.beat(p.copy(trackerType = HealthTrackers.HEART_RATE_CONTINUOUS))
        epoch.beat(p.copy(source = SensorSource.SAMSUNG))
        epoch.beat(p.copy(values = p.values.take(3)))
        epoch.beat(p.copy(values = p.values.toMutableList().also { it[5] = SensorValue(intValue = 1) }))
        epoch.beat(beat(start - 5, 810))
        epoch.beat(beat(start + 30, 2001))
        epoch.motion(motion(start, Float.NaN))
        epoch.motion(motion(start, 9f).copy(source = SensorSource.SAMSUNG))
        val record = epoch.record(start)
        assertNull(record.payloadBase64)
        assertEquals("unknown", record.quality)
        assertEquals(setOf("sessionMs", "accSamples"), record.values.keys)
    }

    @Test fun gapsStayOnOriginalGridWithoutInterpolationOrPartialFinalEpoch() {
        val grid = SleepEpochGrid(start)
        grid.add(motion(start, 10f), start)
        grid.add(motion(start + 60_000, 10f), start + 20) // future callback
        assertNull(grid.takeElapsed(start + 29_999))
        val first = grid.takeElapsed(start + 32_000)!!
        assertEquals(1.0, first.values.getValue("accSamples"), 0.0)
        assertFalse(first.values.containsKey("motionVariance"))
        grid.add(beat(start + 1000, 810), start + 50_000) // already delivered
        grid.add(beat(start + 60_800, 800), start + 60_810)
        val missing = grid.takeElapsed(start + 63_000)!!
        assertEquals(0.0, missing.values.getValue("accSamples"), 0.0)
        assertFalse(missing.values.containsKey("motionVariance"))
        assertNull(missing.payloadBase64)
        assertEquals("unknown", missing.quality)
        val last = grid.takeElapsed(start + 90_000)!!
        assertNotNull(last.payloadBase64)
        assertEquals(start + 60_000, last.startMs)
        assertEquals(0.0, last.values.getValue("accSamples"), 0.0)
    }

    @Test fun motionNeeds675OccupiedBinsNotRawEventCountAndZeroVarianceCanBeMeasured() {
        val epoch = SleepEpoch(start)
        repeat(674) { i -> repeat(2) { epoch.motion(motion(start + i * 40 + it * 20, 9.81f)) } }
        assertNull(epoch.record(start).values["motionVariance"])
        epoch.motion(motion(start + 674 * 40, 9.81f))
        assertEquals(0.0, epoch.record(start).values.getValue("motionVariance"), 1e-15)
    }

    private suspend fun simulate(end: SleepV2State, refuseAppend: Boolean = false): Pair<List<HealthRecord>, Int> {
        var time = start
        var active = 0
        val records = mutableListOf<HealthRecord>()
        captureSleepEpochs(SleepEpochGrid(start), { time }, { if (time >= start + 65_000) end else SleepV2State.ACTIVE },
            { tracker -> flow {
                active++
                try {
                    if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS) emit(motion(start + 50, 10f))
                    else emit(beat(start + 800, 800))
                    awaitCancellation()
                } finally { active-- }
            } },
            { record -> if (!refuseAppend) records.add(record) else false },
            { dt -> time += dt; yield() })
        return records to active
    }

    @Test fun naturalEndRetainsOnlyFullEpochsThenSingleMatchingMarker() = runBlocking {
        val (records, listeners) = simulate(SleepV2State.NATURAL_END)
        assertEquals(0, listeners)
        assertEquals(listOf("sleepEpoch", "sleepEpoch", "sleepSession"), records.map { it.kind })
        assertEquals("unknown", records[1].quality)
        assertEquals(2.0, records.last().values.getValue("epochs"), 0.0)
        assertEquals(start, records.last().startMs)
        assertEquals(start + 60_000, records.last().endMs)
    }

    @Test fun revokedConsentOrFailedAppendNeverEmitsCompletionAndReleasesBothStreams() = runBlocking {
        val (rows, listeners) = simulate(SleepV2State.INTERRUPTED)
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.kind == "sleepEpoch" })
        assertEquals(0, listeners)
        val (refused, remaining) = simulate(SleepV2State.NATURAL_END, true)
        assertTrue(refused.isEmpty())
        assertEquals(0, remaining)
    }

    @Test fun averagedHeartRateCapabilityDoesNotEnableV2OrOpenAnyListeners() = runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = org.robolectric.Shadows.shadowOf(app.getSystemService(android.hardware.SensorManager::class.java))
        val client = com.gw7.netbridge.health.ipc.HealthPlatformClient(app)
        fun add(type: Int) = manager.addSensor(org.robolectric.shadows.ShadowSensor.newInstance(type))
        add(android.hardware.Sensor.TYPE_ACCELEROMETER)
        add(android.hardware.Sensor.TYPE_HEART_RATE)
        assertFalse(client.supportsSleepV2())
        add(android.hardware.Sensor.TYPE_HEART_BEAT)
        assertTrue(client.supportsSleepV2())
        assertTrue(manager.listeners.isEmpty())
    }

    @Test fun normalSensorStreamTerminationAbortsPeerAndDoesNotMarkSessionFinished() = runBlocking {
        var registrations = 0
        val both = CompletableDeferred<Unit>()
        val rows = mutableListOf<HealthRecord>()
        try {
            captureSleepEpochs(SleepEpochGrid(start), { start }, { SleepV2State.ACTIVE }, { tracker ->
                flow {
                    if (++registrations == 2) both.complete(Unit)
                    try {
                        both.await()
                        if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS) awaitCancellation()
                    } finally { registrations-- }
                }
            }, { rows.add(it) })
            fail("Unexpected sensor completion must stop capture")
        } catch (e: com.gw7.netbridge.health.ipc.HealthClientException) {
            assertEquals(com.gw7.netbridge.health.ipc.HealthFailure.SENSOR_UNAVAILABLE, e.reason)
        }
        assertEquals(0, registrations)
        assertTrue(rows.isEmpty())
    }

    @Test fun cancellingAnActiveSessionClosesRegistrationsWithoutCompletion() = runBlocking {
        var active = 0
        val both = CompletableDeferred<Unit>()
        val rows = mutableListOf<HealthRecord>()
        val job = launch {
            captureSleepEpochs(SleepEpochGrid(start), { start }, { SleepV2State.ACTIVE }, { flow {
                if (++active == 2) both.complete(Unit)
                try { awaitCancellation() } finally { active-- }
            } }, { rows.add(it) })
        }
        withTimeout(3_000) { both.await() }
        job.cancelAndJoin()
        assertEquals(0, active)
        assertTrue(rows.isEmpty())
    }
}
