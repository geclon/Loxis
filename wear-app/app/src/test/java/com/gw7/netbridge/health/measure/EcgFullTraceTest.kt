package com.gw7.netbridge.health.measure

import kotlin.math.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class EcgFullTraceTest {
    private fun fullTrace(magnitude: Double = 1.0, noisy: Boolean = false, skipBeat: Int = -1): List<EcgTrace.Point> =
        List(15_000) { i ->
            val t = i / 500.0
            val pulse = if (t.toInt() == skipBeat) 0.0 else magnitude * exp(-((t % 1.0 - .5) / .024).pow(2))
            val interference = if (noisy) .15 * sin(2 * PI * 50 * t) + .15 * sin(2 * PI * 60 * t) else 0.0
            EcgTrace.Point(1234L + 2 * i, 40.0 + pulse + interference, true)
        }

    @Test fun nativeTracePreservesMeasuredUnitsPolarityAndFullDuration() {
        fun samples(result: EcgTrace.Result): IntArray {
            val bytes = ByteBuffer.wrap(result.littleEndianMicrovolts).order(ByteOrder.LITTLE_ENDIAN)
            return IntArray(bytes.remaining() / 2) { bytes.short.toInt() }
        }
        val clean = EcgTrace.processFull(fullTrace())!!
        assertEquals(1234L, clean.startMs)
        assertEquals(30, clean.durationSec)
        assertEquals(500, clean.sampleRateHz)
        assertEquals(30_000, clean.littleEndianMicrovolts.size)
        assertEquals(30, clean.peakCount)
        assertEquals(60.0, clean.bpm!!, .02)
        val x = samples(clean)
        val halfInverted = samples(EcgTrace.processFull(fullTrace(magnitude = -.5))!!)
        for (i in x.indices) assertTrue(abs(2 * halfInverted[i] + x[i]) <= 1)
        for (k in 0 until 30) {
            val apex = k * 500 + 250
            assertTrue(x[apex] in 950..1050) // 1 mV input, without autoscaling or shifting its peak.
            assertTrue(x[apex] > x[apex - 1] && x[apex] > x[apex + 1])
        }

        val noisy = samples(EcgTrace.processFull(fullTrace(noisy = true))!!)
        for (hz in listOf(50, 60)) {
            val interior = 500 until noisy.size - 500
            val amplitudeUv = 2 * abs(interior.sumOf { noisy[it] * sin(2 * PI * hz * it / 500) }) / interior.count()
            assertTrue("Residual interference at " + hz + " Hz: " + amplitudeUv, amplitudeUv < 4)
        }
    }

    @Test fun nativeTraceRejectsGapsEvenAtLargeTimestampsAndNeverPads() {
        val origin = (1L shl 54) + 1
        val valid = fullTrace().mapIndexed { i, p -> p.copy(timeMs = origin + i * 2L) }
        assertNotNull(EcgTrace.processFull(valid))
        assertNull(EcgTrace.processFull(valid.drop(1)))
        assertNull(EcgTrace.processFull(valid + valid.last()))
        assertNull(EcgTrace.processFull(valid, inputHz = 250))
        val i = 7459
        val p = valid[i]
        for (bad in listOf(p.copy(timeMs = p.timeMs + 1), p.copy(timeMs = p.timeMs - 2),
            p.copy(contact = false), p.copy(mv = Double.NaN), p.copy(mv = Double.POSITIVE_INFINITY))) {
            val modified = valid.toMutableList().also { it[i] = bad }
            assertNull(EcgTrace.processFull(modified))
        }
    }

    @Test fun nativeTraceRejectsFlatSectionsExtremeSpikesAndInterference() {
        val valid = fullTrace()
        assertNull(EcgTrace.processFull(valid.map { it.copy(mv = .0005) }))
        assertNull(EcgTrace.processFull(valid.mapIndexed { i, p -> if (i in 6000 until 9000) p.copy(mv = 40.0) else p }))
        assertNull(EcgTrace.processFull(valid.mapIndexed { i, p -> if (i == 300) p.copy(mv = 240.0) else p }))
        for (hz in listOf(50, 60, 100)) {
            assertNull(EcgTrace.processFull(valid.mapIndexed { i, p -> p.copy(mv = sin(2 * PI * hz * i / 500)) }))
        }
    }

    @Test fun missedLongIntervalDoesNotEraseSupportedRateAndBroadSineIsRejected() {
        val missing = requireNotNull(EcgTrace.processFull(fullTrace(skipBeat = 11)))
        assertEquals(29, missing.peakCount)
        assertEquals(60.0, requireNotNull(missing.bpm), .02)
        // A broad sine alone has no usable ECG-like morphology and must not be saved.
        assertNull(EcgTrace.processFull(fullTrace().mapIndexed { i, p -> p.copy(mv = sin(2 * PI * i / 500)) }))
    }
}
