package com.gw7.netbridge.health.measure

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
        c.add(sample(100,10),0);c.add(sample(5_000,60,0),4000)
        c.add(sample(1_000,200).copy(trackerType="unknown"),50)
        c.add(sample(1_500,130),500);c.add(sample(1_500,130),500)
        c.add(sample(12_000,70),11_000);c.add(sample(22_000,74),21_000)
        val (start,values)=c.finish(22_000)
        assertEquals(1500L,start);assertEquals(74.0,values["bpm"]!!,.001)
        assertThrows(SessionIssue::class.java) { c.finish(30_000) }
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
            c.add(sample(10000+offset,60,-10),0)
            assertNull(c.lockElapsed)
            for (n in 0L..20L) c.add(sample(10000+offset+n*1000,72),n*1000)
            assertEquals(72,c.liveBpm)
            assertEquals(72.0,c.finish(30000).second.getValue("bpm"),0.0)
        }
        val batch = sample(1000,70).copy(values=listOf(70,850,1,5,850,0,870).map { SensorValue(intValue=it) })
        assertEquals(listOf(850),SamsungMeasurements.intervals(batch))
        assertEquals(listOf(45,45,45),listOf(Measure.OXYGEN,Measure.BODY,Measure.MFBIA).map { it.seconds })
    }
    @Test fun samsungBatchesCanEndBefore55SecondsWithCleanMeasuredCoverage() {
        for (kind in listOf(Measure.VARIABILITY, Measure.STRESS)) {
            val c = SpotCollector(kind, 10_000)
            fun report(time: Long, accuracy: Int) = SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, time,
                (listOf(60,0,1,5) + List(5) { listOf(1000,accuracy) }.flatten()).map { SensorValue(intValue=it) },
                com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG)
            c.add(report(10_000,500),0)
            c.add(report(10_500,-1),500)
            assertNull(c.lockElapsed)
            for (n in 0..11) c.add(report(11_000L+n*4950L,0),1000L+n*4950L)
            assertEquals(1000L,c.lockElapsed)
            assertEquals(60,c.beatCount)
            assertEquals(0.0,c.finish(71_000).second.getValue("rmssdMs"),0.0)
            assertThrows(SessionIssue::class.java) { c.finish(80_000) }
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
    @Test fun finishesHeartOnlyAfterThreeSamplesAndTenSecondsWithContact() {
        val c = SpotCollector(Measure.HEART, 1000)
        c.add(sample(1000, 72), 0)
        c.add(sample(10999, 74), 9999)
        assertFalse(c.heartReady)
        c.add(sample(11000, 73), 10000)
        assertTrue(c.heartReady)
        assertEquals(73.0, c.finish(11000).second.getValue("bpm"), 0.0)
        c.add(sample(11001, 0, 0), 10001)
        assertFalse(c.heartReady)
    }

    @Test fun noContactTimesOutAndClosesRegistration() = runBlocking {
        var time=0L;var closed=false
        val session=MeasurementSession({flow<SensorSample>{try { awaitCancellation() } finally { closed=true }}},
            {time},{1_000},{time+=it;yield()})
        try { session.run(Measure.HEART,1){};fail("should time out") } catch(_:SessionIssue) {}
        assertTrue(closed);assertEquals(20_000L,time)
    }
    @Test fun cancelStopsSourceAndProducesNoRecord() = runBlocking {
        var closed=false; var completed=false
        val registered=CompletableDeferred<Unit>()
        val session=MeasurementSession({ flow<SensorSample>{ try { registered.complete(Unit);awaitCancellation() }
            finally { closed=true } } },{0L},{1_000},{awaitCancellation()})
        val job=launch {session.run(Measure.VARIABILITY,1){};completed=true}
        registered.await();job.cancelAndJoin();assertTrue(closed);assertFalse(completed)
    }
}
