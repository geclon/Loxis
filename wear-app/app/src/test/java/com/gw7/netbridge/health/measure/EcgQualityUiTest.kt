package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.SensorValue
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlin.math.exp
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

/** Signal quality presentation and opt-in terminal metadata, never a clinical label. */
class EcgQualityUiTest {
    private fun values(quality: Double, pct: Double) =
        mapOf("signalQuality" to quality, "badSqiPct" to pct)
    private fun fields(line: String) =
        line.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    @Test fun savedQualityLabelsRequireConsistentPairedMetadata() {
        assertEquals("Signal quality: Good", ecgSignalQualityLabel(values(0.0, 0.0)))
        assertEquals("Signal quality: Good", ecgSignalQualityLabel(values(0.0, 9.9)))
        for (pct in listOf(10.0, 12.5, 25.0)) {
            val label = requireNotNull(ecgSignalQualityLabel(values(1.0, pct)))
            assertTrue(label.startsWith("Signal quality: Fair (artifacts)"))
            assertTrue(label.contains(String.format(Locale.getDefault(), "%.1f%%", pct)))
            assertTrue(label.contains("evaluated trace"))
            // SQI cannot establish the physical cause of interference.
            assertFalse(label.contains("movement", ignoreCase = true))
        }
        for (bad in listOf(emptyMap(), mapOf("signalQuality" to 0.0), mapOf("badSqiPct" to 5.0),
            values(0.0, 10.0), values(1.0, 9.9), values(1.0, 25.1),
            values(2.0, 30.0), values(3.0, 2.0), values(0.0, Double.NaN))) {
            assertNull(ecgSignalQualityLabel(bad))
        }
    }

    @Test fun poorRetryNeverPresentsAValidMeasurement() {
        val artifact = ecgPoorRecordingMessage(30.0, bpmUnavailable = true)
        assertTrue(artifact.startsWith("Poor recording."))
        assertTrue(artifact.contains(String.format(Locale.getDefault(), "%.1f%%", 30.0)))
        assertTrue(artifact.contains("Nothing saved."))
        assertTrue(artifact.contains("retry"))
        assertFalse(artifact.contains("bpm", ignoreCase = true))
        assertFalse(artifact.contains("movement", ignoreCase = true))
        val missingRate = ecgPoorRecordingMessage(0.0, bpmUnavailable = true)
        assertTrue(missingRate.contains("reliable pulse rate was not available"))
        assertFalse(missingRate.contains("%"))
        assertTrue(ecgPoorRecordingMessage().contains("Nothing saved."))
    }

    @Test fun terminalQualityDiagnosticIsSeparateFromBpmAndNeverLeakedFromAbortedAttempt() {
        val d = EcgAttemptDiagnostics(0L)
        d.qualityEvaluated(EcgSignalQuality.POOR, 29.2)
        d.gate("native25.badSqiPct", 29.2, 25.0)
        val line = d.summary(30_000L, EcgDiagCause.SQI_FAIL, null, null)
        val got = fields(line)
        assertEquals("poor", got["signalQuality"])
        assertEquals(29.2, got.getValue("badSqiPct").toDouble(), .0001)
        assertEquals("native25.badSqiPct", got["gate"])
        assertEquals("not_evaluated", got["bpmStatus"])
        assertFalse(got.containsKey("bpm"))
        assertTrue(line.length <= 1024)
        val canceled = fields(d.summary(30_000L, EcgDiagCause.CANCELLED, null, null))
        assertEquals("unknown", canceled["signalQuality"])
        assertEquals("unknown", canceled["badSqiPct"])

        val fair = EcgAttemptDiagnostics(0L)
        fair.qualityEvaluated(EcgSignalQuality.FAIR, 16.0)
        fair.recordReady(25, 500)
        val saved = fields(fair.summary(30_000L, EcgDiagCause.SAVED, null, null))
        assertEquals("fair", saved["signalQuality"])
        assertEquals(16.0, saved.getValue("badSqiPct").toDouble(), 0.0)
    }

    @Test fun poorNativeResultCannotCrossSessionRecordBoundary(): Unit = runBlocking {
        // Repeated alternating polarities are display evidence, but not a
        // reliable dominant-polarity pulse rate. Synthetic data only.
        val wall = 10_000L
        fun mv(i: Int): Float {
            val t = i / 500.0
            val sign = if (t.toInt() % 2 == 0) 1.0 else -1.0
            return (146.0 + sign * .7 * exp(-((t % 1.0 - .5) / .024).pow(2))).toFloat()
        }
        val evaluated = requireNotNull(EcgTrace.processFull(List(15_000) { i ->
            EcgTrace.Point(wall + 2L * i, mv(i).toDouble(), true)
        }))
        assertEquals(EcgSignalQuality.POOR, evaluated.signalQuality)
        assertNull(evaluated.bpm)
        var now = 0L
        val diagnostic = EcgAttemptDiagnostics(0L)
        val session = MeasurementSession(samples = {
            flow {
                repeat(15_000) { i ->
                    now = 2L * i
                    val header = i % 10 == 0
                    val p = ecgPoint(i)
                    emit(p.copy(values = p.values.toMutableList().also {
                        it[0] = SensorValue(floatValue = mv(i))
                        it[4] = SensorValue(floatValue = if (header) 160f else -1f)
                        it[5] = SensorValue(floatValue = if (header) 130f else -1f)
                    }))
                }
            }
        }, monotonic = { now }, utc = { wall }, ecgDiagnostic = diagnostic)
        try {
            session.run(Measure.ECG, 1) {}
            fail("A poor native result must not become a HealthRecord")
        } catch (failure: SessionIssue) {
            assertEquals(EcgDiagCause.SQI_FAIL, failure.ecgCause)
            assertTrue(failure.display.startsWith("Poor recording."))
            assertTrue(failure.display.contains("Nothing saved."))
        }
        val got = fields(diagnostic.summary(now, EcgDiagCause.SQI_FAIL, null, null))
        assertEquals("poor", got["signalQuality"])
        assertEquals("native30.bpmRequired", got["gate"])
        assertEquals("not_evaluated", got["bpmStatus"])
        assertEquals("unknown", got["durationSec"])
    }
}
