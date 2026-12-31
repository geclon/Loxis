package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

/** Synthetic arrival clocks and waveforms: no real session timestamps or health values. */
class EcgSharedArrivalTimingTest {
    private val origin = 1_000_000L
    private val waveform = List(15_000) { i ->
        (146.0 + 0.03 * sin(i * .012) + exp(-((i % 400 - 150) / 6.0).pow(2))).toFloat()
    }

    private fun packet(first: Int, ordinal: Int, size: Int = 10, phaseMs: Long = 0,
                       sharedTime: Boolean = true, sequence: Int = (254 + ordinal) % 256): List<SensorSample> =
        List(size) { j ->
            val header = j == 0
            SensorSample(HealthTrackers.ECG_ON_DEMAND,
                origin + 2L * (first + if (sharedTime) 0 else j) + phaseMs,
                listOf(SensorValue(floatValue = waveform[first + j]), SensorValue(intValue = -1),
                    SensorValue(intValue = if (header) 0 else -1),
                    SensorValue(intValue = if (header) sequence else -1)),
                SensorSource.SAMSUNG)
        }

    private fun EcgContactCollector.feed(samples: List<SensorSample>) {
        EcgContactCollector.checkPacket(samples)
        samples.forEach(::add)
    }

    @Test fun realisticSharedArrivalJitterPreservesEveryMeasuredSampleOverThirtySeconds() {
        val c = EcgContactCollector()
        // Synthetic periodic scheduling jitter: arrivals remain increasing with gaps 9..25 ms,
        // but their absolute phase spans -21..+2 ms. It is not physical sample-clock jitter.
        val phase = longArrayOf(0, -5, -10, -15, -21, -16, -11, -6, -17, -12, -7, -3, 2, 0)
        for (k in 0 until 1500) {
            c.feed(packet(k * 10, k, phaseMs = phase[k % phase.size]))
            assertNull("interrupted at packet $k", c.issue)
            assertEquals("lost samples at packet $k", (k + 1) * 10, c.count)
            if (k == 399) {
                assertEquals(4000, c.count)
                assertTrue(c.locked)
                assertNull(c.result())
            }
        }
        val result = requireNotNull(c.result())
        val expected = requireNotNull(EcgTrace.processFull(waveform.mapIndexed { i, value ->
            EcgTrace.Point(origin + 2L * i, value.toDouble(), true)
        }))
        assertEquals(origin, result.startMs)
        assertEquals(500, result.sampleRateHz)
        assertEquals(30, result.durationSec)
        assertEquals(30_000, result.littleEndianMicrovolts.size)
        assertArrayEquals(expected.littleEndianMicrovolts, result.littleEndianMicrovolts)
        assertEquals(expected.peakCount, result.peakCount)
        assertTrue(expected.bpm == result.bpm)
    }

    @Test fun mixedFiveAndTenPointSharedPacketsPreserveNominalClockAndFallback() {
        val c = EcgContactCollector()
        val phase = longArrayOf(0, -6, -10, -6, -12, -16, -20, -16, -12, -8, -4, 0, 3, 0)
        var first = 0
        var k = 0
        while (first < 13_500) {
            val size = if (k % 3 == 1) 10 else 5
            c.feed(packet(first, k, size, phase[k % phase.size]))
            first += size
            k++
            assertNull(c.issue)
            assertEquals(first, c.count)
        }
        assertNull(c.result())
        val result = requireNotNull(c.finishAvailable(atKnownPacketBoundary = true))
        val expected = requireNotNull(EcgTrace.processNative25(waveform.take(13_500).mapIndexed { i, value ->
            EcgTrace.Point(origin + 2L * i, value.toDouble(), true)
        }, 500))
        assertEquals(expected.startMs, result.startMs)
        assertEquals(25_000, result.littleEndianMicrovolts.size)
        assertEquals(500, result.sampleRateHz)
        assertEquals(25, result.durationSec)
        assertArrayEquals(expected.littleEndianMicrovolts, result.littleEndianMicrovolts)
    }

    @Test fun jitterToleranceNeverAuthorizesMissingDuplicateOrReorderedSequences() {
        val first = 13_500
        val k = first / 10
        for (n in listOf(k + 1, k - 1, k - 2)) {
            val c = EcgContactCollector()
            for (p in 0 until k) c.feed(packet(p * 10, p))
            assertTrue(c.locked)
            assertNotNull(c.finishAvailable())
            // Correct wall phase alone cannot substitute for exact next modular packet number.
            c.feed(packet(first, k, phaseMs = 5, sequence = (254 + n) % 256))
            assertNotNull("wrong sequence accepted", c.issue)
            assertNull(c.result())
            assertNull(c.finishAvailable(true))
            assertEquals(0, c.count)
        }
    }

