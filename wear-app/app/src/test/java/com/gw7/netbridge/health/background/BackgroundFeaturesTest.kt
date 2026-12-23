package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorValue
import org.junit.Assert.*
import org.junit.Test

class BackgroundFeaturesTest {
    @Test fun dutyCycleNeverCatchesUpMissedCaptures() {
        val d=DutyCycle(180_000,720_000)
        assertEquals(180_000L,d.remainingActive(0))
        assertEquals(1L,d.remainingActive(179_999))
        assertEquals(0L,d.remainingActive(180_000))
        assertEquals(720_000L,d.toNextActive(180_000))
        assertEquals(1L,d.toNextActive(899_999))
        assertEquals(180_000L,d.remainingActive(900_000))
        assertEquals(717_500L,d.toNextActive(900_000L*100+182_500))
    }
    @Test fun localScheduleHandlesMidnightAndHalfOpenEnd() {
        val s=HealthSettings(overnight=true,scheduleStartHour=22,scheduleEndHour=6)
        assertTrue(s.insideSchedule(22)); assertTrue(s.insideSchedule(0)); assertFalse(s.insideSchedule(6))
        assertFalse(HealthSettings().insideSchedule(0))
        assertTrue(runCatching { s.copy(restMinutes=0) }.isFailure)
    }
    @Test fun fiveMinuteGroupingDoesNotStretchAcrossUnobservedTime() {
        val r=passiveRecords(listOf(PassivePoint("a","steps",2000,4000,3.0),PassivePoint("b","steps",5000,8000,7.0),
            PassivePoint("c","steps",290_000,350_000,6.0),PassivePoint("d","steps",351_000,352_000,14.0,true)))
        assertEquals(2,r.size)
        assertEquals(10.0,r[0].values.getValue("steps"),0.0)
        assertEquals(2_000L,r[0].startMs); assertEquals(8_000L,r[0].endMs)
        assertEquals(290_000L,r[1].startMs); assertEquals(350_000L,r[1].endMs)
    }
    private fun i(v:Int)=SensorValue(intValue=v)
    private fun f(v:Float)=SensorValue(floatValue=v)
    @Test fun boundedWindowReportsOnlyWhatWasActuallyObserved() {
        val w=OvernightWindow(0,false,true)
        w.add(SensorSample("HEART_RATE_CONTINUOUS",1000,listOf(i(60),i(0),i(1),i(0))))
        w.add(SensorSample("HEART_RATE_CONTINUOUS",32_000,listOf(i(66),i(0),i(1),i(0))))
        w.add(SensorSample("HEART_RATE_CONTINUOUS",300_000,listOf(i(160),i(0),i(1),i(0)))) // next bin
        for(t in 1..25) w.add(SensorSample("HEART_BEAT_CONTINUOUS",t*1000L,listOf(i(0),i(0),i(1),i(1),i(if(t%2==0) 1020 else 980),i(0))))
        w.add(SensorSample("ACCELEROMETER_CONTINUOUS",29_000,listOf(f(0f),f(0f),f(9f))))
        w.add(SensorSample("ACCELEROMETER_CONTINUOUS",30_000,listOf(f(0f),f(0f),f(11f))))
        w.add(SensorSample("SPO2_ON_DEMAND",31_000,listOf(i(0),i(95))))
        val r=w.records().single()
        assertEquals(1000L,r.startMs); assertEquals(32_000L,r.endMs)
        assertEquals(setOf("hrMinBpm","hrMedianBpm","sdnnMs","rmssdMs","motionVariance"),r.values.keys)
        assertEquals(63.0,r.values.getValue("hrMedianBpm"),0.0)
        assertEquals(40.0,r.values.getValue("rmssdMs"),0.01)
        assertEquals(2.0,r.values.getValue("motionVariance"),0.01)
    }
    @Test fun noContactAndOffWristNeverProduceValues() {
        val w=OvernightWindow(0,false,false)
        w.add(SensorSample("HEART_RATE_CONTINUOUS",12,listOf(i(66),i(0),i(0),i(0))))
        w.add(SensorSample("SKIN_TEMPERATURE_CONTINUOUS",14,listOf(f(34f),f(23f),i(-1))))
        w.add(SensorSample("PPG_CONTINUOUS",15,listOf(i(1),i(0),i(2),i(0),i(3),i(0))))
        assertTrue(w.records().isEmpty())
    }
}
