package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthWire
import java.security.MessageDigest
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Fully synthetic window-selection fixtures; no captured waveform or patient identifiers. */
class EcgWindowScopedDriftRegressionTest {
    private val hz = 500
    private val origin = 1_000_000L
    private val required = 12_500

    private fun pulse(i: Int, amp: Double = .85): Double {
        val x = (i/500.0 % 1.0 - .65)/.024
        return amp*exp(-x*x)
    }
    private fun transition(count: Int, at: Double): List<EcgTrace.Point> = List(count) { i ->
        val t = i/500.0
        val baseline = -8.0 + 16.0*t/(count/500.0)
        // Imagined soft 2.8mV electrode transition over 100ms, not a
        // reconstruction of any private diagnostic waveform.
        val ramp = 2.8*((t-at)/.1).coerceIn(0.0,1.0)
        EcgTrace.Point(origin+i*2L,146.0+baseline+ramp+pulse(i),true)
    }
    private fun median(values: List<Double>): Double {
        val s=values.sorted()
        return (s[(s.size-1)/2]+s[s.size/2])/2.0
    }

    private fun verifySelectedWindow(points: List<EcgTrace.Point>, result: EcgTrace.Result) {
        assertEquals(25,result.durationSec)
        assertEquals(500,result.sampleRateHz)
        assertEquals(25_000,result.littleEndianMicrovolts.size)
        assertTrue((result.startMs-points.first().timeMs) % 2L == 0L)
        val first = ((result.startMs-points.first().timeMs)/2L).toInt()
        assertTrue(first >= 0 && first+required <= points.size)
        val selected = points.subList(first,first+required)
        val comparison = requireNotNull(EcgTrace.processNative25(selected,hz))
        assertEquals(selected.first().timeMs, result.startMs)
        assertArrayEquals("must use exactly the selected contiguous500Hz observations",
            comparison.littleEndianMicrovolts,result.littleEndianMicrovolts)
        assertTrue(comparison.bpm == result.bpm)
        val record = result.record("samsung")
        HealthWire.validate(record)
        assertEquals(result.startMs+25_000L,record.endMs)
        assertEquals("actual last sample timestamp",record.endMs-2L,selected.last().timeMs)
    }

    @Test fun earlySoftTransitionIsNoLongerMistakenForArtifactInRetainedWindow() {
        for (count in listOf(14_420,14_640)) {
            val observed = transition(count,.2)
            val maxJump = observed.zipWithNext { a,b -> abs(a.mv-b.mv) }.max()
            assertTrue(maxJump < .15)
            // Independent Test43 compiled RED used these synthetic counts:
            // full-buffer driftStepMv about2.14 (>1), exact .5s source slice
            // accepted60 BPM. Do not broaden detector/filters to save it.
            assertNotNull(EcgTrace.processNative25(observed.subList(250,250+required),hz))
            val failure = mutableListOf<String>()
            val result = requireNotNull(EcgTrace.processNative25(observed,hz) { gate,_,_ -> failure.add(gate) }) {
                "eligible synthetic crop lost: $failure"
            }
            assertTrue("chosen source window must exclude early transition",result.startMs >= origin+500L)
            assertEquals(60.0,requireNotNull(result.bpm),1.0)
            verifySelectedWindow(observed,result)
            assertEquals(transition(count,.2),observed)
        }
    }

    @Test fun theSameSoftTransitionInsideEveryPossibleWindowStillFailsQuality() {
        for (count in listOf(14_420,14_640)) {
            val observed = transition(count,10.0)
            assertTrue(observed.zipWithNext { a,b -> abs(a.mv-b.mv) }.max() < .15)
            val failure = mutableListOf<String>()
            assertNull(EcgTrace.processNative25(observed,hz) { gate,_,_ -> failure.add(gate) })
            assertTrue("same transition now lies inside every candidate: $failure",
                failure.contains("native25.driftStepMv") || failure.contains("native25.driftSlopeMv"))
        }
    }

    @Test fun collectorOnlyExposesDriftWhenAllRetainedWindowsFail() {
        fun collector(at: Double): EcgContactCollector {
            val c = EcgContactCollector() // presentation category works even with diagnostics disabled
            transition(14_420, at).forEachIndexed { i, point ->
                val fixture = ecgPoint(i)
                val values = fixture.values.take(4).toMutableList()
                values[0] = SensorValue(floatValue = point.mv.toFloat())
                c.add(fixture.copy(values = values))
            }
            assertTrue(c.locked)
            assertEquals(14_420, c.count)
            return c
        }

        val retainedDrift = collector(10.0)
        assertNull(retainedDrift.finishAvailable(atKnownPacketBoundary = true))
        assertTrue(retainedDrift.finalSignalRejected)
        assertTrue(retainedDrift.finalSignalDriftRejected)

        val discardedDrift = collector(.2)
        assertNotNull(discardedDrift.finishAvailable(atKnownPacketBoundary = true))
        assertFalse(discardedDrift.finalSignalRejected)
        assertFalse(discardedDrift.finalSignalDriftRejected)
    }

