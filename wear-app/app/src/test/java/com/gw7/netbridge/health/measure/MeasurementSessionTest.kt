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
    @Test fun breathingCompletesWithoutRegisteringASensor() = runBlocking {
        var time=0L
        val kinds=mutableSetOf<String>()
        val record=MeasurementSession({error("cannot open a sensor")},{time},{5_000},{time+=it})
            .run(Measure.BREATHING,3){ kinds+=it.guidance }
        assertEquals(5_000L,record.startMs);assertEquals(185_000L,record.endMs)
        assertEquals(180.0,record.values["durationSec"]!!,0.0);assertEquals(2,kinds.size)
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
