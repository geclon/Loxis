package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.sync.HealthWire
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Synthetic complete ECG packets, never captured personal health data. */
class EcgNative25SelectionWorkflowTest {
    private val origin = 10_000L
    private val hz = 500
    private val shortCount = 25 * hz

    private fun SensorSample.value(mv: Float) =
        copy(values = values.toMutableList().also { it[0] = SensorValue(floatValue = mv) })

    private fun feed(
        n: Int, packetSize: Int = 10, diagnostic: EcgAttemptDiagnostics? = null,
        sample: (Int) -> SensorSample = { ecgPoint(it, packetSize) }
    ): EcgContactCollector = EcgContactCollector(diagnostic).also { c ->
        repeat(n) { i -> c.add(sample(i)) }
        assertTrue(c.locked)
        assertNull(c.issue)
        assertEquals(n, c.count)
    }

    private fun source(n: Int, sample: (Int) -> SensorSample = { ecgPoint(it) }): List<EcgTrace.Point> =
        List(n) { i -> EcgTrace.Point(origin + i * 2L, sample(i).values[0].floatValue!!.toDouble(), true) }

    private fun fields(d: EcgAttemptDiagnostics): Map<String,String> =
        d.summary(40_000L, EcgDiagCause.RECORD_READY, null, null)
            .split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun verifyNative25(result: EcgTrace.Result, measured: List<EcgTrace.Point>) {
        assertEquals(25, result.durationSec)
        assertEquals(hz, result.sampleRateHz)
        assertEquals(shortCount * 2, result.littleEndianMicrovolts.size)
        val offsetMs = result.startMs - measured.first().timeMs
        assertEquals("start is an actual measured sample position", 0L, offsetMs % 2L)
        assertTrue("selected window stays inside the measured capture",
            offsetMs in 0..(measured.size - shortCount) * 2L)
        val offset = (offsetMs / 2L).toInt()
        val exact = requireNotNull(EcgTrace.processNative25(measured.subList(offset, offset + shortCount), hz))
        assertEquals(result.startMs, exact.startMs)
        assertArrayEquals("native output comes from the exact contiguous chosen slice",
            exact.littleEndianMicrovolts, result.littleEndianMicrovolts)
        assertEquals(exact.peakCount, result.peakCount)
        assertEquals(exact.bpm, result.bpm)
        HealthWire.validate(result.record("samsung"))
    }

    @Test fun shortRealPointCountsSaveNative500AndFull30RemainsByteIdentical() {
        for (n in listOf(14_160, 14_440)) {
            val diagnostic = EcgAttemptDiagnostics(0)
            val result = requireNotNull(feed(n, diagnostic = diagnostic).finishAvailable(true))
            verifyNative25(result, source(n))
            assertEquals(75.0, requireNotNull(result.bpm), 1.0)
            val row = fields(diagnostic)
            assertEquals("insufficient_contiguous_samples_at_normal_end", row["fallbackReason"])
            assertEquals(n.toString(), row["fallbackAvailablePoints"])
            assertEquals("15000", row["fallbackRequiredPoints"])
        }
        val full = requireNotNull(feed(15_000).finishAvailable(true))
        val direct = requireNotNull(EcgTrace.processFull(source(15_000), hz))
        assertEquals(30, full.durationSec)
        assertEquals(hz, full.sampleRateHz)
        assertEquals(origin, full.startMs)
        assertEquals(30_000, full.littleEndianMicrovolts.size)
        assertArrayEquals(direct.littleEndianMicrovolts, full.littleEndianMicrovolts)
        assertEquals(direct.peakCount, full.peakCount)
        assertEquals(direct.bpm, full.bpm)
    }

    @Test fun exactNative25BoundaryAndIncompleteTailDoNotCreateSamples() {
        val exact = requireNotNull(feed(12_500).finishAvailable(true))
        verifyNative25(exact, source(12_500))
        assertEquals(origin, exact.startMs)

        val partial = EcgAttemptDiagnostics(0)
        val afterTail = requireNotNull(feed(12_503, diagnostic = partial).finishAvailable(false))
        assertArrayEquals(exact.littleEndianMicrovolts, afterTail.littleEndianMicrovolts)
        assertEquals("partial_tail_excluded_at_normal_end", fields(partial)["fallbackReason"])
        assertEquals("12500", fields(partial)["fallbackAvailablePoints"])

        val short = EcgAttemptDiagnostics(0)
        assertNull(feed(12_499, diagnostic = short).finishAvailable(false))
        assertEquals("insufficient_for_fallback_after_partial_tail", fields(short)["fallbackReason"])
        assertEquals("12490", fields(short)["fallbackAvailablePoints"])

        val five = requireNotNull(feed(12_505, packetSize = 5).finishAvailable(true))
        verifyNative25(five, source(12_505) { ecgPoint(it, packet = 5) })
    }

