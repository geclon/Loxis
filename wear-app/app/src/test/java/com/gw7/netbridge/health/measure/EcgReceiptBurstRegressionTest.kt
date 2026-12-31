package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic callback scheduling; no actual patient waveform or wall-clock values. */
class EcgReceiptBurstRegressionTest {
    private val origin = 1_000_000L
    private val waveform = List(15_000) { i ->
        (146.0 + exp(-((i % 500 / 500.0 - .5) / .024).pow(2))).toFloat()
    }
    private fun packet(first: Int, ordinal: Int, size: Int = 10, stamp: Long = 2L * first,
                       seq: Int = (254 + ordinal) % 256, shared: Boolean = true,
                       signal: List<Float> = waveform): List<SensorSample> =
        List(size) { j ->
            SensorSample(HealthTrackers.ECG_ON_DEMAND, origin + stamp + if (shared) 0 else 2L*j,
                listOf(SensorValue(floatValue = signal[first+j]), SensorValue(intValue = -1),
                    SensorValue(intValue = if (j == 0) 0 else -1),
                    SensorValue(intValue = if (j == 0) seq else -1)), SensorSource.SAMSUNG)
        }
    private fun EcgContactCollector.feed(samples: List<SensorSample>) {
        EcgContactCollector.checkPacket(samples)
        samples.forEach(::add)
    }
    private fun expectedPoints(n: Int) = waveform.take(n).mapIndexed { i, value ->
        EcgTrace.Point(origin + 2L*i, value.toDouble(), true)
    }

    private fun burstStamp(ordinal: Int, nominal: Long, previous: Long, sameMs: Boolean): Long {
        // Deliberate repeated scheduling stall followed by queued, contiguous callbacks.
        // A 78 ms pause was observed in diagnostics; each synthetic catch-up is independently generated.
        return if (ordinal % 70 == 1) previous + 78 else max(nominal, previous + if (sameMs && ordinal != 0) 0 else 1)
    }

    private fun collectWithBursts(n: Int, mixed: Boolean, signal: List<Float> = waveform, sameMs: Boolean = false): EcgContactCollector {
        val c = EcgContactCollector()
        var first = 0
        var ordinal = 0
        var previous = -1L
        var longest = 0L
        var coincident = 0
        while (first < n) {
            val size = if (mixed && ordinal % 3 != 1) 5 else 10
            val stamp = burstStamp(ordinal, 2L*first, previous, sameMs)
            if (stamp == previous) coincident++
            longest = max(longest, stamp - previous)
            c.feed(packet(first, ordinal, size, stamp, signal = signal))
            assertNull("callback burst interrupted contiguous packet $ordinal", c.issue)
            first += size
            ordinal++
            previous = stamp
            assertEquals("callback delay changed real sample count", first, c.count)
        }
        assertEquals(78L, longest)
        if (sameMs) assertTrue("fixture must include same-ms catch-up", coincident > 0) else assertEquals(0, coincident)
        assertTrue(c.locked)
        return c
    }

    @Test fun repeatedSeventyEightMillisecondPausesAndCatchUpDoNotDiscardNativeRecording() {
        val ideal = requireNotNull(EcgTrace.processFull(expectedPoints(15_000)))
        for (sameMs in listOf(false, true)) {
            val collector = collectWithBursts(15_000, mixed = false, sameMs = sameMs)
            val result = requireNotNull(collector.result())
            assertEquals(origin, result.startMs)
            assertEquals(30, result.durationSec)
            assertEquals(500, result.sampleRateHz)
            assertEquals(30_000, result.littleEndianMicrovolts.size)
            assertArrayEquals(ideal.littleEndianMicrovolts, result.littleEndianMicrovolts)
            assertTrue(ideal.bpm == result.bpm)
        }
    }

    @Test fun mixedFiveAndTenPointBurstsRetainAnExactQualifiedFallback() {
        val collector = collectWithBursts(13_500, mixed = true)
        assertNull(collector.result())
        val result = requireNotNull(collector.finishAvailable(atKnownPacketBoundary = true))
        val ideal = requireNotNull(EcgTrace.processNative25(expectedPoints(13_500), 500))
        assertEquals(ideal.startMs, result.startMs)
        assertEquals(25, result.durationSec)
        assertEquals(500, result.sampleRateHz)
        assertEquals(25_000, result.littleEndianMicrovolts.size)
        assertArrayEquals(ideal.littleEndianMicrovolts, result.littleEndianMicrovolts)
    }

