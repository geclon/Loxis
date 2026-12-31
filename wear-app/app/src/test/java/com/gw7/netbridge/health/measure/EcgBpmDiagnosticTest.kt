package com.gw7.netbridge.health.measure

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Synthetic aggregate-only diagnostics; never a captured ECG or patient identifiers. */
class EcgBpmDiagnosticTest {
    private fun fields(line: String): Map<String, String> =
        line.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun example() = EcgBpmSummary(
        bpmStatus = "available",
        bpmRejectReason = "none",
        candidates = 31,
        sqiKept = 30,
        polarityMorphKept = 29,
        adjacentPairs = 27,
        validRrCount = 26,
        medianRrMs = 798.0,
        rrSpreadPct = 5.25,
        dominantPolarityRatio = .95,
    )

    @Test fun finalReadyOrSavedSummaryIsCompactAndFailureOmitsBpmEvidence() {
        val d = EcgAttemptDiagnostics(1234L)
        val pending = fields(d.summary(1240L, EcgDiagCause.TIMEOUT, null, null))
        assertEquals("not_evaluated", pending["bpmStatus"])
        assertEquals("unknown", pending["medianRrMs"])
        assertEquals("unknown", pending["fallbackReason"])

        d.fallbackSelection("full_contiguous_window", 15_000, 15_000)
        d.recordReady(30, 500, example())
        for (cause in listOf(EcgDiagCause.RECORD_READY, EcgDiagCause.SAVED)) {
            val line = d.summary(31_234L, cause, true, true)
            val got = fields(line)
            assertEquals("available", got["bpmStatus"])
            assertEquals("none", got["bpmRejectReason"])
            assertEquals("31", got["candidates"])
            assertEquals("30", got["sqiKept"])
            assertEquals("29", got["polarityMorphKept"])
            assertEquals("27", got["adjacentPairs"])
            assertEquals("26", got["validRrCount"])
            assertEquals(798.0, got.getValue("medianRrMs").toDouble(), 0.0)
            assertEquals(5.25, got.getValue("rrSpreadPct").toDouble(), 0.0)
            assertEquals(.95, got.getValue("dominantPolarityRatio").toDouble(), 0.0)
            assertEquals("full_contiguous_window", got["fallbackReason"])
            assertTrue(line.length <= 1024)
            assertFalse(line.contains("\n"))
            assertFalse(got.containsKey("bpm"))
        }
        for (cause in listOf(EcgDiagCause.STORAGE, EcgDiagCause.CANCELLED, EcgDiagCause.SQI_FAIL, EcgDiagCause.TIMING)) {
            val got = fields(d.summary(31_234L, cause, null, null))
            assertEquals("not_evaluated", got["bpmStatus"])
            assertEquals("unknown", got["bpmRejectReason"])
            assertEquals("unknown", got["candidates"])
            assertEquals("unknown", got["medianRrMs"])
        }
    }

    @Test fun malformedAggregateCannotLeakStringsOrUnboundedNumbers() {
        val d = EcgAttemptDiagnostics(0L)
        d.recordReady(25, 250, example().copy(
            bpmStatus = "unexpected text",
            bpmRejectReason = "unexpected text",
            candidates = -1,
            sqiKept = Int.MAX_VALUE,
            medianRrMs = Double.NaN,
            rrSpreadPct = -0.1,
            dominantPolarityRatio = 2.0,
        ))
        val line = d.summary(30_000L, EcgDiagCause.SAVED, null, null)
        val got = fields(line)
        assertEquals("not_evaluated", got["bpmStatus"])
        for (key in listOf("bpmRejectReason", "candidates", "sqiKept", "medianRrMs", "rrSpreadPct", "dominantPolarityRatio"))
            assertEquals(key, "unknown", got[key])
        assertFalse(line.contains("unexpected"))
        assertFalse(line.contains(Int.MAX_VALUE.toString()))
    }

    @Test fun sessionReportsOnlySelectedFallbackResultSummary(): Unit = runBlocking {
        val n = 13_500
        val wall = ecgPoint(0).timestampMs
        val expected = requireNotNull(EcgTrace.processNative25(List(n) { i ->
            EcgTrace.Point(wall + i * 2L, ecgPoint(i).values[0].floatValue!!.toDouble(), true)
        }, 500))
        val b = requireNotNull(expected.bpmSummary)
        var now = 0L
        val d = EcgAttemptDiagnostics(0L)
        val session = MeasurementSession(samples = {
            flow {
                repeat(n) { i ->
                    now = i * 2L
                    emit(ecgPoint(i))
                }
            }
        }, monotonic = { now }, utc = { wall }, ecgDiagnostic = d)
        val record = session.run(Measure.ECG, 1) {}
        assertEquals(25.0, record.values.getValue("durationSec"), 0.0)
        assertEquals(500.0, record.values.getValue("sampleRateHz"), 0.0)
        assertEquals(expected.startMs, record.startMs)
        assertEquals(expected.startMs + 25_000L, record.endMs)
        val got = fields(d.summary(now, EcgDiagCause.RECORD_READY, null, null))
        assertEquals("insufficient_contiguous_samples_at_normal_end", got["fallbackReason"])
        assertEquals("13500", got["fallbackAvailablePoints"])
        assertEquals("15000", got["fallbackRequiredPoints"])
        assertEquals(b.bpmStatus, got["bpmStatus"])
        assertEquals(b.bpmRejectReason, got["bpmRejectReason"])
        assertEquals(b.candidates.toString(), got["candidates"])
        assertEquals(b.sqiKept.toString(), got["sqiKept"])
        assertEquals(b.polarityMorphKept.toString(), got["polarityMorphKept"])
        assertEquals(b.adjacentPairs.toString(), got["adjacentPairs"])
        assertEquals(b.validRrCount.toString(), got["validRrCount"])
        assertEquals(record.values.containsKey("bpm"), b.bpmStatus == "available")
        b.medianRrMs?.let { assertEquals(it, got.getValue("medianRrMs").toDouble(), .01) }
        b.rrSpreadPct?.let { assertEquals(it, got.getValue("rrSpreadPct").toDouble(), .01) }
        b.dominantPolarityRatio?.let { assertEquals(it, got.getValue("dominantPolarityRatio").toDouble(), .00001) }
    }
}