    @Test fun individuallySmallDelayCannotAccumulateUnboundedTimeDrift() {
        for (direction in listOf(-1L, 1L)) {
            val c = EcgContactCollector()
            for (p in 0 until 120) c.feed(packet(p * 10, p))
            assertTrue(c.locked)
            // Each neighboring pair remains within 5ms of its nominal 20ms cadence.
            // Total phase reaches ±35ms, then ±40ms: only the last exceeds
            // This fixture never catches up and must fail the bounded allowance.
            // The existing ±35ms acceptance remains a prerequisite.
            for (n in 1..7) {
                val k = 119 + n
                c.feed(packet(k * 10, k, phaseMs = 5 * direction * n))
                assertNull("bounded phase n=$n should pass", c.issue)
            }
            for (n in 8..70) {
                if (c.issue != null) break
                val k = 119 + n
                c.feed(packet(k * 10, k, phaseMs = 5 * direction * n))
            }
            assertNotNull("unbounded phase accepted", c.issue)
            assertNull(c.result())
            assertNull(c.finishAvailable())
        }
    }

    @Test fun slowReceiptClockDriftInEitherDirectionDoesNotRetimestampSamples() {
        val expected = requireNotNull(EcgTrace.processFull(waveform.mapIndexed { i, value ->
            EcgTrace.Point(origin + 2L * i, value.toDouble(), true)
        }))
        for (direction in listOf(-1L, 1L)) {
            val c = EcgContactCollector()
            for (k in 0 until 1500) {
                // 2ms per second of slow arrival-clock drift, not a change to the
                // measured sample spacing. No fabricated samples, warp or re-anchoring.
                val drift = direction * (20L * k * 2 / 1_000)
                val jitter = if (k % 2 == 0) 0L else 5L
                c.feed(packet(k * 10, k, phaseMs = drift + jitter))
                assertNull(c.issue)
            }
            val result = requireNotNull(c.result())
            assertEquals(origin, result.startMs)
            assertEquals(500, result.sampleRateHz)
            assertArrayEquals(expected.littleEndianMicrovolts, result.littleEndianMicrovolts)
        }
    }

    @Test fun captureWidePhaseGuardRejectsGradualButSustainedDrift() {
        for (direction in listOf(-1L, 1L)) {
            val c = EcgContactCollector()
            // 1ms per five packets = 1% wall-clock drift. Per-packet and rolling
            // phase remain safe, but the bounded capture-wide budget is exceeded.
            // Packet 330 crosses the normal global bound. The temporary allowance
            // must reject if this mismatch never recovers within a second.
            for (k in 0 until 330) {
                c.feed(packet(k * 10, k, phaseMs = direction * (k / 5)))
                assertNull("within capture-wide phase at packet $k", c.issue)
            }
            for (k in 330..390) {
                if (c.issue != null) break
                c.feed(packet(k * 10, k, phaseMs = direction * (k / 5)))
            }
            assertNotNull("unbounded capture-wide drift accepted", c.issue)
            assertNull(c.result())
            assertEquals(0, c.count)
        }
    }

    @Test fun partialSharedAndIndividualStampsInOnePacketAreNotAnAlternateClock() {
        val samples = packet(0, 0)
        val mixed = samples.toMutableList().also {
            it[9] = it[9].copy(timestampMs = origin + 18L)
        }
        assertThrows(SessionIssue::class.java) { EcgContactCollector.checkPacket(mixed) }

        val individual = packet(0, 0, sharedTime = false).toMutableList().also {
            it[1] = it[1].copy(timestampMs = origin)
        }
        assertThrows(SessionIssue::class.java) { EcgContactCollector.checkPacket(individual) }
    }

    @Test fun pointTimestampsAreStillStrictAndLargeSharedClockDiscontinuitiesFail() {
        val first = 13_500
        val k = first / 10
        for ((shared, shift) in listOf(false to 5L, true to -21L, true to 101L, true to 2_000L)) {
            val c = EcgContactCollector()
            for (p in 0 until k) c.feed(packet(p * 10, p))
            assertTrue(c.locked)
            assertNotNull(c.finishAvailable())
            c.feed(packet(first, k, phaseMs = shift, sharedTime = shared))
            assertNotNull("bad time accepted: shared=$shared, shift=$shift", c.issue)
            assertNull(c.result())
            assertNull(c.finishAvailable(true))
        }
    }
}

