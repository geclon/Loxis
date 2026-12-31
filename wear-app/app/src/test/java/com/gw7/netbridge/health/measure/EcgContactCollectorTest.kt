package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.exp

/** Typed synthetic fixtures only. A real-device session still has to confirm the transport. */
internal fun ecgPoint(i: Int, packet: Int = 10, sharedTime: Boolean = true): SensorSample {
    val first = i % packet == 0
    val t = i % 400
    val mv = (0.04 * kotlin.math.sin(i * 0.012) + exp(-Math.pow((t - 150) / 6.0, 2.0))).toFloat()
    return SensorSample(HealthTrackers.ECG_ON_DEMAND, 10_000L + 2L * (if (sharedTime) i - i % packet else i),
        listOf(SensorValue(floatValue = mv), SensorValue(intValue = -1), SensorValue(intValue = if (first) 0 else -1),
            SensorValue(intValue = if (first) (254 + i / packet) % 256 else -1),
            SensorValue(floatValue = if (first) 3f else -1f), SensorValue(floatValue = if (first) -3f else -1f)),
        SensorSource.SAMSUNG)
}

class EcgContactCollectorTest {
    private fun SensorSample.slot(index: Int, value: SensorValue) =
        copy(values = values.toMutableList().also { it[index] = value })

    @Test fun onlyIntactPacketsAreAcceptedBeforeFlattening() {
        for (size in listOf(5, 10)) for (shared in listOf(false, true)) {
            val packet = List(size) { ecgPoint(it, size, shared) }
            EcgContactCollector.checkPacket(packet)
            for (bad in listOf(packet.drop(1), packet.dropLast(1),
                packet.toMutableList().also { it[2] = it[2].slot(3, SensorValue(intValue = 123)) },
                packet.toMutableList().also { it[2] = it[2].copy(timestampMs = it.first().timestampMs - 2) },
                packet.toMutableList().also { it[0] = it[0].slot(2, SensorValue(intValue = -1)) }))
                assertThrows(SessionIssue::class.java) { EcgContactCollector.checkPacket(bad) }
        }
    }

    @Test fun exactContactQualifiedWindowPreservesRealVoltageAndUsesNoProvisionalCountdown() {
        for (packet in listOf(5, 10)) for (shared in listOf(false, true)) {
            val c = EcgContactCollector()
            repeat(999) { c.add(ecgPoint(it, packet, shared)) }
            assertEquals(0f, c.progress().fraction, 0f)
            assertTrue(c.progress().ecgSamplesMv.isEmpty())
            c.add(ecgPoint(999, packet, shared))
            assertEquals(28, c.progress().remaining)
            assertNull(c.progress().ecgBpm)
            assertEquals(ecgPoint(999, packet, shared).values[0].floatValue!!, c.progress().ecgSamplesMv.last(), 0f)
            for (i in 1000 until 14_999) c.add(ecgPoint(i, packet, shared))
            assertNull(c.result())
            c.add(ecgPoint(14_999, packet, shared))
            assertNull(c.issue)
            assertEquals(1000, c.progress().ecgSamplesMv.size)
            val result = requireNotNull(c.result())
            assertEquals(10_000L, result.startMs)
            assertEquals(30_000, result.littleEndianMicrovolts.size)
        }
    }

    @Test fun lossesClippingUnknownSourcesAndBadTimingFailPermanently() {
        for (fault in listOf<(SensorSample) -> SensorSample>(
            { it.copy(source = SensorSource.WEAR) }, { it.copy(trackerType = "other") },
            { it.copy(timestampMs = it.timestampMs - 20L) }, { it.copy(timestampMs = it.timestampMs + 4L) },
            { it.slot(0, SensorValue(floatValue = Float.NaN)) }, { it.slot(0, SensorValue(floatValue = 3f)) },
            { it.slot(2, SensorValue(intValue = 5)) }, { it.slot(2, SensorValue()) },
            { it.slot(3, SensorValue(intValue = 254)) }, { it.slot(4, SensorValue(floatValue = -30f)) }
        )) {
            val c = EcgContactCollector()
            repeat(1_250) { c.add(ecgPoint(it)) }
            c.add(fault(ecgPoint(1250)))
            for (i in 1251 until 15_000) c.add(ecgPoint(i))
            assertNotNull(c.issue); assertNull(c.result()); assertTrue(c.progress().ecgSamplesMv.isEmpty())
        }
    }

    /** Feed an actual callback boundary through the same shape check as the production reader. */
    private fun EcgContactCollector.packet(first: Int,
        change: (Int, SensorSample) -> SensorSample = { _, point -> point }) {
        val samples = List(10) { j -> change(j, ecgPoint(first + j)) }
        EcgContactCollector.checkPacket(samples)
        samples.forEach { add(it) }
    }

