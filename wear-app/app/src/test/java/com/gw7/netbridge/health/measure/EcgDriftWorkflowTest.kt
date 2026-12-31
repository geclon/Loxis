package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.ipc.HealthFailure
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import kotlin.math.exp
import kotlin.math.pow

/** Synthetic whole packets and measured sample positions, never a user's waveform. */
class EcgDriftWorkflowTest {
    private val wall = 1_000_000_000_000L
    private val total = 15_000
    private val discardedPrefix = 830
    private val contiguous = total - discardedPrefix
    private val highRail = 165f
    private val lowRail = 126f

    private enum class Fault { NONE, LEAD, JUMP, RAIL, TIMING, PERMISSION }

    private fun fields(line: String): Map<String, String> =
        line.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun sample(i: Int, fault: Fault = Fault.NONE): SensorSample {
        val old = ecgPoint(i)
        val active = i >= discardedPrefix
        val leadOff = i in 500 until discardedPrefix
        val header = i % 10 == 0
        val phase = (i - discardedPrefix).coerceAtLeast(0) / 500.0
        // An actual, slowly varying calibrated baseline, not a rescaled signal.
        // Its slope is only ~0.565 mV/s, but its total excursion is 16 mV.
        val baseline = if (active) 146.0 - 8.0 + 16.0 * (i - discardedPrefix) / (contiguous - 1.0)
            else 146.0
        val pulse = if (active) .6 * exp(-((phase % .8 - .36) / .024).pow(2))
            else if (leadOff) 0.0 else 2.0 * exp(-((i / 500.0 % .8 - .36) / .024).pow(2))
        var mv = (baseline + pulse).toFloat()
        var lead = if (header) { if (leadOff) 1 else 0 } else -1
        var stamp = wall + 2L * (i - i % 10)
        // All actual faults occur after contact qualification.
        when (fault) {
            Fault.LEAD -> if (i == 6000) lead = 1
            Fault.JUMP -> if (i == 6004) mv += 6f
            Fault.RAIL -> if (i == 6004) mv = highRail
            Fault.TIMING -> if (i in 6000..6009) stamp -= 500L
            else -> Unit
        }
        return old.copy(timestampMs = stamp, values = old.values.toMutableList().also {
            it[0] = SensorValue(floatValue = mv)
            it[2] = SensorValue(intValue = lead)
            it[4] = SensorValue(floatValue = if (header) highRail else -1f)
            it[5] = SensorValue(floatValue = if (header) lowRail else -1f)
        })
    }

    private suspend fun capture(fault: Fault, diagnostic: EcgAttemptDiagnostics): HealthRecord {
        var now = 0L
        val session = MeasurementSession(samples = {
            flow {
                // Deterministic normal producer cutoff: 1500 complete ten-point packets,
                // exactly 30 seconds of nominal 500Hz positions, no added sensor time.
                for (first in 0 until total step 10) {
                    val packet = List(10) { j -> sample(first + j, fault) }
                    EcgContactCollector.checkPacket(packet)
                    packet.forEachIndexed { j, point ->
                        now = (first + j) * 2L
                        emit(point)
                    }
                }
                now = 30_000L
                if (fault == Fault.PERMISSION)
                    throw HealthClientException(HealthFailure.PERMISSION_DENIED, "Synthetic permission revocation")
            }
        }, monotonic = { now }, utc = { wall }, ecgDiagnostic = diagnostic)
        return session.run(Measure.ECG, 1) {}
    }

