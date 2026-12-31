package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.SensorValue
import org.junit.Assert.*
import org.junit.Test

/** Synthetic packets only; diagnostic selection must never alter capture policy. */
class EcgFallbackSelectionDiagnosticTest {
    private fun fields(d: EcgAttemptDiagnostics): Map<String, String> =
        d.summary(40_000L, EcgDiagCause.RECORD_READY, null, null)
            .split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun capture(n: Int, d: EcgAttemptDiagnostics, packet: Int = 10): EcgContactCollector =
        EcgContactCollector(d).also { c ->
            repeat(n) { c.add(ecgPoint(it, packet)) }
            assertNull(c.issue)
            assertEquals(n, c.count)
            assertTrue(c.locked)
        }

    private fun assertSelection(d: EcgAttemptDiagnostics, reason: String, available: Int) {
        val row = fields(d)
        assertEquals(reason, row["fallbackReason"])
        assertEquals(available.toString(), row["fallbackAvailablePoints"])
        assertEquals("15000", row["fallbackRequiredPoints"])
    }

    @Test fun fullWindowAndShortNormalEndAreDifferentSelections() {
        val full = EcgAttemptDiagnostics(0)
        val thirty = requireNotNull(capture(15_000, full).finishAvailable(true))
        assertEquals(30, thirty.durationSec)
        assertEquals(500, thirty.sampleRateHz)
        assertSelection(full, "full_contiguous_window", 15_000)

        val short = EcgAttemptDiagnostics(0)
        val twentyFive = requireNotNull(capture(14_980, short).finishAvailable(true))
        assertEquals(25, twentyFive.durationSec)
        assertEquals(500, twentyFive.sampleRateHz)
        assertSelection(short, "insufficient_contiguous_samples_at_normal_end", 14_980)
    }

    @Test fun partialTailNeverInflatesTheDiagnosticCountOrEnablesFallback() {
        val partial = EcgAttemptDiagnostics(0)
        val candidate = capture(12_503, partial)
        assertEquals(25, requireNotNull(candidate.finishAvailable()).durationSec)
        assertSelection(partial, "partial_tail_excluded_at_normal_end", 12_500)

        val tooFew = EcgAttemptDiagnostics(0)
        assertNull(capture(12_499, tooFew).finishAvailable())
        assertSelection(tooFew, "insufficient_for_fallback_after_partial_tail", 12_490)

        val cleanShort = EcgAttemptDiagnostics(0)
        assertNull(capture(12_490, cleanShort).finishAvailable(true))
        assertSelection(cleanShort, "insufficient_for_fallback", 12_490)

        // The verified batch boundary is what establishes a complete final five-point group.
        val completeFive = EcgAttemptDiagnostics(0)
        assertEquals(25, requireNotNull(capture(12_505, completeFive, packet = 5).finishAvailable(true)).durationSec)
        assertSelection(completeFive, "insufficient_contiguous_samples_at_normal_end", 12_505)
    }

    @Test fun terminalFaultCannotClaimAFallbackAndFailedFullSqiIsNotShortened() {
        val interrupted = EcgAttemptDiagnostics(0)
        val c = capture(13_500, interrupted)
        val p = ecgPoint(13_500)
        c.add(p.copy(values = p.values.toMutableList().also { it[0] = SensorValue(floatValue = -9999f) }))
        assertNotNull(c.issue)
        assertNull(c.finishAvailable(true))
        assertEquals("unknown", fields(interrupted)["fallbackReason"])

        val poor = EcgAttemptDiagnostics(0)
        val full = EcgContactCollector(poor)
        repeat(15_000) { i ->
            val point = ecgPoint(i)
            full.add(if (i in 6000 until 9000)
                point.copy(values = point.values.toMutableList().also { it[0] = SensorValue(floatValue = 0f) })
                else point)
        }
        assertEquals(15_000, full.count)
        assertNull(full.finishAvailable(true))
        assertTrue(full.finalSignalRejected)
        assertSelection(poor, "full_contiguous_window", 15_000)
    }
}