    @Test fun temporaryAllowanceMustRecoverAndCannotBecomePersistentClockShift() {
        for (direction in listOf(-1L, 1L)) {
            val c = EcgContactCollector()
            repeat(120) { i -> c.feed(packet(i * 10, i)) }
            assertTrue(c.locked)
            // Increasing phase in <=5ms local increments; never return to baseline.
            // A one-second engineering allowance is not permission for a sustained
            // rate or wall-clock shift to be relabeled as genuine 500 Hz samples.
            for (j in 1..70) {
                if (c.issue != null) break
                val k = 119 + j
                c.feed(packet(k*10, k, stamp = k*20L + direction*5L*j))
            }
            assertNotNull("persistent timing excursion accepted", c.issue)
            assertEquals(EcgDiagCause.TIMING, c.lastDiagCause)
            assertNull(c.result())
            assertNull(c.finishAvailable(true))
        }
    }

    @Test fun unresolvedReceiptBurstAtEndCannotAuthorizeFullOrFallbackExport() {
        for (n in listOf(13_500, 15_000)) {
            val c = EcgContactCollector()
            val last = n/10 - 1
            for (k in 0 until last) c.feed(packet(k*10, k))
            assertTrue(c.locked)
            // Legal transient pause but no subsequent packet proves phase recovery.
            c.feed(packet(last*10, last, stamp = last*20L + 58))
            assertNull(c.issue)
            assertEquals(n, c.count)
            assertNull(c.result())
            assertNull("open timing burst cannot save", c.finishAvailable(true))
        }
    }

    @Test fun sameClockToleranceNeverAuthorizesMissingDuplicateOrReorderedPacket() {
        val start = 13_500
        val ordinal = start / 10
        for (wrong in listOf(ordinal + 1, ordinal - 1, ordinal - 2)) {
            val c = EcgContactCollector()
            repeat(ordinal) { i -> c.feed(packet(i * 10, i)) }
            assertTrue(c.locked)
            assertNotNull(c.finishAvailable())
            // Same legitimate 78 ms delay, but sequence is wrong. A previous clean prefix
            // cannot be exported after an actual interruption, even as fallback.
            c.feed(packet(start, ordinal, stamp = start*2L + 58, seq = (254 + wrong) % 256))
            assertNotNull(c.issue)
            assertEquals(EcgDiagCause.SEQUENCE, c.lastDiagCause)
            assertNull(c.result())
            assertNull(c.finishAvailable(true))
        }
    }

    @Test fun longPauseBackwardClockAndWrongIndividualSampleTimingRemainTerminal() {
        val start = 13_500
        val ordinal = start / 10
        for ((shared, shift) in listOf(true to 101L, true to 2_000L, true to -25L, false to 4L)) {
            val c = EcgContactCollector()
            repeat(ordinal) { i -> c.feed(packet(i * 10, i)) }
            assertTrue(c.locked)
            assertNotNull(c.finishAvailable())
            c.feed(packet(start, ordinal, stamp = start*2L + shift, shared = shared))
            assertNotNull("malformed clock accepted: shared=$shared shift=$shift", c.issue)
            assertEquals(EcgDiagCause.TIMING, c.lastDiagCause)
            assertNull(c.result())
            assertNull(c.finishAvailable(true))
        }
    }

    @Test fun transportAllowanceDoesNotRelaxContactHardwareRailsOrQuality() {
        val ordinal = 13_500 / 10
        for (contact in listOf(false, true)) {
            val c = EcgContactCollector()
            repeat(ordinal) { i -> c.feed(packet(i * 10, i)) }
            assertNotNull(c.finishAvailable())
            val fault = packet(13_500, ordinal, stamp = 27_058).mapIndexed { i, p ->
                if (!contact) {
                    if (i == 0) p.copy(values = p.values.toMutableList().also { it[2] = SensorValue(intValue = 5) })
                    else p
                } else {
                    // Valid hardware range metadata, followed by a measured voltage exactly on its high rail.
                    val extras = if (i == 0) listOf(SensorValue(floatValue = 147f), SensorValue(floatValue = 143f))
                        else listOf(SensorValue(floatValue = -1f), SensorValue(floatValue = -1f))
                    p.copy(values = p.values.toMutableList().also {
                        if (i == 0) it[0] = SensorValue(floatValue = 147f)
                        it.addAll(extras)
                    })
                }
            }
            c.feed(fault)
            assertNotNull(c.issue)
            assertEquals(if (contact) EcgDiagCause.RAILS else EcgDiagCause.LEAD_OFF, c.lastDiagCause)
            assertNull(c.finishAvailable(true))
        }
        val noise = List(waveform.size) { i -> (146.0 + .18*sin(2*PI*i/500.0)).toFloat() }
        val poor = collectWithBursts(13_500, mixed = true, signal = noise)
        assertNull(poor.finishAvailable(atKnownPacketBoundary = true))
        assertTrue(poor.finalSignalRejected)
    }
}

