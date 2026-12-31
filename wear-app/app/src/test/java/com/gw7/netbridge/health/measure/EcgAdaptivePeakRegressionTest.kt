package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.sync.HealthWire
import java.security.MessageDigest
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic detector fixtures only; no captured user signal or PDF. */
class EcgAdaptivePeakRegressionTest {
    private val origin = 1_000_000L
    private val fs = 500

    private fun points(startup: Boolean): List<EcgTrace.Point> = List(15_000) { i ->
        val t = i/500.0
        val q = (t % 1.0 - .65)/.024
        // Short, independently invented electrode excursions: a global
        // amplitude threshold can mask the later genuine narrow .45mV pulses.
        val artifact = if (startup) 2.6 * (exp(-((t-.30)/.08).pow(2)) -
            .9*exp(-((t-1.05)/.08).pow(2))) else 0.0
        val mv = 180.0 + .45*exp(-q*q) + artifact + .15*sin(2*PI*.11*t) + .06*sin(2*PI*50*t)
        EcgTrace.Point(origin + 2L*i, mv, true)
    }

    private fun uv(result: EcgTrace.Result, i: Int): Int {
        val bytes = result.littleEndianMicrovolts
        return ((bytes[2*i].toInt() and 255) or (bytes[2*i+1].toInt() shl 8)).toShort().toInt()
    }
    private fun sha(result: EcgTrace.Result): String =
        MessageDigest.getInstance("SHA-256").digest(result.littleEndianMicrovolts)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun verifyCalibratedTrace(result: EcgTrace.Result, expectedRate: Int, expectedDuration: Int) {
        assertEquals(expectedRate, result.sampleRateHz)
        assertEquals(expectedDuration, result.durationSec)
        assertEquals(expectedRate*expectedDuration*2, result.littleEndianMicrovolts.size)
        HealthWire.validate(result.record("samsung"))
        val start = (result.startMs - origin)/1000.0
        // Exclude the synthetic startup artifact and output edge from this
        // measurement. Peaks remain aligned, calibrated, and not normalized.
        for (sec in 4..28) {
            val actualSec = sec+.65
            if (actualSec-start !in .4..(result.durationSec-.4)) continue
            val center = ((actualSec-start)*expectedRate).roundToInt()
            val area = center-expectedRate/20..center+expectedRate/20
            val peak = area.maxByOrNull { uv(result,it) }!!
            val flank = (center-expectedRate/4..center-expectedRate/6) +
                (center+expectedRate/6..center+expectedRate/4)
            val height = uv(result,peak)-flank.map { uv(result,it) }.average()
            assertTrue("real pulse shifted", abs(peak-center) <= 2)
            assertTrue("real calibrated .45mV pulse was rescaled: $height uV", height in 330.0..570.0)
        }
    }

    @Test fun localizedThresholdRetainsActualNarrowPulsesAfterBriefLargeStartupArtifact() {
        val observed = points(startup = true)
        val gates = mutableListOf<String>()
        val native = requireNotNull(EcgTrace.processFull(observed, fs,
            diagnostic = { name,_,_ -> gates.add(name) })) { "native quality rejected: $gates" }
        assertEquals(origin, native.startMs)
        verifyCalibratedTrace(native,500,30)
        assertTrue(native.peakCount >= 25)
        // Native waveform retains startup areas rather than inventing clean
        // data; a numeric rate can be withheld if evidence is compromised.
        native.bpm?.let { assertEquals("no double or half rate",60.0,it,1.0) }

        val fallback = requireNotNull(EcgTrace.processQualifiedFallback(observed.take(14_000), fs,
            diagnostic = { name,_,_ -> gates.add(name) })) { "qualified 28s input rejected: $gates" }
        assertEquals(origin+3000L, fallback.startMs)
        verifyCalibratedTrace(fallback,250,25)
        assertEquals(60.0,requireNotNull(fallback.bpm),1.0)
        assertEquals(points(startup = true), observed) // actual input is untouched
    }

    @Test fun alreadyAcceptedCleanControlRemainsByteIdenticalToTest41() {
        val observed = points(startup = false)
        val native = requireNotNull(EcgTrace.processFull(observed,fs))
        val fallback = requireNotNull(EcgTrace.processQualifiedFallback(observed.take(14_000),fs))
        // Exact hashes from invoking the compiled Test41 DSP on this synthetic
        // fixture before any Test42 source changes. Adaptive detection must not
        // alter the existing acceptable signal or its numeric rate.
        assertEquals("5ea6017fab351d8ffa59abc3635491c2922cb6434e3b245e42f9bc53103dcbb2",sha(native))
        assertEquals("efba58a7ce9e2a323d93a334196fbcfe5cbc4949d7e3932b2340bfd39c795219",sha(fallback))
        assertEquals(30,native.peakCount); assertEquals(25,fallback.peakCount)
        assertEquals(60.0,requireNotNull(native.bpm),.05)
        assertEquals(60.0,requireNotNull(fallback.bpm),.05)
    }

    @Test fun localRawSupportOnlyRecoversActualMultiSamplePulseOnElectrodeTrend() {
        for (hz in listOf(250,500)) for (sign in listOf(-1.0,1.0)) {
            val filtered = DoubleArray(25*hz) { i ->
                val t=i.toDouble()/hz
                sign*.35*exp(-((t%1-.5)/.024).pow(2))
            }
            // Each beat has a real excursion on a locally linear baseline of
            // +/-4mV/s; remote flank comparison alone loses all these beats.
            val background = DoubleArray(filtered.size) { i ->
                val t = i.toDouble()/hz
                180.0+4*min(t%4,4-t%4)+.02*sin(2*PI*50*t)
            }
            val measured = DoubleArray(filtered.size) { i -> background[i]+filtered[i] }
            val before = filtered.copyOf()
            val beforeMeasured = measured.copyOf()
            val result = requireNotNull(EcgPulseEvidence.assess(filtered,hz,measured=measured))
            assertEquals(25,result.deflectionCount)
            assertEquals(60.0,requireNotNull(result.bpm),.1)
            assertArrayEquals(before,filtered,0.0)
            assertArrayEquals(beforeMeasured,measured,0.0)

            // Neither the actual local trend nor artificial one-sample
            // impulses can supply the captured multipoint deflections.
            assertNull(EcgPulseEvidence.assess(filtered,hz,measured=background))
            val spikes = background.copyOf()
            for (k in 0 until 25) spikes[k*hz+hz/2] += sign*.35
            assertNull(EcgPulseEvidence.assess(filtered,hz,measured=spikes))
        }
    }

    @Test fun independentlyBroaderSlowerSecondaryWaveDoesNotCreateExtraPulseRate() {
        for (hz in listOf(250,500)) for (sign in listOf(-1.0,1.0)) {
            val observed = DoubleArray(25*hz) { i ->
                val t=i.toDouble()/hz%1
                sign*(.45*exp(-((t-.34)/.024).pow(2)) + .27*exp(-((t-.56)/.075).pow(2)))
            }
            // Test41 rejected these 50 genuine deflections solely because
            // their R-to-secondary gaps were <250ms. The slower secondary
            // shape must not be mistaken for another pulse; keeping it in
            // original adjacency as a barrier may honestly withhold BPM.
            val before = observed.copyOf()
            val result = requireNotNull(EcgPulseEvidence.assess(observed,hz,measured=observed))
            assertTrue("secondary double-trigger", result.deflectionCount in 25..26)
            assertNull("secondary groups must not create false RR bridges", result.bpm)
            assertArrayEquals(before,observed,0.0)
        }
    }
}

