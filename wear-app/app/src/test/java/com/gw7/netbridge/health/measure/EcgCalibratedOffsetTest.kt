package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthWire
import java.util.Base64
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Constructed voltages and UTC-independent timestamps only. No patient or vendor trace is embedded. */
class EcgCalibratedOffsetTest {
    private val t0 = 10_000L
    private val packetSizes = intArrayOf(5, 10, 5) // 20 points per cycle; seq wraps inside first cycle.

    // Quantize once, on a common dyadic grid. Addition of the chosen offsets is exactly
    // representable even as a 32-bit Float, so transfer gain and polarity need no guessed tolerance.
    private fun mv(i: Int, drift: Boolean = true): Float {
        val phase = (i % 500 - 250) / 12.0
        val pulse = exp(-phase * phase)
        val baseline = if (drift) .25 * sin(2 * PI * i / 5_000.0) else 0.0
        return (round(4096.0 * (pulse + baseline)) / 4096.0).toFloat()
    }

    // Exercise exactly the checked callback -> collector boundary, not a handcrafted DSP Point list.
    private fun feed(c: EcgContactCollector, initial: Int, end: Int, offset: Float,
                     gain: Float = 1f, drift: Boolean = true, withRails: Boolean = false,
                     change: (Int, SensorSample) -> SensorSample = { _, p -> p }) {
        // Callers subdivide only on full 20-sample cycles.
        require(initial % 20 == 0 && end % 20 == 0)
        var i = initial
        var k = initial / 20 * 3
        while (i < end) {
            val size = packetSizes[k % 3]
            val seq = (254 + k) % 256
            val pts = List(size) { j ->
                val header = j == 0
                val ms = t0 + (if (k % 2 == 0) i else i + j) * 2L
                val vals = listOf(SensorValue(floatValue = offset + gain * mv(i + j, drift)),
                    SensorValue(intValue = -1), SensorValue(intValue = if (header) 0 else -1),
                    SensorValue(intValue = if (header) seq else -1),
                    SensorValue(floatValue = if (withRails && header) offset + 3f else -1f),
                    SensorValue(floatValue = if (withRails && header) offset - 3f else -1f))
                change(i + j, SensorSample(HealthTrackers.ECG_ON_DEMAND, ms, vals, SensorSource.SAMSUNG))
            }
            EcgContactCollector.checkPacket(pts)
            pts.forEach(c::add)
            i += size
            k++
        }
    }

    private fun recorded(n: Int, offset: Float, gain: Float = 1f, drift: Boolean = true,
                         rails: Boolean = false): EcgTrace.Result {
        val c = EcgContactCollector()
        feed(c, 0, n, offset, gain, drift, rails)
        assertNull("offset=$offset, n=$n", c.issue)
        assertTrue("failed to lock at offset=$offset, n=$n: ${c.acquisitionTimeoutMessage}", c.locked)
        assertEquals(n, c.count)
        val result = if (n == 15_000) c.result() else c.finishAvailable(atKnownPacketBoundary = true)
        return requireNotNull(result) { "no output at offset=$offset, n=$n" }
    }

    private fun uv(bytes: ByteArray, i: Int) =
        ((bytes[2*i].toInt() and 255) or (bytes[2*i+1].toInt() shl 8)).toShort().toInt()

    @Test fun constantPositiveAndNegativeOffsetsPreserveEveryExportedSampleTimeAndPeak() {
        for (n in listOf(15_000, 13_500)) {
            val ref = recorded(n, 0f)
            val fallback = n == 13_500
            for ((offset, rails) in listOf(146f to true, -146f to false)) {
                val result = recorded(n, offset, rails = rails)
                val record = result.record("samsung")
                HealthWire.validate(record)
                assertEquals(500, result.sampleRateHz)
                assertEquals(if (fallback) 25 else 30, result.durationSec)
                assertEquals(ref.startMs, record.startMs)
                if (fallback) {
                    assertTrue(record.startMs in t0..(t0 + 2_000L))
                    assertEquals(0L, (record.startMs - t0) % 2L)
                } else assertEquals(t0, record.startMs)
                assertEquals(record.startMs + result.durationSec * 1000L, record.endMs)
                assertEquals(result.sampleRateHz * result.durationSec * 2, result.littleEndianMicrovolts.size)
                assertArrayEquals(ref.littleEndianMicrovolts, Base64.getDecoder().decode(record.payloadBase64))
                assertTrue("rate changed", ref.bpm == result.bpm)
                assertEquals(ref.peakCount, result.peakCount)
            }
        }
    }

    @Test fun invertedHalfHeightPulseAtOffsetDoesNotFlipPolarityOrAutoScaleGain() {
        val reference = recorded(15_000, 0f, drift = false)
        val negative = recorded(15_000, 146f, gain = -.5f, drift = false)
        val a = reference.littleEndianMicrovolts
        val b = negative.littleEndianMicrovolts
        for (beat in 1..28) {
            val peak = 500*beat + 250
            assertTrue(uv(a, peak) in 950..1050)
            assertTrue(uv(b, peak) in -525..-475)
            for (i in peak-50..peak+50) {
                assertTrue("gain/shape at $i", abs(2*uv(b, i) + uv(a, i)) <= 2)
            }
        }
    }

    @Test fun unavailableCalibratedSentinelCannotSeedAcquisitionEvenWithNoRailsAndAnAvailableRawSlot() {
        val c = EcgContactCollector()
        // First point of a fresh contact window: neither the post-lock jump guard nor ADC rails
        // can detect this. Following continuation points must not seed or resurrect the window.
        val unavailable = List(10) { i -> SensorSample(HealthTrackers.ECG_ON_DEMAND, t0,
            listOf(SensorValue(floatValue = if (i == 0) -9999f else 146f),
                SensorValue(intValue = 123), SensorValue(intValue = if (i == 0) 0 else -1),
                SensorValue(intValue = if (i == 0) 254 else -1)), SensorSource.SAMSUNG) }
        EcgContactCollector.checkPacket(unavailable)
        c.add(unavailable.first())
        assertEquals("sentinel accepted before any previous sample", 0, c.count)
        unavailable.drop(1).forEach(c::add)
        assertEquals(0, c.count)
        assertFalse(c.locked)
        assertNull(c.result())
    }

    @Test fun missingCalibratedVoltageAndRawDomainClippingRemainTerminalAfterLock() {
        for (bad in listOf(-9999f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 143f, 149f, 155f)) {
            val c = EcgContactCollector()
            feed(c, 0, 1_000, 146f, withRails = true)
            assertTrue(c.locked)
            feed(c, 1_000, 1_020, 146f, withRails = true) { i, p ->
                if (i != 1_007) p else p.copy(values = p.values.toMutableList().also {
                    it[0] = SensorValue(floatValue = bad)
                    it[1] = SensorValue(intValue = 123) // raw counts must not rescue the calibrated failure
                })
            }
            assertNotNull("bad=$bad", c.issue)
            assertNull(c.result())
            assertNull(c.finishAvailable(true))
        }
    }
}

