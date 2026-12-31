package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.ipc.HealthFailure
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorValue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class MeasurementSessionTest {
    private fun sample(t:Long,bpm:Int,lock:Int=1)=SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS,
        t,listOf(SensorValue(intValue=bpm),SensorValue(),SensorValue(intValue=lock)))

    @Test fun validBpmCannotEnableOtherSensors() {
        val caps=setOf(HealthTrackers.HEART_RATE_CONTINUOUS)
        assertTrue(Measure.HEART.supported(caps))
        assertTrue(Measure.BREATHING.supported(emptySet()))
        assertFalse(Measure.VARIABILITY.supported(caps))
        assertFalse(Measure.ECG.supported(caps))
    }
    @Test fun heartRejectsStaleDuplicateUnlockedAndWrongTracker() {
        val c=SpotCollector(Measure.HEART,1000)
        c.add(sample(999,90),0);c.add(sample(1_200,200).copy(trackerType="unknown"),500)
        c.add(sample(1_300,250),7_000) // In session, but now stale.
        c.add(sample(10_000,80),7_000) // A public timestamp from the future.
        c.add(sample(7_000,60,0),6_000)
        c.add(sample(6_900,130),6_100) // Out of order after contact was lost.
        assertFalse(c.heartReady)
        c.add(sample(7_500,130),6_500);c.add(sample(7_500,180),6_500)
        c.add(sample(8_000,70),7_000);c.add(sample(8_500,74),7_500)
        val (start,values)=c.finish(8_800)
        assertEquals(7500L,start);assertEquals(74.0,values["bpm"]!!,.001)
        assertThrows(SessionIssue::class.java) { c.finish(16_000) }
    }
    @Test fun samsungBatchConsumesEveryValidIbiAndKeepsInvalidMarkers() {
        val batch = SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS,1000,
            listOf(60,0,1,3,900,0,1000,1,1100,0).map { SensorValue(intValue=it) },
            com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG)
        assertEquals(listOf(900,null,1100),SamsungMeasurements.intervals(batch))
    }
    @Test fun clockSkewAndPartialIbiArraysDoNotLoseLock() {
        for (offset in listOf(-4500L,4500L)) {
            val c = SpotCollector(Measure.HEART,10000)
            c.add(sample(10000+offset,60,-10).copy(source=SensorSource.SAMSUNG),0)
            assertNull(c.lockElapsed)
            for (n in 0L..20L) c.add(sample(10000+offset+n*1000,72).copy(source=SensorSource.SAMSUNG),n*1000)
            assertEquals(72,c.liveBpm)
            assertEquals(72.0,c.finish(30000).second.getValue("bpm"),0.0)
        }
        val batch = sample(1000,70).copy(values=listOf(70,850,1,5,850,0,870).map { SensorValue(intValue=it) })
        assertEquals(listOf(850),SamsungMeasurements.intervals(batch))
        // Foreground oxygen is capped at 30 s; BIA/MFBIA time limits stay unchanged.
        assertEquals(listOf(30,45,45),listOf(Measure.OXYGEN,Measure.BODY,Measure.MFBIA).map { it.seconds })
    }
    @Test fun samsungBatchesCanEndBefore55SecondsWithCleanMeasuredCoverage() {
        for (kind in listOf(Measure.VARIABILITY, Measure.STRESS)) {
            val c = SpotCollector(kind, 10_000)
            fun report(time: Long, accuracy: Int) = SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, time,
                (listOf(60,0,1,5) + List(5) { listOf(1000,accuracy) }.flatten()).map { SensorValue(intValue=it) },
                com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG)
            // Five real 1,000 ms intervals require 5 s of acquisition, not an
            // invented burst of 5 s of beat data at elapsed=1 s. Preserve the
            // older variability fixture; use physically possible batch timing for stress.
            val stress = kind == Measure.STRESS
            val warmup1 = if (stress) 5_000L else 0L
            val warmup2 = if (stress) 10_000L else 500L
            val lockAt = if (stress) 15_000L else 1_000L
            val period = if (stress) 5_000L else 4_950L
            c.add(report(10_000 + warmup1,500),warmup1)
            c.add(report(10_000 + warmup2,-1),warmup2)
            assertNull(c.lockElapsed)
            for (n in 0..11) c.add(report(10_000L+lockAt+n*period,0),lockAt+n*period)
            assertEquals(lockAt,c.lockElapsed)
            assertEquals(60,c.beatCount)
            val last = 10_000L + lockAt + 11 * period
            assertEquals(0.0,c.finish(last+5_550L).second.getValue("rmssdMs"),0.0)
            // Tolerate brief trailing hiccup (< 20s end lag) once a valid window is captured; fail past 20s.
            assertEquals(0.0,c.finish(last+14_550L).second.getValue("rmssdMs"),0.0)
            assertThrows(SessionIssue::class.java) { c.finish(last+20_550L) }
        }
    }

    @Test fun bodyRequiresFullProgressAndContactOnBothScales() {
        for (kind in listOf(HealthTrackers.BIA_ON_DEMAND,HealthTrackers.MFBIA_ON_DEMAND,HealthTrackers.MF_BIA_ON_DEMAND)) {
            fun point(raw: Float, status: Int = 0): SensorSample {
                val values = MutableList(if (kind == HealthTrackers.BIA_ON_DEMAND) 12 else 10) { SensorValue(floatValue=10f) }
                values[if (values.size == 12) 0 else 8] = SensorValue(intValue=status)
                if (kind == HealthTrackers.BIA_ON_DEMAND) values[10] = SensorValue(floatValue=550f)
                values[9] = SensorValue(floatValue=raw)
                return SensorSample(kind,1000,values)
            }
            for (n in 1..14) assertNull(SamsungMeasurements.terminal(point(n/15f)))
            for (raw in listOf(Float.NaN,-1f,0f,.98f,2f,98f,101f)) assertNull(SamsungMeasurements.terminal(point(raw)))
            for (raw in listOf(.99f,1f,99f,100f)) {
                assertNotNull(SamsungMeasurements.terminal(point(raw)))
                assertNull(SamsungMeasurements.terminal(point(raw,9)))
            }
            assertEquals(.5f,SamsungMeasurements.bodyFraction(point(50f))!!,0f)
            assertTrue(SamsungMeasurements.bodyHint(point(.5f,10)).contains("strap"))
        }
    }

    @Test fun oxygenAndTemperatureRequireTerminalStatus() {
        val oxygen = SensorSample(HealthTrackers.SPO2_ON_DEMAND,1000,listOf(2,97,70,1).map { SensorValue(intValue=it) })
        assertEquals(97.0,SamsungMeasurements.terminal(oxygen)!!.getValue("percent"),0.0)
        assertNull(SamsungMeasurements.terminal(oxygen.copy(values=listOf(1,97,70,1).map { SensorValue(intValue=it) })))
        val temp = SensorSample(HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND,1000,listOf(SensorValue(floatValue=33f),SensorValue(floatValue=24f),SensorValue(intValue=0)))
        assertEquals(33.0,SamsungMeasurements.terminal(temp)!!.getValue("celsius"),0.0)
    }
    @Test fun compositionAndSweatLossRequireCompleteTerminalValues() {
        val body = SensorSample(HealthTrackers.BIA_ON_DEMAND,1000,listOf(SensorValue(intValue=0)) + listOf(24f,15f,40f,35f,22f,1500f,76f,50f,100f,450f,6.5f).map { SensorValue(floatValue=it) })
        val composition = SamsungMeasurements.terminal(body)!!
        assertEquals(24.0,composition.getValue("bodyFatPercent"),0.0)
        assertEquals(50.0,composition.getValue("leanMassKg"),0.0)
        assertEquals(10,composition.size)
        assertNull(SamsungMeasurements.terminal(body.copy(values=body.values.dropLast(1))))
        val mfValues = listOf(100f,1f,200f,2f,300f,3f,400f,4f).map { SensorValue(floatValue=it) }
        val mf = SensorSample(HealthTrackers.MF_BIA_ON_DEMAND,1000,mfValues+listOf(SensorValue(intValue=0),SensorValue(floatValue=100f)))
        assertEquals(8,SamsungMeasurements.terminal(mf)!!.size)
        assertNull(SamsungMeasurements.terminal(mf.copy(values=mfValues+listOf(SensorValue(intValue=23),SensorValue(floatValue=25f)))))
        val sweat = SensorSample(HealthTrackers.SWEAT_LOSS,1000,listOf(SensorValue(floatValue=500f),SensorValue(intValue=0)))
        assertEquals(500.0,SamsungMeasurements.terminal(sweat)!!.getValue("sweatLossMl"),0.0)
        assertNull(SamsungMeasurements.terminal(sweat.copy(values=sweat.values.reversed())))
    }
    @Test fun breathingCompletesWithoutRegisteringASensor() = runBlocking {
        var time=0L
        val kinds=mutableSetOf<String>()
        val record=MeasurementSession({error("cannot open a sensor")},{time},{5_000},{time+=it})
            .run(Measure.BREATHING,3){ kinds+=it.guidance }
        assertEquals(5_000L,record.startMs);assertEquals(185_000L,record.endMs)
        assertEquals(180.0,record.values["durationSec"]!!,0.0);assertEquals(2,kinds.size)
    }
    @Test fun steadyOnChangeAndBurstBothFinishWithOnlyMeasuredBpmAndTimes() = runBlocking {
        for (reports in listOf(listOf(73), listOf(72, 75), listOf(75, 73, 77))) {
            var now = 0L
            var closed = false
            val shown = mutableListOf<String>()
            val source = if (reports.size == 3) SensorSource.SAMSUNG else SensorSource.WEAR
            val session = MeasurementSession({ flow {
                try {
                    emit(sample(995, 110).copy(source=source)) // previously buffered
                    reports.forEachIndexed { i, bpm -> emit(sample(1100L+i*100, bpm).copy(source=source)) }
                    awaitCancellation() // steady wrist need not trigger another callback
                } finally { closed = true }
            } }, { now }, { 1000 }, { now += it; yield() })
            val record = session.run(Measure.HEART, 1) { shown += it.guidance }
            assertEquals(reports.sorted()[(reports.size-1)/2].toDouble(), record.values.getValue("bpm"), 0.0)
            assertEquals(1100L, record.startMs)
            assertEquals(1100L+(reports.size-1)*100, record.endMs)
            assertEquals(source.name.lowercase(), record.source)
            assertTrue(shown.any { it.contains("${reports.first()} bpm") })
            assertTrue(closed && now < 3000)
        }
    }
    @Test fun currentContactLossClearsWholeLockAndReorderedReportsCannotRestoreIt() {
        val c = SpotCollector(Measure.HEART, 1000)
        c.add(sample(1100, 80), 100)
        c.add(sample(1200, 85), 200)
        c.add(sample(1200, 0, 0), 200)
        c.add(sample(1150, 85), 201)
        c.add(sample(1200, 85), 201)
        assertNull(c.liveBpm); assertFalse(c.heartReady)
        assertThrows(SessionIssue::class.java) { c.finish(1300) }
        c.add(sample(1400, 72), 400)
        assertTrue(c.heartReady)
        assertEquals(1400L to mapOf("bpm" to 72.0), c.finish(1600))
        c.add(sample(1500, 400), 500)
        assertFalse(c.heartReady)
    }
    @Test fun spotPrefersAdvertisedPublicSensorButBeatMeasurementsKeepTheirRoute() {
        val hr = HealthTrackers.HEART_RATE_CONTINUOUS
        val caps = HealthCapabilities(setOf(hr, HealthTrackers.ECG_ON_DEMAND), setOf(hr))
        assertNull(Measure.HEART.sessionCapabilities(caps).samsungName(hr))
        for (m in listOf(Measure.VARIABILITY, Measure.STRESS)) {
            assertSame(caps, m.sessionCapabilities(caps))
            assertEquals(hr, m.resolve(caps))
        }
        val vendorOnly = HealthCapabilities(setOf(hr), emptySet())
        assertSame(vendorOnly, Measure.HEART.sessionCapabilities(vendorOnly))
    }

    @Test fun noContactTimesOutAndClosesRegistration() = runBlocking {
        var time=0L;var closed=false
        val session=MeasurementSession({flow<SensorSample>{try { awaitCancellation() } finally { closed=true }}},
            {time},{1_000},{time+=it;yield()})
        try { session.run(Measure.HEART,1){};fail("should time out") } catch(_:SessionIssue) {}
        assertTrue(closed);assertEquals(45_000L,time)
    }
    @Test fun cancelStopsSourceAndProducesNoRecord() = runBlocking {
        var closed=false; var completed=false
        val registered=CompletableDeferred<Unit>()
        val session=MeasurementSession({ flow<SensorSample>{ try { registered.complete(Unit);awaitCancellation() }
            finally { closed=true } } },{0L},{1_000},{awaitCancellation()})
        val job=launch {session.run(Measure.VARIABILITY,1){};completed=true}
        registered.await();job.cancelAndJoin();assertTrue(closed);assertFalse(completed)
    }

    @Test fun stressAndVariabilitySurfaceLiveBpmBeforeIbiLockAndAllow45sWarmup() = runBlocking {
        for (kind in listOf(Measure.STRESS, Measure.VARIABILITY)) {
            val c = SpotCollector(kind, 10_000)
            // status=1 with BPM but no IBIs yet: show BPM without setting beat lock.
            val hrOnly = SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, 15_000,
                listOf(68, 0, 1, 0).map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)
            c.add(hrOnly, 5_000)
            assertNull(c.lockElapsed)
            assertEquals(68, c.liveBpm)
            assertTrue(c.warmupHint(5).contains("68 bpm"))
            // Timeout must allow 45 s warmup before failing (not 20 s).
            var time = 0L
            var closed = false
            val session = MeasurementSession({ flow<SensorSample> { try { awaitCancellation() } finally { closed = true } } },
                { time }, { 1_000 }, { time += it; yield() })
            try { session.run(kind, 1) {}; fail("should time out") } catch (_: SessionIssue) {}
            assertTrue(closed)
            assertEquals(45_000L, time)
        }
    }

    @Test fun heartAllowsSmallPublicClockJitterAndRejectsFarFutureOrReorderedLoss() {
        val c = SpotCollector(Measure.HEART, 1_000)
        // Far future (-2000 ms) is rejected.
        c.add(sample(3_100, 74), 100)
        assertFalse(c.heartReady)
        // Slight public clock lead (-300 ms) is accepted.
        c.add(sample(1_400, 71), 100)
        assertTrue(c.heartReady)
        assertEquals(71, c.liveBpm)
        // Real loss at t=1500 clears lock and rejects out-of-order t=1450.
        c.add(sample(1_500, 0, 0), 500)
        c.add(sample(1_450, 72), 550)
        assertFalse(c.heartReady)
        assertNull(c.liveBpm)
    }

    @Test fun continuousSessionCallsFlushWhileActiveAndStopsOnExit() = runBlocking {
        var now = 0L
        var flushes = 0
        val flushed = CompletableDeferred<Unit>()
        val session = MeasurementSession(
            samples = { flow {
                flushed.await()
                emit(sample(1_000L + now, 72).copy(source = SensorSource.SAMSUNG))
                awaitCancellation()
            } },
            monotonic = { now },
            utc = { 1_000L },
            wait = { delayMs ->
                now += delayMs
                yield()
            },
            onFlush = {
                flushes++
                flushed.complete(Unit)
            },
        )
        val record = session.run(Measure.HEART, 1) {}
        assertEquals(72.0, record.values.getValue("bpm"), 0.0)
        assertTrue(flushes >= 1)
    }

    @Test fun stressWaitsThroughWarmupFlagZeroThenLocksAndSurvivesMidSessionDip() {
        val c = SpotCollector(Measure.STRESS, 10_000)
        fun samsungReport(t: Long, flag: Int, vararg pairs: Pair<Int, Int>) = SensorSample(
            HealthTrackers.HEART_RATE_CONTINUOUS, t,
            (listOf(68, 0, flag, pairs.size) + pairs.flatMap { listOf(it.first, it.second) }).map { SensorValue(intValue = it) },
            SensorSource.SAMSUNG,
        )
        // Unstable warmup flag=0 with noisy -1 beats must not lock early, but show stabilizing hint.
        c.add(samsungReport(12_000, 0, 800 to -1), 2_000)
        assertNull(c.lockElapsed)
        assertTrue(c.warmupHint(2).contains("stabilizing"))
        // Still does not lock on a single clean flag=0 beat.
        c.add(samsungReport(13_000, 0, 800 to 0), 3_000)
        assertNull(c.lockElapsed)
        // Locks reliably at flag=1 with clean beat.
        c.add(samsungReport(19_000, 1, 800 to 0), 9_000)
        assertEquals(9_000L, c.lockElapsed)
        // Brief mid-session flag=0 dip carrying a clean beat stays locked and adds beat.
        val before = c.beatCount
        c.add(samsungReport(20_000, 0, 810 to 0), 10_000)
        assertEquals(before + 1, c.beatCount)
        // 3 consecutive clean flag=0 beats can also establish lock during warmup.
        val c2 = SpotCollector(Measure.STRESS, 10_000)
        c2.add(samsungReport(11_000, 0, 800 to 0, 810 to 0, 790 to 0), 1_000)
        assertEquals(1_000L, c2.lockElapsed)
        assertEquals(3, c2.beatCount)
        // 2 clean flag=0 beats separated by an empty ibi=0 tick lock without waiting for a 3rd beat.
        val c3 = SpotCollector(Measure.STRESS, 10_000)
        c3.add(samsungReport(10_500, -999), 500)
        assertTrue(c3.warmupHint(1).contains("busy"))
        c3.add(samsungReport(11_000, 0, 800 to 0), 1_000)
        assertNull(c3.lockElapsed)
        assertTrue(c3.warmupHint(1).contains("1 beat"))
        c3.add(samsungReport(12_000, 0, 0 to 500), 2_000)
        assertNull(c3.lockElapsed)
        c3.add(samsungReport(13_000, 0, 810 to 0), 3_000)
        assertEquals(3_000L, c3.lockElapsed)
        assertEquals(1, c3.beatCount)
        // Clean flag=0 beat followed by flag=1 live BPM tick (no bad beats) also locks cleanly.
        val c4 = SpotCollector(Measure.STRESS, 10_000)
        c4.add(samsungReport(11_000, 0, 800 to 0), 1_000)
        assertNull(c4.lockElapsed)
        c4.add(samsungReport(12_000, 1), 2_000)
        assertEquals(2_000L, c4.lockElapsed)
        assertEquals(68, c4.liveBpm)
    }

    @Test fun oxygenQualityGuardsAndStatusHints() = runBlocking {
        fun spo2(status: Int, pct: Int, bpm: Int = 70, acc: Int = 1) = SensorSample(
            HealthTrackers.SPO2_ON_DEMAND, 1_000,
            listOf(status, pct, bpm, acc).map { SensorValue(intValue = it) },
            SensorSource.SAMSUNG,
        )
        // Negative accuracy, 70% floor clamp, <88% with acc=0, or <85% without a locked HR are rejected.
        assertNull(SamsungMeasurements.terminal(spo2(2, 95, 70, -1)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 70, 67, 0)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 84, 70, 0)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 83, 0, 1)))
        // Real low SpO2 with a valid locked HR and positive accuracy is preserved.
        assertEquals(83.0, SamsungMeasurements.terminal(spo2(2, 83, 72, 1))!!.getValue("percent"), 0.0)
        // Normal reading without HR (0) or 2-element payload is still preserved.
        assertEquals(95.0, SamsungMeasurements.terminal(spo2(2, 95, 0, 0))!!.getValue("percent"), 0.0)
        assertEquals(96.0, SamsungMeasurements.terminal(
            SensorSample(HealthTrackers.SPO2_ON_DEMAND, 1_000, listOf(2, 96).map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)
        )!!.getValue("percent"), 0.0)
        // Hints distinguish -4 (movement) and -5 (low signal), and terminal status=2 with bad quality fails immediately.
        val hints = mutableListOf<String>()
        val badSession = MeasurementSession({ flow {
            emit(spo2(-4, 0, 0, 0))
            emit(spo2(-5, 0, 0, 0))
            emit(spo2(2, 70, 67, 0))
            awaitCancellation()
        } }, { 0L }, { 1_000L }, { })
        try {
            badSession.run(Measure.OXYGEN, 1) { hints += it.guidance }
            fail("expected SessionIssue for low-quality terminal SpO2")
        } catch (e: SessionIssue) {
            assertTrue(e.display.contains("Low-quality"))
            assertTrue(e.display.contains("accuracy too low"))
        }
        assertTrue(hints.any { it.contains("Movement") })
        assertTrue(hints.any { it.contains("Low signal") })
        // Status -6 throws immediately with helpful guidance.
        val timeoutSession = MeasurementSession({ flow {
            emit(spo2(-6, 0, 0, 0))
            awaitCancellation()
        } }, { 0L }, { 1_000L }, { })
        try {
            timeoutSession.run(Measure.OXYGEN, 1) {}
            fail("expected SessionIssue for -6")
        } catch (e: SessionIssue) {
            assertTrue(e.display.contains("timed out"))
        }
    }

    @Test fun stressIgnoresZeroIbiTicksAndUsesCalmPreparingSensorCopy() {
        val c = SpotCollector(Measure.STRESS, 10_000)
        fun samsungReport(t: Long, flag: Int, vararg pairs: Pair<Int, Int>) = SensorSample(
            HealthTrackers.HEART_RATE_CONTINUOUS, t,
            (listOf(55, 0, flag, pairs.size) + pairs.flatMap { listOf(it.first, it.second) }).map { SensorValue(intValue = it) },
            SensorSource.SAMSUNG,
        )
        c.add(samsungReport(10_500, 0), 500)
        assertEquals("Preparing sensor…", c.warmupHint(1))
        // Resting HR ~55 bpm: alternate valid 1090ms beat ticks with empty [0] ticks for 55 s.
        var t = 11_000L
        var beatIdx = 0
        while (t <= 66_000L) {
            if (beatIdx % 2 == 0) {
                val ibi = if ((beatIdx / 2) % 2 == 0) 1080 else 1100
                c.add(samsungReport(t, 1, ibi to 0), t - 10_000L)
            } else {
                c.add(samsungReport(t, 1, 0 to 500), t - 10_000L)
            }
            beatIdx++
            t += 1_000L
        }
        val (_, values) = c.finish(66_500L)
        assertTrue(values.getValue("rmssdMs") > 0.0)
        assertTrue(values.getValue("sdnnMs") > 0.0)
    }

    @Test fun stressFinishesEarlyAt30sWhenCleanBeatsReadyAndFlushesBeforeStop() = runBlocking {
        var now = 0L
        var flushes = 0
        val session = MeasurementSession(
            samples = { flow {
                var sec = 0
                while (true) {
                    val t = 10_000L + sec * 1_000L
                    while (now < sec * 1_000L) yield()
                    emit(SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, t,
                        listOf(75, 0, 1, 1, if (sec % 2 == 0) 790 else 810, 0).map { SensorValue(intValue = it) },
                        SensorSource.SAMSUNG))
                    sec++
                    yield()
                }
            } },
            monotonic = { now },
            utc = { 10_000L },
            wait = { dt ->
                if (dt <= 1_000L) now += dt
                yield()
            },
            onFlush = { flushes++ },
        )
        val record = session.run(Measure.STRESS, 1) {}
        assertTrue(now < 60_000L)
        assertTrue(flushes >= 1)
        assertTrue(record.values.getValue("rmssdMs") > 0.0)
    }

    @Test fun stressHandlesSegmentedCleanBeatsTransientAgcDipsAndReportsDiagnosticsOnFailure() = runBlocking {
        fun samsungReport(t: Long, flag: Int, vararg pairs: Pair<Int, Int>) = SensorSample(
            HealthTrackers.HEART_RATE_CONTINUOUS, t,
            (listOf(72, 0, flag, pairs.size) + pairs.flatMap { listOf(it.first, it.second) }).map { SensorValue(intValue = it) },
            SensorSource.SAMSUNG,
        )
        // 1) Two clean 20-beat segments separated by a transient flag=-8 dip and acc=-1 burst (3 s batching delay).
        val c = SpotCollector(Measure.STRESS, 10_000)
        var t = 11_000L
        repeat(20) { idx ->
            c.add(samsungReport(t, 1, (if (idx % 2 == 0) 790 else 810) to 0), t - 10_000L)
            t += 1_000L
        }
        // Transient optical blip: 2 reports with flag=-8 + 5 noisy acc=-1 beats (< 8 threshold, so no strap nag)
        c.add(samsungReport(t, -8), t - 10_000L); t += 1_000L
        c.add(samsungReport(t, -8), t - 10_000L); t += 1_000L
        repeat(5) {
            c.add(samsungReport(t, 1, 800 to -1), t - 10_000L)
            t += 1_000L
        }
        assertTrue(c.badBeatStreak in 4..7)
        // Next clean segment after 3 s delivery jitter (must not insert bogus gap if rawIntervalSum covers it)
        t += 2_000L
        repeat(20) { idx ->
            c.add(samsungReport(t, 1, (if (idx % 2 == 0) 795 else 805) to 0), t - 10_000L)
            t += 1_000L
        }
        assertEquals(0, c.badBeatStreak)
        assertEquals(72, c.liveBpm)
        val (_, values) = c.finish(t + 1_000L)
        assertTrue(values.getValue("rmssdMs") > 0.0)
        assertTrue(values.getValue("sdnnMs") > 0.0)

        // 2) Truly sparse/noisy session (< 24 clean beats) still fails honestly with diagnostic counts.
        val sparse = SpotCollector(Measure.STRESS, 10_000)
        var st = 11_000L
        repeat(15) {
            sparse.add(samsungReport(st, 1, 800 to 0), st - 10_000L)
            st += 1_000L
        }
        repeat(25) {
            sparse.add(samsungReport(st, 1, 800 to -1), st - 10_000L)
            st += 1_000L
        }
        val err = assertThrows(SessionIssue::class.java) { sparse.finish(st + 1_000L) }
        assertTrue(err.display.contains("clean=15"))
        assertTrue(err.display.contains("bad=25"))
        assertTrue(err.display.contains("f=1:40"))
        assertTrue(err.display.contains("a=-1:25/0:15"))

        // 3) Sustained bad beats (>= 8) triggers strap guidance in MeasurementSession.
        var now = 0L
        val hints = mutableListOf<String>()
        val noisySession = MeasurementSession(
            samples = { flow {
                var sec = 0
                while (sec < 65) {
                    val ts = 10_000L + sec * 1_000L
                    while (now < sec * 1_000L) yield()
                    val acc = if (sec < 5) 0 else -1
                    emit(samsungReport(ts, 1, 800 to acc))
                    sec++
                    yield()
                }
                awaitCancellation()
            } },
            monotonic = { now },
            utc = { 10_000L },
            wait = { dt -> now += dt; yield() },
        )
        try {
            noisySession.run(Measure.STRESS, 1) { hints += it.guidance }
            fail("expected SessionIssue for mostly noisy session")
        } catch (e: SessionIssue) {
            assertTrue(e.display.contains("clean="))
        }
        assertTrue(hints.any { it.contains("Weak beat signal") || it.contains("tighten strap") })
        // 4) Strict IBI accuracy/range checks remain enforced.
        val badRange = samsungReport(1_000, 1, 250 to 0, 2100 to 0, 800 to -1, 810 to 0)
        assertEquals(listOf(null, null, null, 810), SamsungMeasurements.intervals(badRange))
    }

    @Test fun ecgEntryReportsRealTraceClosesTrackerAndReturnsOnlyFullWindow() = runBlocking {
        var now = 0L
        var closed = false
        val updates = mutableListOf<Progress>()
        val record = MeasurementSession({ type -> flow {
            assertEquals(HealthTrackers.ECG_ON_DEMAND, type)
            try {
                repeat(15_000) { i ->
                    now = i * 2L
                    emit(ecgPoint(i))
                }
            } finally { closed = true }
        } }, { now }, { 10_000L }).run(Measure.ECG, 1) { updates += it }
        assertTrue(closed)
        assertEquals(10_000L, record.startMs); assertEquals(40_000L, record.endMs)
        assertEquals("samsung", record.source); assertNotNull(record.payloadBase64)
        assertEquals(30_000, java.util.Base64.getDecoder().decode(record.payloadBase64).size)
        assertTrue(updates.size in 2..242)
        assertTrue(updates.filter { it.fraction == 0f }.all { it.ecgSamplesMv.isEmpty() })
        assertTrue(updates.any { it.remaining in 1..28 && it.ecgSamplesMv.size == 1000 })
    }

    @Test fun incompleteStoppedOrStaleEcgNeverReturnsARecord() = runBlocking {
        for (case in listOf("short", "stall", "stale", "gap", "late", "no contact")) {
            var now = 0L
            var closed = false
            val session = MeasurementSession({ flow {
                try {
                    repeat(if (case == "short") 250 else 15000) { i ->
                        now = i * 2L
                        if (case == "gap" && i in 1250..1259) return@repeat
                        val point = ecgPoint(i)
                        if (case == "stall" && i == 250) {
                            while (true) { now += 125L; yield() }
                        }
                        if (case == "late" && i == 1250) now += 30_001L
                        emit(when (case) {
                            "stale" -> point.copy(timestampMs = point.timestampMs - 10_000L)
                            "no contact" -> point.copy(values = point.values.toMutableList().also {
                                if (i % 10 == 0) it[2] = SensorValue(intValue = 5)
                            })
                            else -> point
                        })
                    }
                } finally { closed = true }
            } }, { now }, { 10_000L }, { yield() })
            try { session.run(Measure.ECG, 1) {}; fail("Accepted $case") }
            catch (e: SessionIssue) { assertTrue("$case: ${e.display}", e.display.contains("retry", true)) }
            assertTrue("Did not close $case", closed)
        }
    }

    @Test fun ecgUnavailableWarmupThenGenuineShorterWindowReportsOnlyRetainedDuration() = runBlocking {
        var now = 0L
        var registrations = 0
        var closes = 0
        val updates = mutableListOf<Progress>()
        val session = MeasurementSession({ flow {
            registrations++
            try {
                // 3 s of synthetic, unusable startup packets followed by exactly 27 s of genuine-format points.
                // Every sample has a raw slot; the reported voltages during startup are unusable.
                repeat(15_000) { i ->
                    now = i * 2L
                    val p = ecgPoint(i)
                    emit(if (i >= 1500) p else p.copy(values = p.values.toMutableList().also {
                        it[0] = SensorValue(floatValue = -9999f); it[1] = SensorValue(intValue = 72)
                    }))
                    if (i % 50 == 0) yield()
                }
            } finally { closes++ }
        } }, { now }, { 10_000L }, { yield() })
        val record = session.run(Measure.ECG, 1) { progress ->
            if (now < 4_998L) {
                assertEquals(0f, progress.fraction, 0f); assertTrue(progress.ecgSamplesMv.isEmpty())
                assertNull(progress.ecgBpm)
            }
            updates += progress
        }
        assertEquals(1, registrations); assertEquals(1, closes)
        // Only the genuine 27 s candidate after startup is eligible.
        assertTrue(record.startMs in 13_000L..15_000L)
        assertEquals(0L, (record.startMs - 13_000L) % 2L)
        assertEquals(record.startMs + 25_000L, record.endMs)
        assertEquals(25.0, record.values.getValue("durationSec"), 0.0)
        assertEquals(500.0, record.values.getValue("sampleRateHz"), 0.0)
        val stored = java.util.Base64.getDecoder().decode(record.payloadBase64)
        assertEquals(25_000, stored.size)
        val measured = (1500 until 15_000).map { i ->
            EcgTrace.Point(10_000L + 2L*i, ecgPoint(i).values[0].floatValue!!.toDouble(), true)
        }
        val expected = requireNotNull(EcgTrace.processNative25(measured, 500))
        assertEquals(expected.startMs, record.startMs)
        assertArrayEquals(expected.littleEndianMicrovolts, stored)
        assertTrue(updates.any { it.fraction > 0f && it.ecgSamplesMv.isNotEmpty() })
    }

    @Test fun sustainedInvalidEcgVoltageGetsNoCountdownNoWaveformAndNoRecord() = runBlocking {
        var now = 0L
        var closed = false
        val session = MeasurementSession({ flow {
            try {
                repeat(15_001) { i ->
                    now = i * 2L
                    val p = ecgPoint(i)
                    emit(p.copy(values = p.values.toMutableList().also { it[0] = SensorValue(floatValue = -9999f) }))
                    if (i % 50 == 0) yield()
                }
            } finally { closed = true }
        } }, { now }, { 10_000L }, { yield() })
        try {
            session.run(Measure.ECG, 1) { p ->
                assertEquals(0f, p.fraction, 0f); assertTrue(p.ecgSamplesMv.isEmpty()); assertNull(p.ecgBpm)
            }
            fail("Persistent startup values became a recording")
        } catch (e: SessionIssue) {
            assertTrue("Unexpected immediate failure: ${e.display}", now > 0L)
            assertTrue(e.display.isNotBlank())
        }
        assertTrue(closed)
        assertTrue("Registration ran past the active window", now <= 30_000L)
    }

    @Test fun delayedProcessingOfLastAdmittedPacketIsNotExtraRecordingTime() = runBlocking {
        var now = 0L
        var closed = false
        val watchdogReady = CompletableDeferred<Unit>()
        val wake = CompletableDeferred<Unit>()
        val session = MeasurementSession({ flow {
            watchdogReady.await() // establish registration timing before the first packet
            try {
                for (first in 0 until 15_000 step 10) {
                    // Bursty delivery of already-admitted callbacks; measurement times remain at 500 Hz.
                    now = if (first == 14_990) 30_001L else (first / 50) * 100L + 85L
                    if (first == 14_990) { wake.complete(Unit); yield() } // watchdog runs first
                    repeat(10) { offset -> emit(ecgPoint(first + offset)) }
                }
            } finally { closed = true }
        } }, { now }, { 10_000L }, {
            watchdogReady.complete(Unit)
            if (!wake.isCompleted) wake.await() else yield()
        })
        val record = session.run(Measure.ECG, 1) {}
        assertTrue(closed)
        assertEquals(10_000L, record.startMs); assertEquals(40_000L, record.endMs)
        assertEquals(30.0, record.values.getValue("durationSec"), 0.0)
        assertEquals(500.0, record.values.getValue("sampleRateHz"), 0.0)
        assertEquals(30_000, java.util.Base64.getDecoder().decode(record.payloadBase64).size)
    }

    @Test fun permissionFailureOrCancellationCannotSalvageAnOtherwiseUsableShorterWindow() = runBlocking {
        for (permissionFailure in listOf(true, false)) {
            var now = 0L
            var closed = false
            val eligible = CompletableDeferred<Unit>()
            val session = MeasurementSession({ flow {
                try {
                    repeat(13_500) { i -> now = 2L * i; emit(ecgPoint(i)) }
                    eligible.complete(Unit)
                    if (permissionFailure) throw HealthClientException(
                        HealthFailure.PERMISSION_DENIED, "permission revoked")
                    awaitCancellation()
                } finally { closed = true }
            } }, { now }, { 10_000L }, { yield() })
            if (permissionFailure) {
                try { session.run(Measure.ECG, 1) {}; fail("Permission failure exported a fallback") }
                catch (e: HealthClientException) {
                    assertEquals(HealthFailure.PERMISSION_DENIED, e.reason)
                }
            } else {
                val job = launch { session.run(Measure.ECG, 1) {}; fail("Cancelled ECG exported a fallback") }
                eligible.await(); job.cancelAndJoin()
            }
            assertTrue(closed)
        }
    }

    @Test fun cancelledEcgReleasesTheSensorWithoutSaving() = runBlocking {
        var closed = false
        val started = CompletableDeferred<Unit>()
        val job = launch {
            MeasurementSession({ flow<SensorSample> {
                try { started.complete(Unit); awaitCancellation() } finally { closed = true }
            } }, { 0L }, { 10_000L }).run(Measure.ECG, 1) {}
            fail("Cancelled ECG returned a record")
        }
        started.await(); job.cancelAndJoin()
        assertTrue(closed)
    }
}