    @Test fun rankingSelectsAwayFromLeadingOrTrailingInterferenceWhenEnoughCleanDataExists() {
        val n = 14_440
        for (leading in listOf(true, false)) {
            // Known narrow 75 bpm pulse fixture, with an invented 50 Hz
            // interference region at just one edge. No altered contact,
            // no missing points, and sufficient clean contiguous interior.
            val point: (Int) -> SensorSample = { i ->
                val p = ecgPoint(i)
                val affected = if (leading) i < 1000 else i >= n - 1000
                if (!affected) p else p.value((p.values[0].floatValue!! +
                    .25 * sin(2 * PI * 50 * i / hz)).toFloat())
            }
            val actual = source(n, point)
            val result = requireNotNull(feed(n, sample = point).finishAvailable(true))
            verifyNative25(result, actual)
            val offset = ((result.startMs - origin) / 2L).toInt()
            if (leading) assertTrue("leading interference should favor a later window", offset >= 750)
            else assertTrue("trailing interference should favor an earlier window", offset + shortCount <= n - 750)
            assertEquals(75.0, requireNotNull(result.bpm), 1.0)
        }
    }

    @Test fun noFallbackCanStitchAnInterruptedRunOrHideStructuralFailure() {
        val c = EcgContactCollector()
        repeat(500) { c.add(ecgPoint(it)) }
        val bad = ecgPoint(500)
        c.add(bad.copy(values = bad.values.toMutableList().also { it[2] = SensorValue(intValue = 5) }))
        assertEquals(0, c.count)
        for (i in 510 until 13_010) c.add(ecgPoint(i))
        assertNull(c.issue)
        assertEquals(12_500, c.count)
        val fresh = requireNotNull(c.finishAvailable(true))
        assertEquals(origin + 510 * 2L, fresh.startMs)
        assertEquals(25, fresh.durationSec)

        val terminal = feed(14_160)
        val next = ecgPoint(14_160)
        val seq = next.values[3].intValue!!
        terminal.add(next.copy(values = next.values.toMutableList().also {
            it[3] = SensorValue(intValue = (seq + 2) % 256)
        }))
        assertNotNull(terminal.issue)
        assertNull(terminal.finishAvailable(true))

        // Actual timestamps/contact must qualify across the entire candidate;
        // moving the selection must not hide a pre-window data error.
        val measured = source(14_440)
        assertNull(EcgTrace.processNative25(measured.toMutableList().also {
            it[0] = it[0].copy(contact = false)
        }))
        assertNull(EcgTrace.processNative25(measured.toMutableList().also {
            it[100] = it[100].copy(timeMs = it[100].timeMs + 2L)
        }))
        assertNull(EcgTrace.processNative25(measured.mapIndexed { i, p ->
            if (i < 1500) p.copy(mv = 0.0) else p
        }))
    }

    @Test fun broadSineDoesNotBecomeAnEcgAndGenuine250RemainsLegacy() {
        val noisy = feed(14_160, sample = { i ->
            ecgPoint(i).value((.4 * sin(2 * PI * i / hz)).toFloat())
        })
        assertNull(noisy.finishAvailable(true))
        assertTrue(noisy.finalSignalRejected)

        val legacyHz = 250
        val measured250 = List(27 * legacyHz) { i ->
            val t = i.toDouble() / legacyHz
            val pulse = exp(-((t % 1.0 - .65) / .024).let { it * it })
            EcgTrace.Point(origin + 4L * i, 146.0 + .8 * pulse + .03 * sin(2 * PI * .12 * t), true)
        }
        val legacy = requireNotNull(EcgTrace.process(measured250, legacyHz, 25))
        assertEquals(legacyHz, legacy.sampleRateHz)
        assertEquals(25, legacy.durationSec)
        assertEquals(origin + 2000L, legacy.startMs)
        assertEquals(12_500, legacy.littleEndianMicrovolts.size)
        assertEquals(60.0, requireNotNull(legacy.bpm), 1.0)
        assertNull(EcgTrace.processNative25(measured250, legacyHz))
        HealthWire.validate(legacy.record("samsung"))
    }
}