    @Test fun normalCutoffRetainsOnlyFreshContiguousCalibratedDriftWindow(): Unit = runBlocking {
        // The first 500 valid-but-not-locked positions were followed by lead-off.
        // The next 14,170 (28.34s) are separate observations from the same attempt.
        // No joining the old prefix to manufacture the requested 30s record.
        val points = List(contiguous) { n ->
            val i = discardedPrefix + n
            EcgTrace.Point(wall + i * 2L, sample(i).values[0].floatValue!!.toDouble(), true)
        }
        val selected = requireNotNull(EcgTrace.processNative25(points, 500))
        val expectedSummary = requireNotNull(selected.bpmSummary)
        val d = EcgAttemptDiagnostics(0L)
        val record = capture(Fault.NONE, d)
        assertEquals("ecg", record.kind)
        assertEquals("samsung", record.source)
        assertEquals("measured", record.quality)
        assertEquals(25.0, record.values.getValue("durationSec"), 0.0)
        assertEquals(500.0, record.values.getValue("sampleRateHz"), 0.0)
        // Native25 ranks actual contiguous candidate windows, not necessarily
        // the final 25 s. The chosen origin must lie in the fresh window.
        val freshStart = wall + discardedPrefix * 2L
        assertTrue(selected.startMs in freshStart..(wall + 5_000L))
        assertEquals(0L, (selected.startMs - freshStart) % 2L)
        assertEquals(selected.startMs, record.startMs)
        assertEquals(selected.startMs + 25_000L, record.endMs)
        assertTrue(record.endMs <= wall + 30_000L)
        val saved = Base64.getDecoder().decode(requireNotNull(record.payloadBase64))
        assertEquals(25 * 500 * 2, saved.size)
        // Exact byte comparison with only the new measured positions rules out
        // stitching the prefix, filling the missing samples, or changing amplitude.
        assertArrayEquals(selected.littleEndianMicrovolts, saved)
        assertEquals("available", expectedSummary.bpmStatus)
        assertEquals(75.0, record.values.getValue("bpm"), 2.0)

        val line = d.summary(30_000L, EcgDiagCause.RECORD_READY, null, null)
        val g = fields(line)
        assertEquals("15000", g["receivedPoints"])
        assertEquals("14170", g["acceptedPoints"])
        assertEquals("14170", g["maxContiguous"])
        assertEquals("true", g["lock"])
        assertEquals("insufficient_contiguous_samples_at_normal_end", g["fallbackReason"])
        assertEquals("14170", g["fallbackAvailablePoints"])
        assertEquals("15000", g["fallbackRequiredPoints"])
        assertEquals(expectedSummary.bpmStatus, g["bpmStatus"])
        assertEquals(expectedSummary.bpmRejectReason, g["bpmRejectReason"])
        assertEquals(expectedSummary.validRrCount.toString(), g["validRrCount"])
        assertEquals(800.0, g.getValue("medianRrMs").toDouble(), 25.0)
        assertFalse(line.contains(wall.toString()))
        assertFalse(line.contains("["))
        assertTrue(line.length <= 1024)
    }

    @Test fun realPostLockFaultsNeverBecomeShortSavedRecords(): Unit = runBlocking {
        for ((fault, cause) in listOf(
            Fault.LEAD to EcgDiagCause.LEAD_OFF,
            Fault.JUMP to EcgDiagCause.SIGNAL_INTERRUPTED,
            Fault.RAIL to EcgDiagCause.RAILS,
            Fault.TIMING to EcgDiagCause.TIMING,
        )) {
            val d = EcgAttemptDiagnostics(0L)
            try {
                capture(fault, d)
                fail("fault $fault must not export any record")
            } catch (failure: SessionIssue) {
                assertEquals(fault.name, cause, failure.ecgCause)
            }
            val g = fields(d.summary(30_000L, cause, null, null))
            assertEquals("true", g["lock"])
            assertEquals("unknown", g["fallbackReason"])
            assertEquals("not_evaluated", g["bpmStatus"])
        }
    }

    @Test fun permissionRevocationBeforeNormalEndCannotRescueQualifiedFallback(): Unit = runBlocking {
        val d = EcgAttemptDiagnostics(0L)
        try {
            capture(Fault.PERMISSION, d)
            fail("revoked permission must not export a qualified partial recording")
        } catch (failure: HealthClientException) {
            assertEquals(HealthFailure.PERMISSION_DENIED, failure.reason)
        }
        val g = fields(d.summary(30_000L, EcgDiagCause.PERMISSION, null, null))
        assertEquals("true", g["lock"])
        assertEquals("14170", g["acceptedPoints"])
        assertEquals("unknown", g["fallbackReason"])
        assertEquals("not_evaluated", g["bpmStatus"])
    }
}
