package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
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

    @Test fun ordinaryEndpointConflictCannotCrossWireAsFirstArrivedBeat() {
        fun ordinary(at:Long, vararg ibi:Int) = SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS,start+at,
            (listOf(70,0,1,ibi.size) + ibi.flatMap{listOf(it,0)}).map{SensorValue(intValue=it)},SensorSource.SAMSUNG)
        val a=ordinary(1000,800); val b=ordinary(1800,900,800)
        for(order in listOf(listOf(a,b),listOf(b,a))) {
            val grid=SleepEpochGrid(start);val seq=SamsungBeatSequencer()
            (order+order.reversed()+(1..4).map{ordinary(1800+it*800L,800)}).forEach {
                grid.samsung(listOf(it),seq,start+6000)
            }
            val row=grid.takeElapsed(start+30_000)!!
            val received=HealthWire.decodeRecord(HealthWire.encodeRecord(row))
            assertEquals(row,received)
            assertEquals(20,Base64.getDecoder().decode(received.payloadBase64).size)
        }
    }

    @Test fun automaticDaytimeRoleHonorsAllActiveEpochThresholds() {
        for ((epochs, role) in listOf(39 to 0, 40 to 2, 59 to 2, 60 to 2, 179 to 2, 180 to 1)) {
            assertEquals(role, sleepCaptureContext(epochs, false, 2, true, "UTC", autoNap = true).role)
            assertEquals(0, sleepCaptureContext(epochs, false, 2, false, "UTC", autoNap = true).role)
        }
    }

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
        // Small forward clock skew (<= 2 s) is accepted for Samsung beats; > 2 s rejected.
        val skewGrid = SleepEpochGrid(start)
        skewGrid.addBeat(start + 1_500L, 800, start)
        skewGrid.addBeat(start + 3_500L, 800, start)
        val skewEpoch = skewGrid.takeElapsed(start + 30_000L)!!
        assertEquals(4, Base64.getDecoder().decode(skewEpoch.payloadBase64).size)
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

    @Test fun daytimeCutoffExcludesWakeTailAndMissingMotionWithholdsCompletion() = runBlocking {
        var now = start
        val wake = start + 40 * 30_000L + 10_000
        val receipt = wake + 20_000
        val rows = mutableListOf<HealthRecord>()
        captureSleepEpochs(
            grid = SleepEpochGrid(start),
            now = { now },
            state = { if (now >= receipt) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
            daytimeStopAt = { wake.takeIf { now >= receipt } },
            requireMeasuredMotion = true,
            captureContext = { epochs, _ -> sleepCaptureContext(epochs, false, 2, true, "UTC", autoNap = true) },
            samples = { flow { awaitCancellation() } },
            append = { rows.add(it) },
            waitMs = { now += it; yield() },
            emitHrWindow = false,
        )
        assertEquals(40, rows.size)
        assertEquals(start + 40 * 30_000L, rows.last().endMs)
        assertTrue(rows.all { it.kind == "sleepEpoch" && it.quality == "unknown" })
    }

    @Test fun backdatedDaytimeWakeTrimsStagedMotionAndHeartRateButRejectsDurableConflict() = runBlocking {
        suspend fun capture(keep: Int): List<HealthRecord> {
            val grid = SleepEpochGrid(start)
            var now = start
            var fed = 0
            val receipt = start + 44 * EPOCH_MS
            val wake = start + keep * EPOCH_MS + 1_000
            val rows = mutableListOf<HealthRecord>()
            captureSleepEpochs(grid, { now },
                { if (now >= receipt) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
                { flow { awaitCancellation() } }, { error("Expected a batch") },
                waitMs = { dt ->
                    now += dt
                    while (start + (fed + 1) * EPOCH_MS <= now && fed < 43) {
                        val slot = start + fed * EPOCH_MS
                        if (fed < 41) repeat(750) { grid.add(motion(slot + it * 40L, 10f), now) }
                        if (fed >= 40) grid.add(SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, slot + 500,
                            listOf(SensorValue(intValue = if (fed == 40) 65 else 150),
                                SensorValue(intValue = 0), SensorValue(intValue = 1)), SensorSource.WEAR), now)
                        fed++
                    }
                    yield()
                },
                appendBatch = { batch, _ -> rows.addAll(batch) },
                daytimeStopAt = { wake.takeIf { now >= receipt } },
                captureContext = { count, _ -> sleepCaptureContext(count, false, 2, true, "UTC", autoNap = true) },
                requireMeasuredMotion = true)
            return rows
        }

        val trimmed = capture(41)
        val end = start + 41 * EPOCH_MS
        assertEquals(41, trimmed.count { it.kind == "sleepEpoch" })
        assertTrue(trimmed.all { it.endMs <= end })
        val hr = trimmed.single { it.kind == "heartRate" }
        assertEquals(65.0, hr.values.getValue("bpm"), 0.0)
        assertEquals(end, hr.endMs)
        val context = trimmed.single { it.kind == "sleepContextV1" }
        assertEquals(41.0, context.values.getValue("activeEpochs"), 0.0)
        assertEquals(2.0, context.values.getValue("role"), 0.0)
        assertEquals(end, context.endMs)
        val conflict = capture(39)
        assertEquals(40, conflict.size)
        assertTrue(conflict.all { it.kind == "sleepEpoch" })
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

    @Test fun averagedHeartRateEnablesBpmOnlyV2WithoutOpeningListeners() = runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = org.robolectric.Shadows.shadowOf(app.getSystemService(android.hardware.SensorManager::class.java))
        val client = com.gw7.netbridge.health.ipc.HealthPlatformClient(app)
        fun add(type: Int) = manager.addSensor(org.robolectric.shadows.ShadowSensor.newInstance(type))
        add(android.hardware.Sensor.TYPE_ACCELEROMETER)
        add(android.hardware.Sensor.TYPE_HEART_RATE)
        assertEquals(HealthTrackers.HEART_RATE_CONTINUOUS to SensorSource.WEAR, client.sleepV2BeatRoute())
        assertTrue(client.supportsSleepV2())
        add(android.hardware.Sensor.TYPE_HEART_BEAT)
        assertEquals(HealthTrackers.HEART_BEAT_CONTINUOUS to SensorSource.WEAR, client.sleepV2BeatRoute())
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

    private fun samsungHr(time: Long, flag: Int, vararg pairs: Pair<Int, Int>) = SensorSample(
        HealthTrackers.HEART_RATE_CONTINUOUS,
        time,
        (listOf(70, 0, flag, pairs.size) + pairs.flatMap { listOf(it.first, it.second) }).map { SensorValue(intValue = it) },
        SensorSource.SAMSUNG,
    )

    @Test fun writerWakingBeforeLateBatchRetainsMeasuredEpochButBoundsSilentSensor() {
        val g = SleepEpochGrid(start)
        val grace = 65_000L
        val arrival = start + 120_000L
        assertNull(g.takeElapsed(g.readyThrough(arrival, grace, true)))
        assertTrue(g.waitForEpoch(arrival, grace, true, 30_000L) > 0)
        val seq = com.gw7.netbridge.health.measure.SamsungBeatSequencer()
        val batch = (1..90).map { samsungHr(start + it * 1_000L, 1, 1_000 to 0) }
        g.samsung(batch, seq, arrival)
        assertEquals(0L, g.waitForEpoch(arrival, grace, true, 30_000L))
        val row = g.takeElapsed(g.readyThrough(arrival, grace, true))!!
        assertEquals(29, Base64.getDecoder().decode(row.payloadBase64).size / 4)
        assertEquals(0, g.lateIbi)

        // After the bounded native-batch history a truly missing epoch is explicitly unknown.
        val silent = SleepEpochGrid(start)
        assertNull(silent.takeElapsed(silent.readyThrough(start + silent.policy.retentionMs + EPOCH_MS - 1, grace, true)))
        val missing = silent.takeElapsed(silent.readyThrough(start + silent.policy.retentionMs + EPOCH_MS, grace, true))!!
        assertEquals("unknown", missing.quality)
        assertNull(missing.payloadBase64)
    }

    @Test fun samsungBeatSequencerPreservesContiguousTimingAndBreaksOnInvalidOrOffWrist() {
        val seq = com.gw7.netbridge.health.measure.SamsungBeatSequencer()
        // Multi-beat Watch7 report (ibi=[888, 760]) with flag=1, acc=0
        val r1 = seq.process(samsungHr(10_000L, 1, 888 to 0, 760 to 0))
        assertEquals(listOf(9_240L to 888, 10_000L to 760), r1)
        // Contiguous 1 Hz follow-up with flag=0 (transition report still carrying valid NORMAL_IBI=0)
        val r2 = seq.process(samsungHr(10_950L, 0, 800 to 0))
        assertEquals(listOf(10_800L to 800), r2)
        // Check CoreML Beat.follows: |dt - ibi| <= 100 ms
        assertTrue(kotlin.math.abs((r1[1].first - r1[0].first) - r1[1].second) <= 100)
        assertTrue(kotlin.math.abs((r2[0].first - r1[1].first) - r2[0].second) <= 100)

        // Bad accuracy (-1) inside a report preserves valid beats but breaks continuity (>100 ms gap)
        val r3 = seq.process(samsungHr(12_800L, 1, 810 to 0, 900 to -1, 760 to 0))
        assertEquals(2, r3.size)
        assertTrue(kotlin.math.abs((r3[1].first - r3[0].first) - r3[1].second) > 100)

        // Off-wrist negative flag (-10) drops report and breaks chain
        assertTrue(seq.process(samsungHr(13_800L, -10, 800 to 0)).isEmpty())
        // Empty ibiCount breaks chain
        assertTrue(seq.process(samsungHr(14_800L, 1)).isEmpty())
        // Next clean report re-anchors strictly to reportTs
        val r4 = seq.process(samsungHr(15_800L, 1, 820 to 0))
        assertEquals(listOf(15_800L to 820), r4)
    }

    @Test fun watch7SamsungHrEnablesSleepV2WhenPolicyAllowedAndBlocksWhenPolicyDenied() = runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val pm = org.robolectric.Shadows.shadowOf(app.packageManager)
        val component = android.content.ComponentName(
            com.gw7.netbridge.health.ipc.SamsungTrackerBinder.PACKAGE,
            com.gw7.netbridge.health.ipc.SamsungTrackerBinder.SERVICE,
        )
        val server = object : android.os.Binder() {
            init { attachInterface(null, com.gw7.netbridge.health.ipc.SamsungTrackerBinder.DESCRIPTOR) }
            override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
                data.enforceInterface(com.gw7.netbridge.health.ipc.SamsungTrackerBinder.DESCRIPTOR)
                reply?.writeNoException()
                if (code == 5) reply?.writeStringList(listOf(HealthTrackers.HEART_RATE_CONTINUOUS))
                return true
            }
        }
        val info = pm.addServiceIfNotPresent(component)
        info.exported = true
        info.applicationInfo = android.content.pm.ApplicationInfo(app.applicationInfo).apply {
            packageName = component.packageName
            uid = android.os.Binder.getCallingUid()
        }
        pm.addOrUpdateService(info)
        pm.addIntentFilterForService(component, android.content.IntentFilter(com.gw7.netbridge.health.ipc.SamsungTrackerBinder.ACTION))
        org.robolectric.Shadows.shadowOf(app).setComponentNameAndServiceForBindService(component, server)
        val sensorManager = org.robolectric.Shadows.shadowOf(app.getSystemService(android.hardware.SensorManager::class.java))
        sensorManager.addSensor(org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_ACCELEROMETER))

        // Keep the bound provider and the policy preferences in this test's application context.
        val client = com.gw7.netbridge.health.ipc.HealthPlatformClient(
            com.gw7.netbridge.health.ipc.PublicSensorClient(app),
            com.gw7.netbridge.health.ipc.SamsungTrackerConnection(app),
        )
        val routeJob = async { client.sleepV2BeatRoute() }
        withTimeout(3_000) {
            while (!routeJob.isCompleted) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertEquals(HealthTrackers.HEART_RATE_CONTINUOUS to SensorSource.SAMSUNG, routeJob.await())
        assertTrue(client.supportsSleepV2())

        // Policy blocked must disable Watch7 SleepV2 route
        app.getSharedPreferences("health_sensor_policy", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("blocked", true).commit()
        try {
            assertNull(client.sleepV2BeatRoute())
            assertFalse(client.supportsSleepV2())
        } finally {
            client.retryPolicy()
        }
    }

    @Test fun captureSleepEpochsWithSamsungBeatsProducesCoreMLV2CompatibleWearRecords() = runBlocking {
        var time = start
        var flushes = 0
        val records = mutableListOf<HealthRecord>()
        captureSleepEpochs(
            grid = SleepEpochGrid(start),
            now = { time },
            state = { if (time >= start + 60_000L) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
            samples = { tracker -> flow {
                if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS) {
                    repeat(675) { bin ->
                        val t = start + bin * 40L
                        if (t > time) time = t
                        emit(motion(t, 9.81f))
                    }
                } else {
                    // 30 contiguous 1 Hz Samsung reports (~800 ms IBIs -> 30 beats, rmssd computed)
                    for (sec in 1..30) {
                        val reportTs = start + sec * 1_000L
                        if (reportTs > time) time = reportTs
                        emit(samsungHr(reportTs, 1, (if (sec % 2 == 0) 810 else 790) to 0))
                    }
                }
                awaitCancellation()
            } },
            append = { record -> records.add(record); true },
            waitMs = { dt ->
                time += dt
                yield()
            },
            beatTracker = HealthTrackers.HEART_RATE_CONTINUOUS,
            beatSource = SensorSource.SAMSUNG,
            onBeatFlush = { flushes++ },
        )
        assertTrue(flushes >= 1)
        assertTrue(records.size >= 2)
        assertEquals("sleepSession", records.last().kind)
        val epoch = records.first { it.kind == "sleepEpoch" }
        val marker = records.last()
        assertEquals("wear", epoch.source)
        assertEquals("wear", marker.source)
        assertEquals("measured", epoch.quality)
        assertEquals(675.0, epoch.values.getValue("accSamples"), 0.0)
        assertTrue(epoch.values.containsKey("motionVariance"))
        assertTrue(epoch.values.containsKey("rmssdMs"))
        val decoded = Base64.getDecoder().decode(epoch.payloadBase64)
        assertTrue(decoded.size in 4..512 && decoded.size % 4 == 0)
        val buf = java.nio.ByteBuffer.wrap(decoded).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var prevOffset = -1
        while (buf.hasRemaining()) {
            val offset = buf.short.toInt() and 0xFFFF
            val ibi = buf.short.toInt() and 0xFFFF
            assertTrue(offset > prevOffset && offset < 30_000)
            assertTrue(ibi in 300..2000)
            prevOffset = offset
        }
    }

    @Test fun motionAloneNeverExitsCaptureAndWakeDetectorRequiresSixtyEpochsAndCorroboration() = runBlocking {
        // 1. captureSleepEpochs no longer breaks early on 3 high-motion epochs alone.
        var time = start
        val records = mutableListOf<HealthRecord>()
        captureSleepEpochs(
            grid = SleepEpochGrid(start),
            now = { time },
            state = { if (time >= start + 5 * 30_000L + 12_000L) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
            samples = { tracker -> flow {
                if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS) {
                    for (epoch in 0 until 5) {
                        for (bin in 0 until 675) {
                            val t = start + epoch * 30_000L + bin * 40L
                            if (t > time) time = t
                            emit(motion(t, if (bin % 2 == 0) 9.2f else 10.4f))
                        }
                        time = start + (epoch + 1) * 30_000L + 12_000L
                        yield()
                    }
                }
                awaitCancellation()
            } },
            append = { record -> records.add(record); true },
            waitMs = { dt -> time += dt; yield() },
        )
        assertEquals(5, records.count { it.kind == "sleepEpoch" })
        assertEquals("sleepSession", records.last().kind)

        // 2. WakeDetector enforces >= 60 epochs, unlock corroboration, and midnight-safe steps.
        val detector = WakeDetector()
        detector.reset(initialSteps = null)
        // Below 60 epochs nothing triggers auto-wake.
        detector.onScreenOn(1_000L)
        assertFalse(detector.onUserPresent(2_000L))
        assertFalse(detector.onScreenHoldElapsed(1_000L))
        assertFalse(detector.onEpoch(59, 1.0, 3_000L))
        assertFalse(detector.onSteps(500, 59)) // first reading re-baselines to 500
        assertFalse(detector.onSteps(600, 59)) // delta=100, still < 60 epochs

        // Midnight rollover re-baselines instead of firing false delta.
        detector.reset(initialSteps = 8_000)
        assertFalse(detector.onSteps(5, 60))
        assertFalse(detector.onSteps(19, 60))
        assertTrue(detector.onSteps(20, 60))

        // 20s screen-on WITHOUT unlock (notification glance) never wakes.
        detector.reset(initialSteps = 100)
        assertFalse(detector.onEpoch(60, 0.01, 0L))
        detector.onScreenOn(10_000L)
        assertFalse(detector.onScreenHoldElapsed(10_000L))
        // Unlocking during that screen-on allows hold expiry to wake.
        detector.onUserPresent(15_000L)
        assertTrue(detector.onScreenHoldElapsed(10_000L))

        // Duplicate USER_PRESENT in same screen-on never double-counts; 2nd distinct unlocked session wakes.
        detector.reset(initialSteps = 100)
        detector.onEpoch(60, 0.01, 0L)
        detector.onScreenOn(1_000L)
        assertFalse(detector.onUserPresent(2_000L))
        assertFalse(detector.onUserPresent(3_000L)) // duplicate ignored
        detector.onScreenOff()
        detector.onScreenOn(30_000L)
        assertTrue(detector.onUserPresent(31_000L))

        // Isolated high motion (no screen-on) never wakes even after 60 epochs.
        detector.reset(initialSteps = 100)
        assertFalse(detector.onEpoch(60, 0.5, 100_000L))
        assertFalse(detector.onEpoch(61, 0.5, 130_000L))
        assertFalse(detector.onEpoch(62, 0.5, 160_000L))
        // Corroborated by recent screen-on -> wakes.
        detector.onScreenOn(170_000L)
        assertTrue(detector.onEpoch(63, 0.5, 190_000L))
    }

    @Test fun manualOnlyModeSuppressesOvernightHeartRateSummaryAndTimeoutFlushSurvives() = runBlocking {
        var time = start
        val records = mutableListOf<HealthRecord>()
        var flushAttempts = 0
        captureSleepEpochs(
            grid = SleepEpochGrid(start),
            now = { time },
            state = { if (time >= start + 190_000L) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
            samples = { tracker -> flow {
                if (tracker == HealthTrackers.HEART_RATE_CONTINUOUS) {
                    for (sec in 1..15) {
                        val t = start + sec * 1_000L
                        if (t > time) time = t
                        emit(samsungHr(t, 1, 800 to 0))
                    }
                }
                awaitCancellation()
            } },
            append = { r -> records.add(r); true },
            waitMs = { dt -> time += dt; yield() },
            beatTracker = HealthTrackers.HEART_RATE_CONTINUOUS,
            beatSource = SensorSource.SAMSUNG,
            onBeatFlush = {
                flushAttempts++
                try {
                    withTimeout(1) { delay(5_000) }
                } catch (_: TimeoutCancellationException) {
                    // Mirrors SleepV2Capture's flush lambda: timeout must not kill periodic loop.
                }
            },
            emitHrWindow = false,
        )
        assertTrue(flushAttempts >= 2)
        assertTrue(records.any { it.kind == "sleepEpoch" && it.values.containsKey("hrMedianBpm") })
        assertTrue(records.none { it.kind == "heartRate" })
        assertEquals("sleepSession", records.last().kind)
    }

    @Test fun gracefulEndEmitsSessionOnlyWithAtLeastSixtyEpochsAndFlushesSilentlyDuringNight() = runBlocking {
        suspend fun runGraceful(targetEpochs: Int): Triple<List<HealthRecord>, List<Boolean>, Boolean> {
            var time = start
            val committed = mutableListOf<HealthRecord>()
            val notifyFlags = mutableListOf<Boolean>()
            var finalized = false
            val endAt = start + targetEpochs * 30_000L
            captureSleepEpochs(
                grid = SleepEpochGrid(start),
                now = { time },
                state = { if (time >= endAt + 1_000L) SleepV2State.GRACEFUL_END else SleepV2State.ACTIVE },
                samples = { tracker -> flow {
                    if (tracker == HealthTrackers.HEART_BEAT_CONTINUOUS) {
                        for (ep in 0 until targetEpochs) {
                            val epStart = start + ep * 30_000L
                            while (time < epStart) yield()
                            for (b in 0 until 10) {
                                val t = epStart + (b + 1) * 1_000L
                                if (t > time) time = t
                                emit(beat(t, if (ep % 2 == 0) 1000 else 800))
                            }
                            yield()
                        }
                    }
                    awaitCancellation()
                } },
                append = { false },
                waitMs = { dt -> time += dt; yield() },
                appendBatch = { batch, notify ->
                    notifyFlags.add(notify)
                    committed.addAll(batch)
                    true
                },
                batchFlushEpochs = 10,
                onFinalized = { finalized = true },
            )
            return Triple(committed, notifyFlags, finalized)
        }

        val (shortRows, shortNotifies, shortFinalized) = runGraceful(59)
        assertEquals(59, shortRows.count { it.kind == "sleepEpoch" })
        assertTrue(shortRows.none { it.kind == "sleepSession" })
        assertTrue(shortRows.none { it.kind == "heartRate" })
        assertTrue(shortRows.any { it.kind == "sleepEpoch" && nightPulseProvenance(it) == NightPulseProvenance.IBI_DERIVED })
        assertFalse(shortFinalized)
        assertTrue(shortNotifies.dropLast(1).all { !it })
        assertTrue(shortNotifies.last())

        val (fullRows, fullNotifies, fullFinalized) = runGraceful(60)
        assertEquals(60, fullRows.count { it.kind == "sleepEpoch" })
        assertEquals("sleepSession", fullRows.last().kind)
        assertEquals(60.0, fullRows.last().values.getValue("epochs"), 0.0)
        // All real beats remain in the sleep feature grid, but no direct
        // measured pulse was acquired in this public beat-only test.
        assertTrue(fullRows.none { it.kind == "heartRate" })
        val derived = fullRows.filter { nightPulseProvenance(it) == NightPulseProvenance.IBI_DERIVED }
        assertTrue(derived.isNotEmpty())
        assertTrue(derived.all { it.payloadBase64 != null && it.values.containsKey("hrMedianBpm") })
        assertTrue(fullFinalized)
        assertTrue(fullNotifies.dropLast(1).all { !it })
        assertTrue(fullNotifies.last())
    }

    @Test fun mixedNightHrWindowExportsOnlyDirectPulse() = runBlocking {
        val grid = SleepEpochGrid(start, limit = 3)
        val seq = SamsungBeatSequencer()
        fun direct(t: Long, bpm: Int) = samsungHr(t,1).let { r ->
            r.copy(values = listOf(SensorValue(intValue=bpm)) + r.values.drop(1))
        }
        grid.samsung(listOf(direct(start+1000,60)),seq,start+90_000)
        // Six valid measured IBI, no direct BPM flag. This epoch must
        // retain its estimate without contributing to measured export.
        grid.samsung(listOf(samsungHr(start+31_000,0,*Array(6){500 to 0}),
            samsungHr(start+36_000,0)),seq,start+90_000)
        grid.samsung(listOf(direct(start+61_000,90)),seq,start+90_000)
        val rows = mutableListOf<HealthRecord>()
        captureSleepEpochs(grid, { start+90_000 }, { SleepV2State.ACTIVE },
            { flow { awaitCancellation() } }, { rows.add(it) })
        val epochs = rows.filter { it.kind == "sleepEpoch" }
        assertEquals(listOf(NightPulseProvenance.DIRECT,NightPulseProvenance.IBI_DERIVED,NightPulseProvenance.DIRECT),
            epochs.map(::nightPulseProvenance))
        assertEquals(120.0,epochs[1].values.getValue("hrMedianBpm"),0.001)
        val hr = rows.single { it.kind == "heartRate" }
        assertEquals(75.0,hr.values.getValue("bpm"),0.001)
        assertEquals("measured",hr.quality)
    }

    @Test fun sleepV2AccelerometerUsesBatchedLowRateParameters() {
        assertEquals(40_000, com.gw7.netbridge.health.ipc.HealthPlatformClient.SLEEP_V2_ACCEL_PERIOD_US)
        assertEquals(30_000_000, com.gw7.netbridge.health.ipc.HealthPlatformClient.SLEEP_V2_ACCEL_BATCH_US)
    }

    @Test fun reliablePublicBpmUsesTrainingRangeWithoutInventingIntervals() {
        val t = 1_800_000L
        val grid = SleepEpochGrid(t)
        for ((index, bpm) in listOf(34, 35, 190, 191, 140).withIndex()) {
            val sample = SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, t + index * 5_000L,
                listOf(SensorValue(intValue = bpm), SensorValue(), SensorValue(intValue = if (bpm == 140) 0 else 1)),
                SensorSource.WEAR)
            grid.add(sample, t + 30_000L)
        }
        val row = grid.takeElapsed(t + 30_000L)!!
        assertEquals(112.5, row.values.getValue("hrMedianBpm"), 0.0)
        assertEquals(35.0, row.values.getValue("hrMinBpm"), 0.0)
        assertEquals(2.0, row.values.getValue("hrBins"), 0.0)
        assertNull(row.payloadBase64)
    }


    @Test fun samsungPartialTransfersOnceAndNeverSeedsPublicMotion() {
        fun samsung(at: Long) = SensorSample(HealthTrackers.ACCELEROMETER_CONTINUOUS, at,
            listOf(4096, 0, 0).map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)
        val active = start + 30_000L
        val history = MotionHistory()
        repeat(750) { history.add(samsung(start + it * 40L)) }
        repeat(375) { history.add(samsung(active + it * 40L)) }
        val handoff = history.takeForCapture(active)
        assertEquals(SensorSource.SAMSUNG, handoff.source)
        assertNotNull(handoff.prefix.single().values["motionVariance"])
        assertNull(history.takeForCapture(active).active)

        val publicGrid = SleepEpochGrid(start, preCount = 1)
        publicGrid.seedActive(active, handoff.active)
        assertEquals(0.0, publicGrid.takeElapsed(active + 30_000L)!!.values.getValue("accSamples"), 0.0)

        val samsungGrid = SleepEpochGrid(start, preCount = 1, motionSource = SensorSource.SAMSUNG)
        samsungGrid.seedActive(active, handoff.active)
        for (i in 370 until 750) samsungGrid.add(samsung(active + i * 40L), active + 30_000L)
        val row = samsungGrid.takeElapsed(active + 30_000L)!!
        assertEquals(750.0, row.values.getValue("accSamples"), 0.0)
        assertNotNull(row.values["motionVariance"])
    }

}
