package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.sync.HealthWire
import java.security.MessageDigest
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Independently synthesized pulses and slow electrode offset; no measured patient trace. */
class EcgSlowDriftRegressionTest {
    private val hz = 500
    private val origin = 1_000_000L

    private fun points(count: Int, amplitude: Double = .7, drift: Double = 0.0): List<EcgTrace.Point> =
        List(count) { i ->
            val t = i / 500.0
            // Cubic rise over eight seconds: +8/-12mV smooth electrode baseline,
            // bounded local slope; this is not an abrupt step or a voltage rail.
            val q = ((t - 3.0) / 8.0).coerceIn(0.0, 1.0)
            val x = (i % 500 - 250) / 12.0
            val mv = 180.0 + drift*q*q*(3.0-2.0*q) + amplitude * exp(-x*x)
            EcgTrace.Point(origin + 2L*i, mv, true)
        }

    private fun digest(result: EcgTrace.Result): String =
        MessageDigest.getInstance("SHA-256").digest(result.littleEndianMicrovolts)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun uv(result: EcgTrace.Result, i: Int): Int {
        val bytes = result.littleEndianMicrovolts
        return ((bytes[2*i].toInt() and 255) or (bytes[2*i+1].toInt() shl 8)).toShort().toInt()
    }

    private fun verifyCalibratedPeakHeights(reference: EcgTrace.Result, output: EcgTrace.Result) {
        assertEquals(reference.startMs, output.startMs)
        assertEquals(reference.sampleRateHz, output.sampleRateHz)
        assertEquals(reference.durationSec, output.durationSec)
        assertEquals(reference.peakCount, output.peakCount)
        assertEquals(60.0, requireNotNull(reference.bpm), .1)
        assertEquals(60.0, requireNotNull(output.bpm), .1)
        val fs = output.sampleRateHz
        val firstSec = (output.startMs - origin) / 1000.0
        val lastSec = firstSec + output.durationSec
        for (sec in 0..29) {
            val peakSec = sec + .5
            if (peakSec-firstSec < .4 || lastSec-peakSec < .4) continue
            val center = ((peakSec-firstSec)*fs).roundToInt()
            val neighborhood = center-fs/25 .. center+fs/25
            val stablePeak = neighborhood.maxByOrNull { uv(reference,it) }!!
            val movingPeak = neighborhood.maxByOrNull { uv(output,it) }!!
            assertTrue("peak moved to a different time", abs(stablePeak-movingPeak) <= 2)
            fun height(result: EcgTrace.Result, p: Int): Double {
                val flank = (center-fs/4..center-fs/6) + (center+fs/6..center+fs/4)
                return uv(result,p) - flank.map { uv(result,it) }.average()
            }
            val expected = height(reference, stablePeak)
            val measured = height(output, movingPeak)
            assertTrue("narrow deflection was lost", expected > 200.0 && measured > 200.0)
            assertEquals("slow DC drift must not rescale the measured deflection",
                expected, measured, max(35.0, .12*expected))
        }
    }

    @Test fun smoothDriftQualifiedFallbackUsesActualTwentySevenSecondsWithoutCalibrationLoss() {
        for (count in listOf(13_500, 14_000)) for (amplitude in listOf(.35, .7)) {
            val reference = requireNotNull(EcgTrace.processQualifiedFallback(points(count, amplitude), hz))
            for (drift in listOf(8.0,-12.0)) {
                val observed = points(count, amplitude, drift)
                // The prior Test40 accepted native quality but rejected the exact
                // qualified legacy path at centered amplitude 8..12mV (>5mV).
                val failures = mutableListOf<String>()
                val output = requireNotNull(EcgTrace.processQualifiedFallback(observed, hz,
                    diagnostic = { name, _, _ -> failures.add(name) })) {
                    "$count points, $drift mV smooth drift, $amplitude mV pulses: $failures"
                }
                assertTrue("successful recording emitted a failed gate", failures.isEmpty())
                assertEquals(origin + (count - 13500)*2L + 2000L, output.startMs)
                assertEquals(250, output.sampleRateHz)
                assertEquals(25, output.durationSec)
                assertEquals(12_500, output.littleEndianMicrovolts.size)
                verifyCalibratedPeakHeights(reference, output)
                // Local baseline classification must affect only accept/reject,
                // never fabricate new input samples or alter wire interpretation.
                assertEquals(points(count, amplitude, drift), observed)
                val record = output.record("samsung")
                HealthWire.validate(record)
                assertEquals(output.startMs + 25_000L, record.endMs)
            }
        }
    }

    @Test fun stableInputsRemainExactlyByteIdenticalToTest40Controls() {
        val stable = points(15_000)
        val native = requireNotNull(EcgTrace.processFull(stable, hz))
        val fallback = requireNotNull(EcgTrace.processQualifiedFallback(stable.take(13_500), hz))
        // SHA-256 fixtures measured by invoking the already-compiled Test40 DSP
        // over this independent synthetic signal, before Test41 production edits.
        assertEquals("5e0e24899534a8aeba75c92e2a86f3be063eb9403487ebaa4289ed5f28b50c78", digest(native))
        assertEquals("ba46dc01d63a7e693163229b7db10ef4c48cef92dc0fb3f317b6f91ce79e3c68", digest(fallback))
        assertEquals(30_000, native.littleEndianMicrovolts.size)
        assertEquals(12_500, fallback.littleEndianMicrovolts.size)
        assertEquals(60.0, requireNotNull(native.bpm), .02)
        assertEquals(60.0, requireNotNull(fallback.bpm), .02)
    }

    @Test fun nativeProcessingOfTheSameSmoothDriftRemainsByteIdentical() {
        val native = requireNotNull(EcgTrace.processFull(points(15_000, amplitude = .35, drift = 8.0), hz))
        assertEquals("62d0f793383decb3a0161973c42be7f6a75621f7659b865e8e4bc307dfff445a", digest(native))
        assertEquals(30, native.peakCount)
        assertEquals(60.0, requireNotNull(native.bpm), .02)
    }

    @Test fun directLegacyPathCannotUseQualifiedFallbackExceptionOrBypassMeasuredSamples() {
        val observed = points(13_500, amplitude = .35, drift = 8.0)
        val failures = mutableListOf<String>()
        assertNull(EcgTrace.process(observed, hz, retainedSeconds = 25,
            diagnostic = { name, _, _ -> failures.add(name) }))
        assertEquals(listOf("legacy250.clippingAbsMv"), failures)
        assertNull("not enough actual source points", EcgTrace.processQualifiedFallback(observed.dropLast(1), hz))
        val gap = observed.toMutableList().also { p -> p[3500] = p[3500].copy(timeMs = p[3500].timeMs+1) }
        assertNull("a missing sample cannot use the drift exception", EcgTrace.processQualifiedFallback(gap, hz))
    }
}