    @Test fun badStartPacketsNeverLockAndRecoveryRetainsExactlyTheNewWindow() {
        val c = EcgContactCollector()
        fun waiting() {
            assertNull(c.issue)
            assertFalse(c.locked)
            assertEquals(0, c.count)
            assertEquals(0f, c.progress().fraction, 0f)
            assertTrue(c.progress().ecgSamplesMv.isEmpty())
            assertNull(c.progress().ecgBpm)
            assertNull(c.result())
        }
        // Test fixtures, not observed watch values. The raw slot is deliberately populated:
        // it must never substitute for an unavailable calibrated mV value.
        var i = 0
        for (voltage in listOf(-9999f, Float.NaN, Float.POSITIVE_INFINITY, 200f, -3f)) {
            repeat(4) { c.packet(i); i += 10 }
            c.packet(i) { j, p ->
                if (j == 4) p.slot(0, SensorValue(floatValue = voltage)).slot(1, SensorValue(intValue = 123)) else p
            }
            i += 10
            waiting()
        }
        // An unavailable calibrated channel may also arrive with unusable limits on the header.
        c.packet(i) { j, p ->
            val unavailable = p.slot(0, SensorValue(floatValue = -9999f)).slot(1, SensorValue(intValue = 137))
            if (j == 0) unavailable.slot(4, SensorValue(floatValue = 0f)).slot(5, SensorValue(floatValue = 0f)) else unavailable
        }
        i += 10
        waiting()
        c.packet(i) { j, p -> if (j == 0) p.slot(2, SensorValue(intValue = 5)) else p }
        i += 10
        waiting()
        // Frozen warm-up voltage is not electrode lock and must not seed a later recording.
        repeat(100) { c.packet(i) { _, p -> p.slot(0, SensorValue(floatValue = 0f)) }; i += 10 }
        waiting()

        val cleanFirst = i
        repeat(99) { c.packet(i); i += 10 }
        assertFalse(c.locked); assertEquals(990, c.count)
        c.packet(i); i += 10
        assertTrue(c.locked); assertEquals(28, c.progress().remaining)
        repeat(1399) { c.packet(i); i += 10 }
        assertEquals(14990, c.count); assertNull(c.result())
        c.packet(i)
        val result = requireNotNull(c.result())
        val firstMs = 10_000L + cleanFirst * 2L
        assertEquals(firstMs, result.startMs)
        assertEquals(30, result.durationSec)
        assertEquals(500, result.sampleRateHz)
        val actualWindow = List(15_000) { n ->
            // Oracle uses explicit per-position times/values and never runs the packet collector.
            EcgTrace.Point(firstMs + n * 2L, ecgPoint(cleanFirst + n).values[0].floatValue!!.toDouble(), true)
        }
        val expected = requireNotNull(EcgTrace.processFull(actualWindow, 500))
        assertArrayEquals(expected.littleEndianMicrovolts, result.littleEndianMicrovolts)
    }

    @Test fun missingPacketAndLostContactBreakProvisionalContinuity() {
        for (missingPacket in listOf(false, true)) {
            val c = EcgContactCollector()
            for (i in 0 until 900 step 10) c.packet(i)
            if (!missingPacket) c.packet(900) { j, p -> if (j == 0) p.slot(2, SensorValue(intValue = 5)) else p }
            // If packet 900 was lost, both the timestamp and the modular sequence skip it.
            for (i in 910 until 1110 step 10) c.packet(i)
            assertNull(c.issue)
            assertTrue("provisional points from before the break leaked: ${c.count}", c.count in 1..200)
            assertFalse(c.locked)
            assertEquals(0f, c.progress().fraction, 0f)
            assertTrue(c.progress().ecgSamplesMv.isEmpty())
            assertNull(c.result())
        }
    }

    @Test fun unsupportedVoltageTypeCannotBeRescuedByARawInteger() {
        val c = EcgContactCollector()
        val row = ecgPoint(0).slot(0, SensorValue(intValue = 1)).slot(1, SensorValue(intValue = 72))
        // A mis-typed schema, unlike a known Float carrying an unusable value, fails closed.
        try {
            val batch = listOf(row) + (1 until 10).map { ecgPoint(it) }
            EcgContactCollector.checkPacket(batch)
            batch.forEach { c.add(it) }
            assertNotNull(c.issue)
        } catch (_: SessionIssue) { /* a structural failure may be rejected at the callback boundary */ }
        assertFalse(c.locked)
        assertNull(c.result())
    }

