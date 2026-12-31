package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*
import kotlin.math.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Synthetic aggregate diagnostic fixtures. No recorded ECG, absolute patient time or identifiers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class EcgDiagnosticsRegressionTest {
    private val fs = 500
    private val origin = 1_000_000_000_000L
    private fun points(waveform: (Double) -> Double): List<EcgTrace.Point> = List(30 * fs) { i ->
        EcgTrace.Point(origin + i * 2L, 146.0 + waveform(i.toDouble() / fs), true)
    }
    private fun genuine() = points { t -> exp(-((t % 1.0 - .5) / .024).pow(2)) }
    private data class Gate(val name: String, val value: Double?, val threshold: Double?)
    private data class Path(
        val name: String,
        val process: (List<EcgTrace.Point>, EcgQualityDiagnostic?) -> EcgTrace.Result?
    )
    private val paths = listOf(
        Path("full") { p, d -> EcgTrace.processFull(p, fs, diagnostic = d) },
        Path("fallback") { p, d -> EcgTrace.processQualifiedFallback(p.take(27 * fs), fs, diagnostic = d) },
        Path("legacy") { p, d -> EcgTrace.process(p.take(27 * fs), fs, retainedSeconds = 25, diagnostic = d) }
    )

    private fun assertUnchanged(expected: EcgTrace.Result?, actual: EcgTrace.Result?) {
        if (expected == null) {
            assertNull(actual)
            return
        }
        val value = requireNotNull(actual)
        assertArrayEquals(expected.littleEndianMicrovolts, value.littleEndianMicrovolts)
        assertEquals(expected.startMs, value.startMs)
        assertEquals(expected.durationSec, value.durationSec)
        assertEquals(expected.sampleRateHz, value.sampleRateHz)
        assertEquals(expected.peakCount, value.peakCount)
        assertTrue(expected.bpm == value.bpm)
        assertEquals(expected.noisyWindows, value.noisyWindows)
        assertEquals(expected.cleanWindowFraction, value.cleanWindowFraction, 0.0)
    }

    @Test fun optionalQualityDiagnosticsHaveNoEffectOnAcceptedTraceOrVariableRate() {
        val irregular = points { t ->
            val centers = List(30) { it + if (it % 2 == 0) .25 else .65 }
            centers.sumOf { exp(-((t - it) / .024).pow(2)) }
        }
        for (path in paths) for ((i, trace) in listOf(genuine(), irregular).withIndex()) {
            val normal = requireNotNull(path.process(trace, null))
            if (i == 0) assertEquals(60.0, normal.bpm!!, 1.0)
            else {
                val trim = (normal.startMs - origin) / 1000.0
                val known = List(30) { it + if (it % 2 == 0) .25 else .65 }
                    .filter { it - trim in .12..(normal.durationSec - .12) }
                val sorted = known.zipWithNext { x, y -> y - x }.sorted()
                val rrMedian = (sorted[(sorted.size - 1)/2] + sorted[sorted.size/2])/2
                assertEquals(60.0 / rrMedian, requireNotNull(normal.bpm), 1.0)
            }
            val gates = mutableListOf<Gate>()
            val enabled = path.process(trace) { name, value, threshold -> gates.add(Gate(name, value, threshold)) }
            assertUnchanged(normal, enabled)
            assertUnchanged(normal, path.process(trace) { _, _, _ -> throw IllegalStateException("synthetic sink failure") })
        }
    }

    @Test fun decisiveFlatGateIsAggregateBoundedAndIndependentOfAbsoluteTime() {
        val flat = points { .001 }
        val expectedNames = listOf("native30.flatP98Mv", "fallback.flatRangeMv", "legacy250.flatP98Mv")
        for ((index, path) in paths.withIndex()) {
            assertNull(path.process(flat, null))
            fun collect(trace: List<EcgTrace.Point>): List<Gate> {
                val report = mutableListOf<Gate>()
                assertNull(path.process(trace) { name, value, threshold -> report.add(Gate(name, value, threshold)) })
                return report
            }
            val original = collect(flat)
            assertEquals("one decisive failed gate for " + path.name, 1, original.size)
            val gate = original.single()
            assertEquals(expectedNames[index], gate.name)
            assertTrue(gate.value != null && gate.value.isFinite() && gate.value < .02)
            assertEquals(.02, gate.threshold!!, 0.0)
            assertEquals(original, collect(flat.map { it.copy(timeMs = it.timeMs + 864_000_000L) }))
            assertNull(path.process(flat) { _, _, _ -> throw IllegalStateException("synthetic sink failure") })
        }
    }

    @Test fun broadSineCannotBecomeBpmAndReportsAControlledMorphologyGate() {
        val signal = points { t -> .18 * sin(2 * PI * t) }
        for (path in paths) {
            val gates = mutableListOf<Gate>()
            assertNull(path.process(signal) { name, value, threshold -> gates.add(Gate(name, value, threshold)) })
            assertEquals(1, gates.size)
            val gate = gates.single()
            assertTrue("unexpected gate " + gate.name, gate.name.contains(".evidence."))
            assertTrue(gate.name.matches(Regex("[A-Za-z0-9_.]+")))
            assertTrue(gate.value == null || gate.value.isFinite())
            assertTrue(gate.threshold == null || gate.threshold.isFinite())
            assertNull(path.process(signal) { _, _, _ -> throw IllegalStateException("synthetic sink failure") })
        }
    }

    @Test fun retainedLegacyArtifactReportsClippingWithoutRepairingOrLoggingRawTrace() {
        val contaminated = genuine().toMutableList().also {
            val index = 9 * fs + 73
            it[index] = it[index].copy(mv = it[index].mv + 6.5)
        }
        val path = paths.last()
        assertNull(path.process(contaminated, null))
        val gates = mutableListOf<Gate>()
        assertNull(path.process(contaminated) { name, value, threshold -> gates.add(Gate(name, value, threshold)) })
        assertEquals(1, gates.size)
        val clipped = gates.single()
        assertEquals("legacy250.clippingAbsMv", clipped.name)
        assertTrue(clipped.value != null && clipped.value > 5 && clipped.value < 10)
        assertEquals(5.0, clipped.threshold!!, 0.0)
    }
    @Test fun rawEvidenceFailureReportsOneDecisiveAggregateWithoutChangingAssessment() {
        for (hz in listOf(250, 500)) {
            val filtered = DoubleArray(25 * hz) { i ->
                exp(-((i % hz / hz.toDouble() - .5) / .024).pow(2))
            }
            val impulses = DoubleArray(25 * hz) { i -> if (i % hz == hz/2) 3.8 else 0.0 }
            assertNull(EcgPulseEvidence.assess(filtered, hz, measured = impulses))
            val metrics = mutableListOf<EcgPulseEvidence.Diagnostic>()
            assertNull(EcgPulseEvidence.assess(filtered, hz, measured = impulses, diagnostic = { metrics.add(it) }))
            val rejected = metrics.filter { it.passed == false }
            assertEquals(1, rejected.size)
            val raw = rejected.single()
            assertEquals(EcgPulseEvidence.Metric.RAW_SUPPORTED, raw.metric)
            assertEquals(0.0, raw.value, 0.0)
            assertEquals(10.0, raw.threshold!!, 0.0)
            assertTrue(metrics.size <= 32)
            assertTrue(metrics.all { it.value.isFinite() && (it.threshold == null || it.threshold.isFinite()) })
            assertNull(EcgPulseEvidence.assess(filtered, hz, measured = impulses, diagnostic = {
                throw IllegalStateException("synthetic sink failure")
            }))
        }
    }

    @Test fun syntheticManualSessionHasIdenticalPayloadWithDefaultDisabledAndExplicitDiagnostic() = runBlocking {
        suspend fun capture(diagnostic: EcgAttemptDiagnostics?): com.gw7.netbridge.health.sync.HealthRecord {
            var elapsed = 0L
            val samples: (String) -> kotlinx.coroutines.flow.Flow<SensorSample> = { type -> flow {
                assertEquals(HealthTrackers.ECG_ON_DEMAND, type)
                repeat(15_000) { i ->
                    elapsed = 2L * i
                    emit(ecgPoint(i))
                }
            } }
            val session = if (diagnostic == null)
                MeasurementSession(samples, { elapsed }, { 10_000L })
            else MeasurementSession(samples, { elapsed }, { 10_000L }, ecgDiagnostic = diagnostic)
            return session.run(Measure.ECG, 1) {}
        }
        val normal = capture(null)
        val diagnostic = EcgAttemptDiagnostics(0L)
        val observed = capture(diagnostic)
        assertEquals(normal.copy(id = observed.id), observed)
        val line = diagnostic.summary(30_000L, EcgDiagCause.RECORD_READY, true, true)
        assertTrue(line.contains("receivedPoints=15000"))
        assertTrue(line.contains("receivedPackets=1500"))
        assertTrue(line.contains("lock=true"))
        assertTrue(line.contains("acceptedPoints=15000"))
        assertTrue(line.contains("durationSec=30"))
        assertTrue(line.contains("nominalHz=500"))
    }

    @Test fun explicitAttemptCompletionLogsExactlyOneMetadataLine() {
        ShadowLog.clear()
        val diagnostic = EcgAttemptDiagnostics(1000L)
        diagnostic.reason(EcgDiagCause.SQI_FAIL)
        diagnostic.gate("native30.flatP98Mv", .001, .02)
        diagnostic.logOnce(1100L, EcgDiagCause.CANCELLED)
        diagnostic.logOnce(1400L, EcgDiagCause.CANCELLED)
        val logs = ShadowLog.getLogsForTag("LoxisEcgDiag")
        assertEquals(1, logs.size)
        val message = logs.single().msg
        assertTrue(message.contains("cause=sqi_fail"))
        assertTrue(message.contains("gate=native30.flatP98Mv"))
        assertTrue(message.length <= 1024)
        assertFalse(message.contains("\n"))
    }

    private fun syntheticAttempt(started: Long, wall: Long): EcgAttemptDiagnostics =
        EcgAttemptDiagnostics(started).also { diagnostics ->
            repeat(1500) { packet ->
                val samples = List(10) { j ->
                    val i = packet * 10 + j
                    val p = ecgPoint(i)
                    p.copy(timestampMs = wall + i * 2L, values = p.values.toMutableList().also {
                        it[0] = SensorValue(floatValue = 146f + .18f * sin(2*PI*i/500.0).toFloat())
                    })
                }
                diagnostics.observeBatch(samples, started + packet * 20L)
                diagnostics.accepted((packet + 1) * 10, locked = packet >= 99)
            }
            // More failures than production can report must not make the log unbounded.
            diagnostics.gate("native30.flatP98Mv", .001, .02)
            repeat(1000) {
                diagnostics.gate("native30.evidence.EVENT_COUNT_MIN", it.toDouble(), 10.0)
            }
        }

    @Test fun attemptSummaryIsSingleBoundedLineAndIndependentOfClockOrigins() {
        val started = 1_234_567_890L
        val wall = 1_987_654_321_000L
        val first = syntheticAttempt(started, wall).summary(started + 30_000L,
            EcgDiagCause.SQI_FAIL, interactive = true, resumed = false)
        val translated = syntheticAttempt(started + 777_000L, wall + 86_400_000L)
            .summary(started + 777_000L + 30_000L, EcgDiagCause.SQI_FAIL,
                interactive = true, resumed = false)
        assertEquals("absolute clocks must never enter the diagnostic", first, translated)
        assertTrue(first.length <= 1024)
        assertFalse(first.contains("\n"))
        assertFalse(first.contains("\r"))
        assertFalse(first.contains(wall.toString()))
        assertFalse(first.contains(started.toString()))
        assertTrue(first.contains("cause=sqi_fail"))
        assertTrue(first.contains("native30.flatP98Mv"))
        assertFalse("later gate must not overwrite the decisive cause", first.contains("EVENT_COUNT_MIN"))
        assertFalse("raw sample list leaked", first.contains("["))
        assertFalse("raw sample list leaked", first.contains("]"))
    }

    @Test fun tooFewObservedValuesCannotLeakIndividualVoltagesInTheAggregate() {
        val started = 1_111_111_111L
        val diagnostic = EcgAttemptDiagnostics(started)
        val single = ecgPoint(0).copy(timestampMs = 1_765_432_109_876L,
            values = ecgPoint(0).values.toMutableList().also {
                it[0] = SensorValue(floatValue = 123.45678f)
            })
        diagnostic.observe(single, started + 100)
        diagnostic.accepted(1, false)
        val line = diagnostic.summary(started + 200, EcgDiagCause.CANCELLED, null, null)
        assertTrue(line.contains("lastMv1sCount=1"))
        assertTrue(line.contains("mvMin=unknown mvMax=unknown mvMean=unknown mvStd=unknown"))
        assertFalse("single unaggregated reading", line.contains("123.45"))
        assertFalse("rounded raw voltage", line.contains("123.5"))
        assertFalse(line.contains(single.timestampMs.toString()))
        assertTrue(line.contains("cause=cancelled"))
        assertTrue(line.length <= 1024)
    }
}

