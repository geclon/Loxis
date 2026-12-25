package com.gw7.netbridge.health.measure

import kotlin.math.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class WellnessSignalTest {
    @Test fun variabilityUsesSampleDeviationAndSuccessivePairs() {
        val v=Intervals.analyze(List(60){ if (it%2==0) 950 else 1050 })!!
        assertEquals(sqrt(150_000.0/59),v.sdnnMs,.00001)
        assertEquals(100.0,v.rmssdMs,.00001)
    }
    @Test fun outlierAndMissingSamplesDoNotBridgeDifferences() {
        val v=Intervals.analyze(List(30){950} + listOf(null,1990) + List(30){1050})!!
        assertEquals(0.0,v.rmssdMs,.00001)
        assertNull(Intervals.analyze(List(10){1000}))
        // Clean 32-beat sub-window after a long noisy start is now recovered.
        val recovered = Intervals.analyze(List(40){null} + List(32){1000})!!
        assertEquals(0.0, recovered.rmssdMs, .00001)
        // Too few clean beats (<24) or alternating nulls (<60% clean) must still return null.
        assertNull(Intervals.analyze(List(40){null} + List(23){1000}))
        assertNull(Intervals.analyze(List(30){ if (it % 2 == 0) 1000 else null }))
    }
    @Test fun watch7OpticalSessionWithBriefAccuracyBlipsStillComputesHrv() {
        // ~60 s at ~75 bpm with 2 brief 2-3 s optical blips (~75% clean coverage, >=30 s good IBIs)
        val clean1 = List(18) { if (it % 2 == 0) 790 else 810 }
        val blip1 = List(3) { null }
        val clean2 = List(18) { if (it % 2 == 0) 795 else 805 }
        val blip2 = List(3) { null }
        val clean3 = List(18) { if (it % 2 == 0) 785 else 815 }
        val summary = Intervals.analyze(clean1 + blip1 + clean2 + blip2 + clean3)
        assertNotNull(summary)
        assertTrue(summary!!.rmssdMs > 0.0 && summary.sdnnMs > 0.0)
    }
    @Test fun cleanSubWindowSurvivesLongNoisyBurstsAtStartAndEnd() {
        // 18 s noisy start + 30 clean beats (~24 s) + 15 s noisy end: whole list < 60% clean,
        // but sub-window satisfies >=24 beats, >=60% clean, >=20 s, >=12 pairs.
        val noisyStart = List(18) { null }
        val clean = List(30) { if (it % 2 == 0) 790 else 810 }
        val noisyEnd = List(15) { null }
        val summary = Intervals.analyze(noisyStart + clean + noisyEnd)
        assertNotNull(summary)
        assertEquals(20.0, summary!!.rmssdMs, 0.01)
        // Genuinely poor capture (< 24 clean beats) must still return null.
        assertNull(Intervals.analyze(noisyStart + List(20) { 800 } + noisyEnd))
    }
    @Test fun segmentedWatch7CaptureWithBriefOpticalDipRecoversHonestlyWithoutBridgingGaps() {
        // Two 20-beat clean segments separated by a 16-beat optical hiccup (< 24 in any single segment,
        // 40 clean beats / 38 honest pairs total, >= 45% clean ratio across active span).
        val seg1 = List(20) { if (it % 2 == 0) 790 else 810 }
        val blip = List(16) { null }
        val seg2 = List(20) { if (it % 2 == 0) 800 else 820 }
        val summary = Intervals.analyze(seg1 + blip + seg2)
        assertNotNull(summary)
        // Differences are strictly +/-20 ms within each segment, never bridged across null.
        assertEquals(20.0, summary!!.rmssdMs, 0.01)
        // Too few honest pairs (< 16) when fragmented every 2 beats must still return null.
        val fragmented = List(12) { listOf(800, 810, null, null) }.flatten()
        assertNull(Intervals.analyze(fragmented))
    }
    private fun trace(inverted:Boolean=false,mains:Boolean=true):List<EcgTrace.Point> = List(16_000) { i ->
        val t=i/500.0
        val pulse=exp(-((t%1.0-.5)/.024).pow(2))
        val interference=if(mains) .15*sin(2*PI*50*t)+.15*sin(2*PI*60*t) else 0.0
        EcgTrace.Point(i*2L,1.0+.10*sin(2*PI*.3*t)+(if(inverted) -pulse else pulse)+interference,true)
    }
    @Test fun syntheticTraceRetainsThirtySecondsAndPolarity() {
        for (invert in listOf(false,true)) {
            val result=EcgTrace.process(trace(invert),500)!!
            assertEquals(15_000,result.littleEndianMicrovolts.size)
            assertEquals(2_000L,result.startMs)
            assertTrue(result.peakCount in 29..31)
            val bb=ByteBuffer.wrap(result.littleEndianMicrovolts).order(ByteOrder.LITTLE_ENDIAN)
            assertTrue(if(invert) bb.getShort(250)<-750 else bb.getShort(250)>750)
        }
    }
    @Test fun dcOffsetsAreRemovedBeforeResidualValidation() {
        for (offset in listOf(-40.0,40.0)) {
            val result = EcgTrace.process(trace().map { it.copy(mv = it.mv + offset) },500)
            assertNotNull(result)
            assertEquals(15000,result!!.littleEndianMicrovolts.size)
        }
    }
    @Test fun mainsSuppressedWithoutShiftingPeakTime() {
        fun floats(noisy:Boolean):List<Double> {
            val b=ByteBuffer.wrap(EcgTrace.process(trace(mains=noisy),500)!!.littleEndianMicrovolts).order(ByteOrder.LITTLE_ENDIAN)
            return List(b.remaining()/2){b.short.toDouble()}
        }
        val clean=floats(false);val noisy=floats(true)
        val inner=250 until clean.size-250
        assertTrue(sqrt(inner.sumOf { (clean[it]-noisy[it]).pow(2) }/inner.count())<10)
        assertEquals(125,(100..150).maxByOrNull{noisy[it]}!!)
    }
    @Test fun invalidTracesNotExported() {
        val points=trace().toMutableList()
        val p=points[5000]
        for (bad in listOf(p.copy(timeMs=p.timeMs+5),p.copy(contact=false),p.copy(mv=Double.NaN),p.copy(mv=200.0))) {
            points[5000]=bad;assertNull(EcgTrace.process(points,500))
        }
        assertNull(EcgTrace.process(points.drop(1),500))
        assertNull(EcgTrace.process(points,333))
        assertNull(EcgTrace.process(List(8_000){EcgTrace.Point(4L*it,.1,true)},250))
    }
    @Test fun ecgContactCarriesAcrossBatchesAndSequenceWrap() {
        fun sample(index: Int, lead: Int, seq: Int) = com.gw7.netbridge.health.ipc.SensorSample(
            com.gw7.netbridge.health.ipc.HealthTrackers.ECG_ON_DEMAND,index*2L,
            listOf(com.gw7.netbridge.health.ipc.SensorValue(floatValue=sin(2*PI*index/500).toFloat()),
                com.gw7.netbridge.health.ipc.SensorValue(intValue=0),com.gw7.netbridge.health.ipc.SensorValue(intValue=lead),
                com.gw7.netbridge.health.ipc.SensorValue(intValue=seq)))
        val good = EcgContactCollector()
        val gap = EcgContactCollector()
        for (index in 0 until 13_500) {
            val point = sample(index,if(index%10==0) 0 else -1,(250+index/10)%256)
            good.add(point)
            if(index !in 7000..7009) gap.add(point)
        }
        assertEquals(12500,good.result()!!.littleEndianMicrovolts.size)
        assertEquals(2000L,good.result()!!.startMs)
        assertNull(gap.result())
        val packet = EcgContactCollector()
        for (i in 0 until 15_000) {
            if (i in 7000..7009) continue
            val first = i % 10 == 0
            val point = sample(i, if (first) 0 else -1, if (first) i/10%256 else -1)
            val sentinel = com.gw7.netbridge.health.ipc.SensorValue(floatValue = -1f)
            packet.add(point.copy(timestampMs = i/10*20L, values = point.values + listOf(sentinel, sentinel)))
        }
        assertNotNull(packet.result())
        packet.add(sample(15_000,5,0))
        assertNull(packet.result())
        val unknown = EcgContactCollector()
        for (index in 0 until 13_500) unknown.add(sample(index,-1,0))
        assertNull(unknown.result())
    }
    @Test fun cadenceSuppressesResetsAndGaps() {
        val c=RunCadence()
        assertNull(c.add(100,1_000));assertNull(c.add(110,5_000))
        assertEquals(120.0,c.add(120,11_000)!!,0.0)
        assertNull(c.add(2,12_000));assertNull(c.add(2,12_000))
        assertNull(c.add(202,160_000))
    }
}
