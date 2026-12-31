package com.gw7.netbridge.health.measure

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Synthetic relative timing fixtures only; no captured patient data. */
class EcgTimingDiagnosticTest {
    private fun fields(line: String): Map<String, String> =
        line.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    @Test fun timingGateIsBoundedFirstTerminalMetricAndDistinctFromSqi() {
        val d = EcgAttemptDiagnostics(1_000L)
        d.gate("native30.flatP98Mv", .001, .02)
        d.timingGate("not_allowed", 7.0, 5.0)
        d.timingGate("collector.localDeltaMax", Double.NaN, 32.0)
        d.timingGate("collector.localDeltaMax", 78.0, 32.0)
        repeat(1000) { d.timingGate("collector.phaseAbs", 200.0, 80.0) }
        val line = d.summary(1_500L, EcgDiagCause.TIMING, null, null)
        val m = fields(line)
        assertEquals("collector.localDeltaMax", m["timingGate"])
        assertEquals(78.0, m.getValue("timingValue").toDouble(), 0.0)
        assertEquals(32.0, m.getValue("timingThreshold").toDouble(), 0.0)
        assertEquals("native30.flatP98Mv", m["gate"])
        assertTrue(line.length <= 1024)
        assertFalse(line.contains("\n"))

        // A non-timing termination must not reuse a prior diagnostic criterion.
        val other = fields(d.summary(1_500L, EcgDiagCause.SQI_FAIL, null, null))
        assertEquals("unknown", other["timingGate"])
        assertEquals("unknown", other["timingValue"])
        assertEquals("unknown", other["timingThreshold"])
        assertEquals("native30.flatP98Mv", other["gate"])
    }

    @Test fun consumerFreshnessPreservesAllThreeRejectionBounds() = runBlocking {
        data class Case(val delta: Long, val elapsed: Long, val gate: String, val value: Double, val limit: Double)
        val cases = listOf(
            Case(-21L, 10L, "freshness.beforeRequestMs", 21.0, 20.0),
            Case(111L, 10L, "freshness.ageMinMs", -101.0, -100.0),
            Case(9L, 2010L, "freshness.ageMaxMs", 2001.0, 2000.0),
        )
        for (c in cases) {
            // The two separate origins make accidental wall-time leakage observable.
            val start = 4_321_000L
            val wall = 1_999_000_000_000L
            var monotonic = start
            val d = EcgAttemptDiagnostics(start)
            val session = MeasurementSession(samples = {
                flow {
                    monotonic = start + c.elapsed
                    emit(ecgPoint(0).copy(timestampMs = wall + c.delta))
                }
            }, monotonic = { monotonic }, utc = { wall }, ecgDiagnostic = d)
            try {
                session.run(Measure.ECG, 1) {}
                fail("freshness violation must not be accepted")
            } catch (failure: SessionIssue) {
                assertEquals(EcgDiagCause.TIMING, failure.ecgCause)
            }
            val line = d.summary(monotonic, EcgDiagCause.TIMING, null, null)
            val m = fields(line)
            assertEquals(c.gate, m["timingGate"])
            assertEquals(c.value, m.getValue("timingValue").toDouble(), 0.0)
            assertEquals(c.limit, m.getValue("timingThreshold").toDouble(), 0.0)
            assertFalse(line.contains(wall.toString()))
            assertFalse(line.contains((wall + c.delta).toString()))
            assertFalse(line.contains(start.toString()))
        }
    }
}