    @Test fun maskedLocalArtifactRemainsInvalidWhenCandidateGlobalSpanIsBelowFiveMilliVolts() {
        val count = 14_450
        val clean = List(count) { i ->
            val t = i/500.0
            EcgTrace.Point(origin+i*2L,146.0-5.5+11.0*t/(count/500.0)+pulse(i,.18),true)
        }
        assertNotNull(EcgTrace.processNative25(clean,hz))
        val center = 24*hz // after every candidate start and before every candidate end
        val corrupted = clean.mapIndexed { i,p ->
            val disturbance = when (i) {
                center-1,center+1 -> -3.7
                center -> -7.4
                else -> 0.0
            }
            p.copy(mv = p.mv+disturbance)
        }
        assertTrue("no hard adjacent jump can stand in for the local artifact gate",
            corrupted.zipWithNext { a,b -> abs(a.mv-b.mv) }.max() < 4.0)
        val wholeMedian = median(corrupted.map { it.mv })
        assertTrue(corrupted.any { abs(it.mv-wholeMedian)>5.0 })
        val slack=count-required
        val starts=(0..slack step hz/2).toSet()+listOf(slack,min(2*hz,slack-hz/2))
        for (first in starts) {
            assertTrue(center in first until first+required)
            val window = corrupted.subList(first,first+required)
            val localMedian = median(window.map { it.mv })
            assertTrue("synthetic masked impulse should evade candidate global clipping gate",
                window.all { abs(it.mv-localMedian)<=5.0 })
        }
        val failure=mutableListOf<String>()
        assertNull(EcgTrace.processNative25(corrupted,hz) { gate,_,_ -> failure.add(gate) })
        assertTrue("actual local excursion must be checked in retained window: $failure",
            failure.contains("native25.clippingLocalAbsMv"))
    }

    @Test fun discardedEdgesNeverHideHardIntegrityClipOrThreeSecondFlatFailures() {
        val clean=transition(14_640,.2)
        val faults=listOf<(EcgTrace.Point)->EcgTrace.Point>(
            { it.copy(contact=false) },
            { it.copy(mv=Double.NaN) },
            { it.copy(mv=-9999.0) },
            { it.copy(timeMs=it.timeMs+1) },
            { it.copy(mv=it.mv+6.0) },
            // Whole-buffer >4mV adjacent guard is still active on large baseline displacement.
            { it.copy(mv=it.mv+4.5) }
        )
        for (fault in faults) {
            val corrupt=clean.toMutableList().also { it[15]=fault(it[15]) }
            assertNull("hard integrity failure outside otherwise eligible crop",EcgTrace.processNative25(corrupt,hz))
        }
        val flat=clean.mapIndexed { i,p -> if (i<1500) p.copy(mv=clean[1500].mv) else p }
        assertNull("even a discardable flat3s interval is not valid capture",EcgTrace.processNative25(flat,hz))
        val noise=clean.mapIndexed { i,p -> p.copy(mv=146.0+.18*sin(2*PI*i/500.0)) }
        assertNull("noise-only trace cannot be saved by window search",EcgTrace.processNative25(noise,hz))
    }

    @Test fun actualHardwareRailAfterLockRemainsTerminalDespiteEnoughPointsForLaterCrop() {
        val points=transition(14_640,.2)
        val collector=EcgContactCollector()
        for (ordinal in 0..500) {
            val first=ordinal*10
            val batch=List(10) { j ->
                val i=first+j
                val voltage=if (i==5000) 150f else points[i].mv.toFloat()
                SensorSample(HealthTrackers.ECG_ON_DEMAND,points[first].timeMs,
                    listOf(SensorValue(floatValue=voltage),SensorValue(intValue=-1),
                        SensorValue(intValue=if(j==0) 0 else -1),
                        SensorValue(intValue=if(j==0) ordinal%256 else -1),
                        SensorValue(floatValue=if(j==0) 150f else -1f),
                        SensorValue(floatValue=if(j==0) 130f else -1f)),
                    SensorSource.SAMSUNG)
            }
            EcgContactCollector.checkPacket(batch)
            batch.forEach(collector::add)
            if (first==1000) assertTrue(collector.locked)
        }
        assertNotNull(collector.issue)
        assertEquals(EcgDiagCause.RAILS,collector.lastDiagCause)
        assertNull(collector.finishAvailable(atKnownPacketBoundary=true))
    }

    @Test fun nativeThirtySecondControlRemainsByteIdenticalAndCannotUseShortSearch() {
        val stable=List(15_000) { i ->
            val x=(i%500-250)/12.0
            EcgTrace.Point(origin+i*2L,180.0+.7*exp(-x*x),true)
        }
        val full=requireNotNull(EcgTrace.processFull(stable,hz))
        val hash=MessageDigest.getInstance("SHA-256").digest(full.littleEndianMicrovolts)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
        assertEquals("5e0e24899534a8aeba75c92e2a86f3be063eb9403487ebaa4289ed5f28b50c78",hash)
        assertEquals(30,full.durationSec)
        assertEquals(60.0,requireNotNull(full.bpm),.02)
        assertNull("full capture cannot be rescued by selecting25s",EcgTrace.processNative25(stable,hz))
    }
}