    @Test fun mixedFiveTenFivePacketLengthsPreserveSequenceWrapAndNativeVoltageOrder() {
        val c = EcgContactCollector()
        var first = 0
        var packetNumber = 0
        while (first < 15_000) {
            // Cycle 5, 10, 5 (20 positions) with modular 254, 255, 0 sequence at startup.
            val size = listOf(5, 10, 5)[packetNumber % 3]
            val sharedTime = packetNumber % 2 == 0
            val seq = (254 + packetNumber) % 256
            val samples = List(size) { j ->
                val p = ecgPoint(first + j).copy(timestampMs = 10_000L + 2L * (if (sharedTime) first else first + j))
                p.slot(2, SensorValue(intValue = if (j == 0) 0 else -1))
                    .slot(3, SensorValue(intValue = if (j == 0 || j % 2 == 0) seq else -1))
                    .slot(4, SensorValue(floatValue = if (j == 0) 3f else -1f))
                    .slot(5, SensorValue(floatValue = if (j == 0) -3f else -1f))
            }
            EcgContactCollector.checkPacket(samples)
            samples.forEach { c.add(it) }
            first += size
            packetNumber++
        }
        assertNull(c.issue)
        assertEquals(15_000, c.count)
        val out = requireNotNull(c.result())
        val expected = requireNotNull(EcgTrace.processFull(List(15_000) { i ->
            EcgTrace.Point(10_000L + 2L * i, ecgPoint(i).values[0].floatValue!!.toDouble(), true)
        }))
        assertEquals(10_000L, out.startMs)
        assertEquals(500, out.sampleRateHz)
        assertArrayEquals(expected.littleEndianMicrovolts, out.littleEndianMicrovolts)
    }

    @Test fun boundedSharedStampJitterPreserves500HzButDoesNotAuthorizeMissingTime() {
        val c = EcgContactCollector()
        for (first in 0 until 15_000 step 10) {
            val jitter = if (first == 0) 0L else listOf(4L, -2L, 0L, -4L)[(first / 10) % 4]
            c.packet(first) { _, p -> p.copy(timestampMs = p.timestampMs + jitter) }
        }
        val result = requireNotNull(c.result())
        assertEquals(10_000L, result.startMs); assertEquals(500, result.sampleRateHz)
        assertEquals(30_000, result.littleEndianMicrovolts.size)

        // A bounded delayed/catch-up callback may be legitimate; a 121ms gap or rollback is not.
        for ((shared, shift) in listOf(true to 101L, true to -21L, false to 4L)) {
            val broken = EcgContactCollector()
            for (first in 0 until 1200 step 10) broken.packet(first)
            val batch = List(10) { j -> ecgPoint(1200 + j, sharedTime = shared).let { p ->
                p.copy(timestampMs = p.timestampMs + shift)
            } }
            EcgContactCollector.checkPacket(batch)
            batch.forEach { broken.add(it) }
            assertNotNull("shared=$shared shift=$shift", broken.issue)
            assertNull(broken.result()); assertNull(broken.finishAvailable())
        }
    }

    @Test fun minusOneIsARealCalibratedVoltageInTheVoltageSlot() {
        val c = EcgContactCollector()
        for (i in 0 until 1000 step 10) c.packet(i)
        c.packet(1000) { j, p -> if (j == 9) p.slot(0, SensorValue(floatValue = -1f)) else p }
        assertNull(c.issue)
        assertTrue(c.locked)
        assertEquals(-1f, c.progress().ecgSamplesMv.last(), 0f)
    }

    @Test fun fallbackRequiresAll12500SamplesAndNeverRescuesAPostLockFault() {
        val c = EcgContactCollector()
        repeat(12_499) { i -> c.add(ecgPoint(i)) }
        assertNull(c.result())
        assertNull(c.finishAvailable())
        c.add(ecgPoint(12_499))
        assertNull(c.result())
        val fallback = requireNotNull(c.finishAvailable())
        assertEquals(25, fallback.durationSec)
        assertEquals(500, fallback.sampleRateHz)
        assertEquals(10_000L, fallback.startMs) // exact measured 25 s, no invented settling trim
        assertEquals(25_000, fallback.littleEndianMicrovolts.size)
        c.packet(12_500) { j, p -> if (j == 7) p.slot(0, SensorValue(floatValue = -9999f)) else p }
        assertNotNull(c.issue)
        assertNull(c.result())
        assertNull(c.finishAvailable())
    }

    @Test fun aShortFallbackChecksTheWholeCandidateForPoorSignal() {
        // Whole-candidate flat-range guard must not hide an early or ending three-second flat segment.
        for (flat in listOf(1000 until 2600, 12_400 until 14_000)) {
            val c = EcgContactCollector()
            repeat(14_000) { i -> ecgPoint(i).let { p ->
                c.add(if (i in flat) p.slot(0, SensorValue(floatValue = 0f)) else p)
            } }
            assertNull(c.finishAvailable())
        }
    }

    @Test fun rejectedFullTraceCannotBeDowngradedToAValidLookingShorterTrace() {
        val c = EcgContactCollector()
        // Good contact and initial dynamic range. A later flat-line section trips native DSP.
        repeat(15_000) { i ->
            val p = ecgPoint(i)
            c.add(if (i in 6000 until 9000) p.slot(0, SensorValue(floatValue = 0f)) else p)
        }
        assertNull(c.result())
        assertNull(c.finishAvailable())
    }
}
