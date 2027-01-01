package com.gw7.netbridge.health.measure

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.diagnostics.WearDiagnosticLog
import com.gw7.netbridge.R
import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.ipc.HealthFailure
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.TrackerUserProfile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import com.gw7.netbridge.health.sync.HealthRecord
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

internal enum class Measure(val key: String, val title: String, val seconds: Int, val tracker: String? = null) {
    HEART("heartRate","Heart rate",45,HealthTrackers.HEART_RATE_CONTINUOUS),
    VARIABILITY("hrv","Stress / HRV",60,HealthTrackers.HEART_BEAT_CONTINUOUS),
    BREATHING("breathing","Guided breathing",60),
    OXYGEN("spo2","Blood oxygen",30,HealthTrackers.SPO2_ON_DEMAND),
    TEMPERATURE("skinTemp","Wrist temperature",30,HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND),
    BODY("bia","Body composition",45,HealthTrackers.BIA_ON_DEMAND),
    ECG("ecg","ECG trace",30,HealthTrackers.ECG_ON_DEMAND),
    RUN("sweatLoss","Run sweat loss",0,HealthTrackers.SWEAT_LOSS),
    STRESS("stress","Experimental stress",60,HealthTrackers.HEART_BEAT_CONTINUOUS),
    MFBIA("mfbia","Multi-frequency BIA",45,HealthTrackers.MFBIA_ON_DEMAND);

    fun supported(capabilities: Set<String>) = this == BREATHING || tracker in capabilities || (this == MFBIA && HealthTrackers.MF_BIA_ON_DEMAND in capabilities)
    fun resolve(capabilities: com.gw7.netbridge.health.ipc.HealthCapabilities): String? =
        if (this in setOf(VARIABILITY, STRESS) && HealthTrackers.HEART_RATE_CONTINUOUS in capabilities.samsung) HealthTrackers.HEART_RATE_CONTINUOUS else tracker?.takeIf { supported(capabilities.all) }
    // A spot BPM needs neither IBI nor an exclusive vendor tracker. Select this route
    // before checking grants, not as a retry after a permission or policy denial.
    fun sessionCapabilities(caps: HealthCapabilities): HealthCapabilities =
        if (this == HEART && HealthTrackers.HEART_RATE_CONTINUOUS in caps.public)
            caps.copy(samsung = caps.samsung - HealthTrackers.HEART_RATE_CONTINUOUS)
        else caps
    companion object { val primary = entries.filter { it != STRESS && it != MFBIA } }

}

internal data class Progress(
    val guidance: String, val remaining: Int, val fraction: Float,
    val ecgSamplesMv: List<Float> = emptyList(), val ecgBpm: Double? = null,
)

internal enum class EcgDiagCause {
    UNKNOWN, SAVED, RECORD_READY, CANCELLED, ON_PAUSE, SCREEN_OFF, DEVICE_LOCKED,
    CONSENT, PERMISSION, SDK_POLICY, SENSOR_UNAVAILABLE, SENSOR_FAILURE, SERVICE_DISCONNECTED,
    BUSY, PACKET_LAYOUT, SOURCE, TIMING, SENSOR_GAP, BUFFER, LEAD_OFF, SEQUENCE, RAILS,
    CALIBRATION, SIGNAL_INTERRUPTED, SQI_FAIL, SHORT_DATA, TIMEOUT, STORAGE
}

internal class SessionIssue(val display: String, val ecgCause: EcgDiagCause? = null) : Exception(display)

internal fun HealthClientException.messageResource(): Int = when (reason) {
    HealthFailure.PERMISSION_DENIED -> R.string.health_feature_permission_denied
    HealthFailure.SDK_POLICY_ERROR -> R.string.wear_measure_samsung_policy_guidance
    HealthFailure.BUSY -> R.string.wear_measure_issue_stress_busy
    HealthFailure.TIMEOUT -> R.string.wear_measure_issue_timeout
    HealthFailure.UNSUPPORTED_TRACKER, HealthFailure.SENSOR_UNAVAILABLE -> R.string.wear_measure_not_exposed
    HealthFailure.SERVICE_DISCONNECTED -> R.string.wear_measure_issue_sensor_stopped
    HealthFailure.PROTOCOL_ERROR, HealthFailure.SENSOR_FAILURE -> R.string.wear_measure_issue_too_many_updates
}

internal fun ecgFailureCode(e: com.gw7.netbridge.health.ipc.HealthClientException): EcgDiagCause =
    when (e.reason) {
        com.gw7.netbridge.health.ipc.HealthFailure.PERMISSION_DENIED -> EcgDiagCause.PERMISSION
        com.gw7.netbridge.health.ipc.HealthFailure.SDK_POLICY_ERROR -> EcgDiagCause.SDK_POLICY
        com.gw7.netbridge.health.ipc.HealthFailure.SENSOR_UNAVAILABLE,
        com.gw7.netbridge.health.ipc.HealthFailure.UNSUPPORTED_TRACKER -> EcgDiagCause.SENSOR_UNAVAILABLE
        com.gw7.netbridge.health.ipc.HealthFailure.SENSOR_FAILURE -> EcgDiagCause.SENSOR_FAILURE
        com.gw7.netbridge.health.ipc.HealthFailure.SERVICE_DISCONNECTED -> EcgDiagCause.SERVICE_DISCONNECTED
        com.gw7.netbridge.health.ipc.HealthFailure.BUSY -> EcgDiagCause.BUSY
        com.gw7.netbridge.health.ipc.HealthFailure.TIMEOUT -> EcgDiagCause.TIMEOUT
        // Compare only fixed internal labels; never print exception contents.
        com.gw7.netbridge.health.ipc.HealthFailure.PROTOCOL_ERROR -> when (e.message) {
            "ECG delivery interrupted. Nothing was saved. Retry." -> EcgDiagCause.BUFFER
            "ECG timing changed. Nothing was saved. Retry." -> EcgDiagCause.TIMING
            else -> EcgDiagCause.PACKET_LAYOUT
        }
    }

/** Opt-in attempt-local aggregates; no individual voltages, waveform, IDs,
 * absolute timestamps or BPM are logged. */
internal class EcgAttemptDiagnostics(private val startedMs: Long) {
    private val diagnosticGeneration = WearDiagnosticLog.healthGeneration()
    private class Receipt(val at: Long) {
        var count = 0
        var mvCount = 0
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        var mean = 0.0
        var m2 = 0.0
        fun add(mv: Double?) {
            count++
            if (mv == null) return
            mvCount++
            min = minOf(min, mv)
            max = maxOf(max, mv)
            val delta = mv - mean
            mean += delta / mvCount
            m2 += delta * (mv - mean)
        }
    }
    private val receipts = java.util.ArrayDeque<Receipt>()
    private var received = 0
    private var packets = 0
    private var lastReceipt: Long? = null
    private var lastPacket: Long? = null
    private var maxPause: Long? = null
    private var leadStart: Long? = null
    private var lastOffSeq: Int? = null
    private var lastOffAt: Long? = null
    private var offHeaders = 0
    private var maxOffSpan = 0L
    private var accepted = 0
    private var maxContiguous = 0
    private var lockAcquired = false
    private var lastReject = EcgDiagCause.UNKNOWN
    private var rejectionCount = 0
    private data class Gate(val name: String, val value: Double?, val threshold: Double?)
    private var failureGate: Gate? = null
    private var timingFailureGate: Gate? = null
    private data class Selection(val reason: String, val available: Int, val required: Int)
    private var fallback: Selection? = null
    private var bpmSummary: EcgBpmSummary? = null
    private var finalSignalQuality: EcgSignalQuality? = null
    private var finalBadSqiPct: Double? = null
    private var durationSec: Int? = null
    private var nominalHz: Int? = null
    private var outcome = EcgDiagCause.UNKNOWN
    private var interactive: Boolean? = null
    private var resumed: Boolean? = null
    private var logged = false

    private fun receipt(now: Long): Receipt? {
        if (now < startedMs || lastReceipt?.let { now < it } == true) return null
        lastReceipt = now
        while (receipts.isNotEmpty() && now - receipts.first.at > 2_000L) receipts.removeFirst()
        return receipts.peekLast()?.takeIf { it.at == now }
            ?: Receipt(now).also { receipts.addLast(it) }
    }
    private fun sample(bucket: Receipt, p: SensorSample) {
        received = (received + 1).coerceAtMost(100_000)
        val mv = if (p.source == SensorSource.SAMSUNG && p.trackerType == HealthTrackers.ECG_ON_DEMAND)
            p.values.firstOrNull()?.floatValue?.takeIf { it.isFinite() && it != -9999f }?.toDouble() else null
        bucket.add(mv)
    }
    private fun header(p: SensorSample?, now: Long) {
        packets = (packets + 1).coerceAtMost(100_000)
        lastPacket?.let { maxPause = maxOf(maxPause ?: 0L, now - it) }
        lastPacket = now
        val lead = p?.takeIf { it.source == SensorSource.SAMSUNG && it.trackerType == HealthTrackers.ECG_ON_DEMAND }
            ?.values?.getOrNull(2)?.intValue
        val seq = p?.values?.getOrNull(3)?.intValue
        if (lead == null || lead <= 0 || seq == null || seq !in 0..255) {
            leadStart = null; lastOffSeq = null; lastOffAt = null
            return
        }
        offHeaders++
        if (lastOffSeq?.let { (it + 1) % 256 == seq } != true ||
            lastOffAt?.let { now - it <= 100 } != true) leadStart = now
        maxOffSpan = maxOf(maxOffSpan, now - (leadStart ?: now))
        lastOffSeq = seq; lastOffAt = now
    }
    @Synchronized fun observeBatch(points: List<SensorSample>, receivedAtMs: Long) {
        val b = receipt(receivedAtMs) ?: return
        header(points.firstOrNull(), receivedAtMs)
        for (p in points) sample(b, p)
    }
    @Synchronized fun observe(point: SensorSample, receivedAtMs: Long) {
        val b = receipt(receivedAtMs) ?: return
        if (point.values.getOrNull(2)?.intValue?.let { it >= 0 } == true) header(point, receivedAtMs)
        sample(b, point)
    }
    @Synchronized fun accepted(count: Int, locked: Boolean) {
        accepted = count.coerceAtLeast(0)
        maxContiguous = maxOf(maxContiguous, accepted)
        lockAcquired = lockAcquired || locked
    }
    @Synchronized fun rejected(code: EcgDiagCause, count: Int) {
        maxContiguous = maxOf(maxContiguous, count)
        lastReject = code
        rejectionCount++
    }
    @Synchronized fun gate(name: String, value: Double?, threshold: Double?) {
        if (failureGate == null && name.length <= 80 &&
            name.matches(Regex("(native30|native25|native27|legacy250|fallback)(\\.[A-Za-z0-9_]+){1,4}"))) {
            failureGate = Gate(name, value?.takeIf { it.isFinite() }, threshold?.takeIf { it.isFinite() })
        }
    }
    /** First terminal timing failure only; callers must exclude recoverable warm-up resets. */
    @Synchronized fun timingGate(name: String, value: Double, threshold: Double) {
        if (!logged && timingFailureGate == null && value.isFinite() && threshold.isFinite() &&
            name.length <= 80 && name.matches(Regex("(collector|freshness|producer)(\\.[A-Za-z0-9_]+){1,3}"))) {
            timingFailureGate = Gate(name, value, threshold)
        }
    }
    /** Actual final path selection, not a provisional quality check. */
    @Synchronized fun fallbackSelection(reason: String, availablePoints: Int, requiredPoints: Int) {
        if (logged || fallback != null || requiredPoints != 15_000 || availablePoints !in 0..requiredPoints) return
        when (reason) {
            "full_contiguous_window",
            "insufficient_contiguous_samples_at_normal_end",
            "partial_tail_excluded_at_normal_end",
            "insufficient_for_fallback",
            "insufficient_for_fallback_after_partial_tail" ->
                fallback = Selection(reason, availablePoints, requiredPoints)
        }
    }
    /** Only the final selected waveform; never a provisional candidate. */
    @Synchronized fun qualityEvaluated(quality: EcgSignalQuality?, badSqiPct: Double?) {
        if (logged) return
        finalSignalQuality = quality
        finalBadSqiPct = badSqiPct?.takeIf { it.isFinite() && it in 0.0..100.0 }
    }
    @Synchronized fun recordReady(seconds: Int, hz: Int, bpmSummary: EcgBpmSummary? = null) {
        // Only the selected final waveform contributes a BPM summary; never
        // an intermediate 27-second preflight or a rejected attempt.
        this.bpmSummary = bpmSummary
        durationSec = seconds; nominalHz = hz; outcome = EcgDiagCause.RECORD_READY
    }
    @Synchronized fun reason(code: EcgDiagCause) {
        if (code != EcgDiagCause.CANCELLED || outcome == EcgDiagCause.UNKNOWN ||
            outcome == EcgDiagCause.RECORD_READY) outcome = code
    }
    @Synchronized fun context(interactive: Boolean?, resumed: Boolean?) {
        this.interactive = interactive; this.resumed = resumed
    }
    private fun format(v: Double?): String =
        v?.takeIf { it.isFinite() }?.let { String.format(java.util.Locale.ROOT, "%.6g", it) } ?: "unknown"
    private fun boundedCount(v: Int?): String = v?.takeIf { it in 0..16_000 }?.toString() ?: "unknown"
    private fun boundedMetric(v: Double?, minimum: Double, maximum: Double): String =
        format(v?.takeIf { it.isFinite() && it in minimum..maximum })
    private fun bpmStatus(s: EcgBpmSummary?): String = when (s?.bpmStatus) {
        "available" -> "available"
        "withheld" -> "withheld"
        else -> "not_evaluated"
    }
    private fun bpmReason(s: EcgBpmSummary?): String = when (val reason = s?.bpmRejectReason) {
        "none", "insufficient_clean_candidates", "dominant_polarity", "dominant_morphology",
        "insufficient_adjacent_pairs", "insufficient_valid_rr", "insufficient_coverage",
        "rate_out_of_range" -> reason
        else -> "unknown"
    }
    private fun label(c: EcgDiagCause) = c.name.lowercase(java.util.Locale.ROOT)
    @Synchronized fun summary(nowMs: Long, cause: EcgDiagCause, interactive: Boolean?, resumed: Boolean?): String {
        val elapsed = (nowMs - startedMs).coerceAtLeast(0)
        val recent = receipts.filter { nowMs - it.at in 0..2_000L }.sumOf { it.count }
        val receiptHz = if (elapsed == 0L) null else recent * 1000.0 / minOf(2_000L, elapsed)
        val latest = lastReceipt
        // Last second of voltage receipts, with its age at termination.
        val voltage = if (latest == null) emptyList() else receipts.filter { latest - it.at in 0..1_000L && it.mvCount > 0 }
        var n = 0
        var avg = 0.0
        var m2 = 0.0
        for (v in voltage) {
            val joined = n + v.mvCount
            val delta = v.mean - avg
            m2 += v.m2 + delta * delta * n.toDouble() * v.mvCount / joined
            avg += delta * v.mvCount / joined
            n = joined
        }
        val allow = n >= 16 // do not expose near-individual values from tiny windows
        val min = if (allow) voltage.minOf { it.min } else null
        val max = if (allow) voltage.maxOf { it.max } else null
        val std = if (allow) kotlin.math.sqrt((m2 / n).coerceAtLeast(0.0)) else null
        val g = failureGate
        // Never attach a timing criterion to a different terminal cause.
        val t = timingFailureGate.takeIf { cause == EcgDiagCause.TIMING }
        // In production only SAVED is a persisted result; RECORD_READY is the
        // equivalent final result boundary for direct session tests.
        val b = bpmSummary.takeIf { cause == EcgDiagCause.SAVED || cause == EcgDiagCause.RECORD_READY }
        val f = fallback
        val showQuality = cause in setOf(EcgDiagCause.SAVED, EcgDiagCause.RECORD_READY, EcgDiagCause.SQI_FAIL)
        val q = finalSignalQuality.takeIf { showQuality }
        val badPct = finalBadSqiPct.takeIf { showQuality }
        return buildString {
            append("cause=" + label(cause) + " lastReject=" + label(lastReject) + " rejects=" + rejectionCount + " elapsedMs=" + elapsed)
            append(" receivedPoints=" + received + " receivedPackets=" + packets + " acceptedPoints=" + accepted + " maxContiguous=" + maxContiguous + " lock=" + lockAcquired)
            append(" recent2sPoints=" + recent + " transportReceiptHz=" + format(receiptHz) + " maxReceiptPacketPauseMs=" + (maxPause ?: "unknown"))
            append(" leadOffHeaders=" + offHeaders + " leadOffObservedSpanMs=" + (if (offHeaders > 0) maxOffSpan else "unknown"))
            append(" lastMv1sCount=" + n + " lastMv1sEndAgeMs=" + (latest?.let { (nowMs-it).coerceAtLeast(0) } ?: "unknown"))
            append(" mvMin=" + format(min) + " mvMax=" + format(max) + " mvMean=" + format(if (allow) avg else null) + " mvStd=" + format(std))
            append(" gate=" + (g?.name ?: "unknown") + " gateValue=" + format(g?.value) + " gateThreshold=" + format(g?.threshold))
            append(" timingGate=" + (t?.name ?: "unknown") + " timingValue=" + format(t?.value) + " timingThreshold=" + format(t?.threshold))
            append(" fallbackReason=" + (f?.reason ?: "unknown") + " fallbackAvailablePoints=" + (f?.available ?: "unknown") + " fallbackRequiredPoints=" + (f?.required ?: "unknown"))
            append(" signalQuality=" + (q?.name?.lowercase(java.util.Locale.ROOT) ?: "unknown") + " badSqiPct=" + format(badPct))
            append(" bpmStatus=" + bpmStatus(b) + " bpmRejectReason=" + bpmReason(b))
            append(" candidates=" + boundedCount(b?.candidates) + " sqiKept=" + boundedCount(b?.sqiKept) + " polarityMorphKept=" + boundedCount(b?.polarityMorphKept))
            append(" adjacentPairs=" + boundedCount(b?.adjacentPairs) + " validRrCount=" + boundedCount(b?.validRrCount))
            append(" medianRrMs=" + boundedMetric(b?.medianRrMs, 250.0, 2000.0) + " rrSpreadPct=" + boundedMetric(b?.rrSpreadPct, 0.0, 700.0) + " dominantPolarityRatio=" + boundedMetric(b?.dominantPolarityRatio, 0.5, 1.0))
            append(" durationSec=" + (durationSec ?: "unknown") + " nominalHz=" + (nominalHz ?: "unknown") + " interactive=" + (interactive ?: "unknown") + " resumed=" + (resumed ?: "unknown") + " ambient=unknown")
        }
    }
    @Synchronized fun logOnce(nowMs: Long, fallback: EcgDiagCause) {
        if (logged) return
        logged = true
        runCatching {
            val text = summary(nowMs, if (outcome == EcgDiagCause.UNKNOWN) fallback else outcome, interactive, resumed)
            WearDiagnosticLog.ecgAggregate(text, diagnosticGeneration)
            Log.i("LoxisEcgDiag", text)
        }
        receipts.clear()
    }
}

/** Bounded accumulator for measured heart rates and genuine beat intervals. */
internal class SpotCollector(
    private val kind: Measure,
    private val startUtc: Long,
    private val expectedStressTracker: String? = null,
    private val displayContext: Context? = null,
) {
    private fun txt(resId: Int, fallback: String, vararg args: Any): String =
        displayContext?.let { if (args.isEmpty()) it.getString(resId) else it.getString(resId, *args) } ?: fallback
    var source = SensorSource.WEAR
        private set
    private var first: Long? = null
    private var last: Long? = null
    private var lastClean: Long? = null
    private var heartLastObserved: Long? = null
    private var stressLastObserved: Long? = null
    private var stressReportSource: SensorSource? = null
    private var stressIntervalMs = 0L
    private var stressPublicBeats = 0L
    private var stressDurationDebtMs = 0L
    private var stressLastIntervalReportMs = startUtc
    private val pulses = ArrayList<Int>()
    private val intervals = ArrayList<Int?>()
    private val flagCounts = sortedMapOf<Int, Int>()
    private val accCounts = sortedMapOf<Int, Int>()
    private var badBeats = 0
    private var gapBreaks = 0
    var beatCount = 0
        private set
    private var interrupted = false
    private var rawBeatsSeen = false
    var warmupCleanStreak = 0
        private set
    var badBeatStreak = 0
        private set
    var lockElapsed: Long? = null
        private set
    var liveBpm: Int? = null
        private set
    var lastStatus: Int? = null
        private set
    private fun recordFlag(flag: Int?) {
        if (flag == null) return
        flagCounts[flag] = (flagCounts[flag] ?: 0) + 1
    }
    private fun recordAcc(acc: Int?) {
        if (acc == null) return
        accCounts[acc] = (accCounts[acc] ?: 0) + 1
    }
    private fun compactCounts(counts: Map<Int, Int>): String =
        if (counts.isEmpty()) "none" else counts.entries.joinToString("/") { "${it.key}:${it.value}" }
    fun telemetrySummary(endUtc: Long): String {
        val diag = Intervals.diagnose(intervals)
        val spanMs = if (first != null && lastClean != null) lastClean!! - first!! else 0L
        return "clean=${diag.kept}, bad=$badBeats, out=${diag.outliers}, pairs=${diag.pairs}, gaps=$gapBreaks, spanMs=$spanMs, endLagMs=${lastClean?.let { endUtc - it } ?: -1L}, flags=${compactCounts(flagCounts)}, acc=${compactCounts(accCounts)}"
    }
    fun warmupHint(elapsedSec: Long): String = liveBpm?.let {
        txt(R.string.wear_measure_hint_bpm_waiting_beats, "$it bpm · Waiting for beats…", it)
    } ?: when {
        lastStatus == null -> txt(R.string.wear_measure_hint_starting, "Starting sensor…")
        lastStatus == -999 -> txt(R.string.wear_measure_hint_busy, "Sensor busy with another app")
        lastStatus == -8 || lastStatus == -10 -> txt(R.string.wear_measure_hint_snug, "Adjust watch snugly against skin")
        lastStatus == -2 || lastStatus == -3 -> txt(R.string.wear_measure_hint_hold_still, "Hold wrist still")
        warmupCleanStreak == 1 -> txt(R.string.wear_measure_hint_signal_one_beat, "Signal found · 1 beat…")
        warmupCleanStreak > 1 -> txt(R.string.wear_measure_hint_signal_beats, "Signal found · $warmupCleanStreak beats…", warmupCleanStreak)
        rawBeatsSeen -> txt(R.string.wear_measure_hint_stabilizing, "Signal found · stabilizing…")
        lastStatus == 0 -> txt(R.string.wear_measure_hint_preparing, "Preparing sensor…")
        lastStatus == 1 -> txt(R.string.wear_measure_hint_waiting_beats, "Signal found · waiting for beats…")
        else -> txt(R.string.wear_measure_hint_warming_up, "Warming up sensor… hold wrist still")
    }
    fun stressNoLockMessage(): String = when {
        lastStatus == -999 -> txt(R.string.wear_measure_issue_stress_busy, "Beat sensor is busy. Close other measurements and try again.")
        liveBpm != null || rawBeatsSeen -> txt(R.string.wear_measure_issue_stress_no_ibi, "No reliable beat-to-beat intervals. Rest your wrist and retry. Pulse alone cannot estimate stress.")
        else -> txt(R.string.wear_measure_issue_stress_no_signal, "No reliable beat signal. Wear the watch snugly, keep still and try again.")
    }
    // Check the exact decoded variable-length IBI/accuracy vector. A truncated
    // report is not a shorter clean report; bogus/missing values must not alter HRV.
    private fun stressPacketDuration(s: SensorSample): Long? {
        val v = s.values
        val n = v.getOrNull(3)?.intValue ?: return null
        if (v.size < 4 || (v.size - 4) % 2 != 0 || n != (v.size - 4) / 2) return null
        if (s.source == SensorSource.WEAR && n > 1) return null // one actual public peak interval/report
        var duration = 0L
        repeat(n) { i ->
            val ibi = v[4 + 2 * i].intValue ?: return null
            if (v[5 + 2 * i].intValue == null) return null
            // Bad-accuracy but plausible RR still consumes real time. Zero and
            // out-of-range sentinel durations cannot establish any measured time.
            if (ibi in 300..2000) duration += ibi
        }
        return duration
    }

    private fun acceptStressDuration(s: SensorSample, elapsed: Long, packetMs: Long): Boolean {
        if (packetMs == 0L) return true // an empty tick can precede a genuine batched IBI report
        // TYPE_HEART_BEAT intervals are rounded independently to integer ms;
        // allow at most half a millisecond per actual reported interval + 2 ms
        // for the two endpoint quantizations (never a seconds-sized allowance).
        val slack = if (s.source == SensorSource.SAMSUNG) 3_000L else 2L + (stressPublicBeats + 2L) / 2L
        val age = (startUtc + elapsed - s.timestampMs).coerceAtLeast(0)
        val delta = s.timestampMs - stressLastIntervalReportMs
        // One bounded phase/clock allowance, not 3 s of additional IBI time per
        // report. Samsung HR has report-phase and 300..2000 ms beat-edge jitter;
        // a real delayed batch may aggregate intervals at its first data point.
        // Public peak timestamps get only small integer-ms rounding tolerance.
        val debt = (stressDurationDebtMs + packetMs - delta).coerceAtLeast(0)
        val allowedDebt = slack + if (s.source == SensorSource.SAMSUNG) age else 0L
        if (stressIntervalMs + packetMs > elapsed + slack || debt > allowedDebt) return false
        stressIntervalMs += packetMs
        if (s.source == SensorSource.WEAR) stressPublicBeats++
        stressDurationDebtMs = debt
        stressLastIntervalReportMs = s.timestampMs
        return true
    }

    private fun rejectStressPacket(reason: String) {
        if (lockElapsed != null) throw SessionIssue(txt(R.string.wear_measure_issue_lost_signal, "$reason Nothing was saved. Keep your wrist still and retry."))
        // Initialization can contain malformed/unusable packets. They contribute
        // no beats and do not immediately abort the user's bounded acquisition.
        warmupCleanStreak = 0
        liveBpm = null
        rawBeatsSeen = true
        interrupted = true
    }

    fun add(s: SensorSample, elapsed: Long) {
        val t = s.timestampMs
        val status = s.values.getOrNull(2)?.intValue
        if (kind == Measure.HEART) {
            // A manual spot cannot reuse a buffered pre-session value or restore a
            // lock with a reordered report after a newer loss of contact.
            val age = startUtc + elapsed - t
            // The public decoder maps elapsed time to this watch's clock. Allow a
            // small margin for thread-switch / NTP jitter; the vendor clock can differ by seconds.
            val aheadTolerance = if (s.source == SensorSource.WEAR) 500L else 5_000L
            if (s.trackerType != kind.tracker || t < startUtc || age !in -aheadTolerance..5_000L ||
                t < (heartLastObserved ?: -1L)) return
            val bpm = s.values.firstOrNull()?.intValue?.takeIf { status == 1 && it in 20..250 }
            if (t == heartLastObserved && bpm != null) return
            heartLastObserved = t
            lastStatus = status
            val prior = last
            if (bpm == null || (prior != null && t - prior > 5_000)) {
                pulses.clear()
                first = null
                last = null
                lockElapsed = null
                liveBpm = null
            }
            if (bpm == null) return
            if (pulses.size >= 512) throw SessionIssue(txt(R.string.wear_measure_issue_too_many_updates, "Too many sensor updates. Nothing was saved."))
            pulses.add(bpm)
            liveBpm = bpm
            if (first == null) first = t
            if (lockElapsed == null) lockElapsed = elapsed
            last = t
            source = s.source
            return
        }
        if (kind == Measure.STRESS) {
            // Only an actual supported IBI route may supply the stress capture.
            // A BPM-only tick or another source cannot create or augment a window.
            val expectedType = if (s.source == SensorSource.WEAR) HealthTrackers.HEART_BEAT_CONTINUOUS
                else HealthTrackers.HEART_RATE_CONTINUOUS
            if (s.trackerType != expectedType || expectedStressTracker?.let { it != s.trackerType } == true ||
                stressReportSource?.let { it != s.source } == true) return
            val age = startUtc + elapsed - t
            if (t < startUtc) return
            if (s.source == SensorSource.WEAR) {
                if (age !in -500L..5_000L) return
            } else if (age !in -500L..20_000L) return
            val previous = stressLastObserved
            // Even during warmup, duplicates cannot count as new beats. At equal
            // timestamps a loss-of-contact report may retract a positive status.
            if (previous != null && (t < previous || t == previous &&
                    (status == 1 || status == 0 || lastStatus !in setOf(0, 1)))) return
            stressReportSource = s.source
            stressLastObserved = t
        }
        if ((s.trackerType != kind.tracker && !(kind in setOf(Measure.VARIABILITY, Measure.STRESS) &&
                s.source == SensorSource.SAMSUNG && s.trackerType == HealthTrackers.HEART_RATE_CONTINUOUS)) ||
            t < startUtc - 5_000 || t > startUtc + elapsed + 5_000 ||
            (kind != Measure.STRESS && t <= (last ?: -1L))) return
        lastStatus = status
        if (kind in setOf(Measure.VARIABILITY, Measure.STRESS)) {
            if (lockElapsed != null) recordFlag(status)
        }
        if (status != 1 && status != 0) {
            if (kind == Measure.STRESS) liveBpm = null
            if (lockElapsed == null) {
                liveBpm = null
                warmupCleanStreak = 0
            } else {
                badBeatStreak++
                last = s.timestampMs
            }
            interrupted = true
            return
        }
        if (kind == Measure.STRESS) {
            val packetMs = stressPacketDuration(s)
                ?: return rejectStressPacket("The watch sent incomplete beat data.")
            if (!acceptStressDuration(s, elapsed, packetMs))
                return rejectStressPacket("Beat intervals did not fit the measured session time.")
        }
        source = s.source
        val lastAt = lastClean ?: last
        when (kind) {
            Measure.VARIABILITY, Measure.STRESS -> {
                val values = SamsungMeasurements.intervals(s)
                val rawCount = s.values.getOrNull(3)?.intValue ?: 0
                val cleanCount = values.count { it != null }
                // Skip out-of-range beats from rawIntervalSum and reject acc != 0 (Samsung ERROR=-1 / missing=500).
                val v = s.values
                val n = (v.getOrNull(3)?.intValue ?: 0).coerceIn(0, ((v.size - 4).coerceAtLeast(0)) / 2)
                var rawIntervalSum = 0
                val filteredValues = ArrayList<Int?>(n)
                val batchAccs = ArrayList<Int>(n)
                for (k in 0 until n) {
                    val ibi = v[4 + 2 * k].intValue
                    val acc = v[5 + 2 * k].intValue
                    if (ibi == null || ibi == 0) continue
                    if (acc != null) batchAccs.add(acc)
                    if (ibi in 300..2000) rawIntervalSum += ibi
                    filteredValues.add(ibi.takeIf { it in 300..2000 && acc == 0 })
                }
                if (lockElapsed == null) {
                    if (rawCount > 0) rawBeatsSeen = true
                    s.values.firstOrNull()?.intValue?.takeIf { status == 1 && it in 20..250 }?.let { liveBpm = it }
                    for (ibi in filteredValues) {
                        if (ibi != null) warmupCleanStreak++ else warmupCleanStreak = 0
                    }
                    // Lock on status=1 with a clean beat (or empty 1s tick with live BPM after a clean beat),
                    // or after 2 consecutive clean status=0 IBIs (avoiding lock on a single stray warmup beat).
                    val canLock = (status == 1 && (cleanCount > 0 || (liveBpm != null && filteredValues.isEmpty() && warmupCleanStreak >= 1))) ||
                        (status == 0 && warmupCleanStreak >= 2)
                    if (!canLock) return
                    recordFlag(status)
                } else {
                    // Already locked: ignore empty/zero-beat ticks and allow brief flag=0 dips with clean IBIs.
                    if (filteredValues.isEmpty()) {
                        s.values.firstOrNull()?.intValue?.takeIf { it in 20..250 }?.let { liveBpm = it }
                        if (lastAt != null && s.timestampMs - lastAt > 3_500L) interrupted = true
                        return
                    }
                    if (status == 0 && cleanCount == 0) {
                        batchAccs.forEach(::recordAcc)
                        badBeats += filteredValues.size
                        badBeatStreak += filteredValues.size
                        interrupted = true
                        last = s.timestampMs
                        if (intervals.lastOrNull() != null) intervals.add(null)
                        return
                    }
                }
                batchAccs.forEach(::recordAcc)
                // Wear timestamps individual peaks. Samsung timestamps a report which
                // can contain zero or several beats, with up to a beat of phase jitter or batching delay.
                val good = filteredValues.filterNotNull()
                val gap = if (lastAt == null) false else {
                    val delta = s.timestampMs - lastAt
                    if (s.source == SensorSource.WEAR) kotlin.math.abs(delta - good.sum()) > 10
                    else delta > maxOf(rawIntervalSum, good.sum()) + 3_500L
                }
                if ((interrupted || gap) && intervals.lastOrNull() != null) {
                    if (gap && !interrupted) gapBreaks++
                    intervals.add(null)
                }
                interrupted = false
                if (intervals.size + filteredValues.size > 512) throw SessionIssue(txt(R.string.wear_measure_issue_too_many_updates, "Too many sensor updates. Nothing was saved."))
                beatCount += good.size
                for (ibi in filteredValues) {
                    if (ibi == null) { badBeats++; badBeatStreak++ } else badBeatStreak = 0
                }
                s.values.firstOrNull()?.intValue?.takeIf { it in 20..250 }?.let { liveBpm = it }
                intervals.addAll(filteredValues)
                if (good.isNotEmpty()) lastClean = s.timestampMs
                else if (intervals.lastOrNull() != null && lastClean != null && s.timestampMs - lastClean!! > 3_500L) {
                    interrupted = true
                }
            }
            else -> return
        }
        if (lockElapsed == null) {
            lockElapsed = elapsed
            if (kind in setOf(Measure.VARIABILITY, Measure.STRESS)) {
                runCatching {
                    Log.d("LoxisStress", "${kind.key} lock elapsedMs=$elapsed bpm=${liveBpm ?: -1} status=${lastStatus ?: -1} beats=$beatCount")
                }
            }
        }
        if (first == null) first = s.timestampMs
        last = s.timestampMs
    }

    // TYPE_HEART_RATE is on-change: one fresh, contact-qualified hardware BPM is
    // a measured spot reading. Silence isn't additional evidence or an interval.
    val heartReady: Boolean get() = kind == Measure.HEART && liveBpm != null && pulses.isNotEmpty()
    fun hasValidIntervals(): Boolean = Intervals.analyze(intervals) != null
    fun recordedEnd(endUtc: Long): Long = if (kind == Measure.HEART) last?.coerceIn(startUtc, endUtc) ?: endUtc else endUtc

    fun finish(endUtc: Long): Pair<Long, Map<String, Double>> {
        val a = first ?: throw SessionIssue(txt(R.string.wear_measure_issue_no_reliable_reading, "No reliable reading. Adjust the watch and try again."))
        val b = last ?: throw SessionIssue(txt(R.string.wear_measure_issue_no_reliable_reading, "No reliable reading."))
        val endLagMax = if (kind in setOf(Measure.VARIABILITY, Measure.STRESS)) 20_000L else 6_000L
        if (endUtc-b !in -5000L..endLagMax) throw SessionIssue(txt(R.string.wear_measure_issue_lost_signal, "Lost the sensor signal. Nothing was saved."))
        // A Samsung batch's first report time need not be the beginning of its
        // intervals. Use actual manual-session bounds rather than inventing a
        // back-projected start or claiming an interval window shorter than it is.
        val start = when (kind) {
            Measure.STRESS -> startUtc
            Measure.HEART -> a.coerceIn(startUtc, endUtc)
            else -> maxOf(startUtc, a)
        }
        return start to when (kind) {
            Measure.HEART -> {
                if (!heartReady) throw SessionIssue(txt(R.string.wear_measure_issue_too_few_hr, "Too few heart-rate samples. Nothing was saved."))
                val sorted = pulses.sorted()
                mapOf("bpm" to sorted[(sorted.size-1)/2].toDouble()) // an actually observed BPM
            }
            Measure.VARIABILITY, Measure.STRESS -> {
                val diag = Intervals.diagnose(intervals)
                val cleanEnd = lastClean ?: b
                val spanOk = cleanEnd - a >= 25_000L || diag.goodSumMs >= 25_000
                val h = if (spanOk) Intervals.analyze(intervals) else null
                val summary = telemetrySummary(endUtc)
                runCatching { Log.d("LoxisStress", "${kind.key} finish ok=${h != null} $summary") }
                if (h == null) {
                    val flags = compactCounts(flagCounts)
                    val accs = compactCounts(accCounts)
                    throw SessionIssue(displayContext?.getString(R.string.wear_measure_issue_too_few_hr)
                        ?: "Not enough clean beats\nclean=${diag.kept} bad=$badBeats pairs=${diag.pairs}\nf=$flags a=$accs")
                }
                buildMap {
                    put("sdnnMs", h.sdnnMs)
                    put("rmssdMs", h.rmssdMs)
                    if (kind == Measure.STRESS) h.meanBpm?.takeIf { it.isFinite() && it in 30.0..200.0 }
                        ?.let { put("stressIbiMeanBpm", it) }
                }
            }
            else -> throw SessionIssue(txt(R.string.wear_measure_not_exposed, "Unsupported measurement."))
        }
    }
}

internal class MeasurementSession(
    private val samples: (String) -> Flow<SensorSample>,
    private val monotonic: () -> Long = SystemClock::elapsedRealtime,
    private val utc: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val onFlush: (suspend (String) -> Unit)? = null,
    private val ecgDiagnostic: EcgAttemptDiagnostics? = null,
    private val displayContext: Context? = null,
) {
    private var ecgVerifiedBatches = false
    private var awaitEcgRegistration: (suspend (String) -> Unit)? = null
    private var resolvedTracker: String? = null
    private var profile: TrackerUserProfile? = null
    private fun txt(resId: Int, fallback: String, vararg args: Any): String =
        displayContext?.let { if (args.isEmpty()) it.getString(resId) else it.getString(resId, *args) } ?: fallback
    constructor(client: HealthPlatformClient, caps: com.gw7.netbridge.health.ipc.HealthCapabilities?,
                resolvedTracker: String?, profile: TrackerUserProfile? = null,
                diagnostic: EcgAttemptDiagnostics? = null,
                displayContext: Context? = null) : this({ tracker ->
        kotlinx.coroutines.flow.flow {
            val route = requireNotNull(caps)
            val publicSpot = tracker == HealthTrackers.HEART_RATE_CONTINUOUS && route.samsungName(tracker) == null
            client.batchesResolved(route, tracker, profile, foregroundSpot = publicSpot).collect { batch ->
                if (tracker == HealthTrackers.ECG_ON_DEMAND) {
                    diagnostic?.observeBatch(batch.samples, SystemClock.elapsedRealtime())
                    if (batch.trackerType != tracker || batch.source != SensorSource.SAMSUNG)
                        throw SessionIssue(ecgFailureText(displayContext, R.string.wear_measure_ecg_packet_error,
                            "Unexpected ECG source. Nothing was saved. Retry."), EcgDiagCause.SOURCE)
                    EcgContactCollector.checkPacket(batch.samples, displayContext)
                }
                batch.samples.forEach { emit(it) }
            }
        }
    }, onFlush = { tracker ->
        val route = caps
        if (route != null && route.samsungName(tracker) != null && tracker.endsWith("CONTINUOUS")) {
            try { client.flush(tracker) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }, ecgDiagnostic = diagnostic, displayContext = displayContext) {
        this.resolvedTracker = resolvedTracker
        this.profile = profile
        this.awaitEcgRegistration = client::awaitRegistration
        this.ecgVerifiedBatches = true
    }

    // A single authorized registration. The producer admits whole packets and closes
    // the tracker at 30 s. Do not time out a qualified packet just because it was
    // collected (or the UI was scheduled) after the cutoff.
    private suspend fun ecg(type: String, report: (Progress) -> Unit): HealthRecord = coroutineScope {
        val capture = EcgContactCollector(ecgDiagnostic, displayContext)
        val requested = monotonic()
        val wall = utc()
        val armed = java.util.concurrent.atomic.AtomicLong(-1L)
        val lastArrival = java.util.concurrent.atomic.AtomicLong(-1L)
        val locked = java.util.concurrent.atomic.AtomicBoolean(false)
        val acquiring = java.util.concurrent.atomic.AtomicReference(capture.acquisitionTimeoutMessage)
        report(capture.progress())
        val watchdog = launch {
            awaitEcgRegistration?.let { ready ->
                try { ready(type) } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                    throw SessionIssue(ecgFailureText(displayContext, R.string.wear_measure_ecg_start_timeout,
                        "ECG sensor did not start. Nothing was saved. Retry."), EcgDiagCause.TIMEOUT)
                }
            }
            armed.compareAndSet(-1L, monotonic())
            while (true) {
                val now = monotonic()
                val elapsed = now - armed.get()
                if (!locked.get() && elapsed >= 8_000L) throw SessionIssue(acquiring.get(), EcgDiagCause.TIMEOUT)
                if (locked.get() && now - maxOf(lastArrival.get(), armed.get()) >= 3_000L)
                    throw SessionIssue(ecgFailureText(displayContext, R.string.wear_measure_ecg_sensor_gap,
                        "ECG data stopped. Nothing was saved. Retry."), EcgDiagCause.SENSOR_GAP)
                // Backstop for an unresponsive flow, NOT extra sensor-active time.
                if (elapsed >= 35_000L) throw SessionIssue(ecgFailureText(displayContext, R.string.wear_measure_ecg_finish_timeout,
                    "Could not finish reading the ECG. Nothing was saved. Retry."), EcgDiagCause.TIMEOUT)
                wait(125L)
            }
        }
        var lastShown = requested
        try {
            samples(type).firstOrNull { point ->
                // The bounded production stream can already have an ingress error
                // in flight. Observe its close cause; never save through revocation
                // or overflow just because there were enough queued points.
                val now = monotonic()
                if (!ecgVerifiedBatches) ecgDiagnostic?.observe(point, now)
                if (capture.count == EcgContactCollector.REQUIRED) return@firstOrNull false
                armed.compareAndSet(-1L, now)
                val previous = lastArrival.getAndSet(now)
                if (locked.get() && previous >= 0L && now - previous >= 3_000L)
                    throw SessionIssue(ecgFailureText(displayContext, R.string.wear_measure_ecg_sensor_gap,
                        "ECG data stopped. Nothing was saved. Retry."), EcgDiagCause.SENSOR_GAP)
                // Don't import an old trace or a replayed burst. The producer owns
                // the registration deadline. This separate consumer freshness gate
                // compares provider wall stamps with the session's wall/monotonic origin,
                // not with the observed transport inter-packet receipt spacing.
                val age = wall + (now - requested) - point.timestampMs
                val beforeRequest = point.timestampMs < wall - 20
                if (beforeRequest || age !in -100L..2_000L) {
                    when {
                        beforeRequest -> ecgDiagnostic?.timingGate("freshness.beforeRequestMs",
                            wall.toDouble() - point.timestampMs.toDouble(), 20.0)
                        age < -100L -> ecgDiagnostic?.timingGate("freshness.ageMinMs", age.toDouble(), -100.0)
                        else -> ecgDiagnostic?.timingGate("freshness.ageMaxMs", age.toDouble(), 2_000.0)
                    }
                    throw SessionIssue(ecgFailureText(displayContext, R.string.wear_measure_ecg_timing_interrupted,
                        "ECG timing did not match this session. Nothing was saved. Retry."), EcgDiagCause.TIMING)
                }
                capture.add(point)
                ecgDiagnostic?.accepted(capture.count, capture.locked)
                capture.issue?.let { throw SessionIssue(it, capture.lastDiagCause) }
                if (!locked.get()) {
                    if (capture.locked) locked.set(true)
                    else {
                        acquiring.set(capture.acquisitionTimeoutMessage)
                        if (now - armed.get() >= 8_000L) throw SessionIssue(acquiring.get(), EcgDiagCause.TIMEOUT)
                    }
                }
                if (now - lastShown >= 125L) {
                    report(capture.progress())
                    lastShown = now
                }
                val complete = capture.count == EcgContactCollector.REQUIRED
                if (complete && !ecgVerifiedBatches) watchdog.cancel()
                complete && !ecgVerifiedBatches
            }
        } finally {
            watchdog.cancelAndJoin()
        }
        // Reached only on success or a NORMAL, bounded end. Cancellation, revocation,
        // data gaps, malformed packets and stalls must never produce a short result.
        if (!capture.locked) throw SessionIssue(capture.acquisitionTimeoutMessage, EcgDiagCause.TIMEOUT)
        // The producer flow has finished (including unregister) and the watchdog
        // has stopped. Only terminal CPU-bound DSP moves off Main; cancellation
        // still prevents returning a result for storage after a revoked attempt.
        val result = withContext(Dispatchers.Default) {
            capture.finishAvailable(atKnownPacketBoundary = ecgVerifiedBatches)
        } ?: run {
            // Final packet-boundary checks can discover an unresolved timing fault.
            // Preserve that actual cause instead of classifying it as SQI or short data.
            capture.issue?.let { throw SessionIssue(it, capture.lastDiagCause) }
            throw SessionIssue(if (capture.finalSignalRejected) {
                if (capture.finalSignalDriftRejected)
                    ecgFailureText(displayContext, R.string.wear_measure_ecg_baseline_drift,
                        "Poor recording. The ECG baseline shifted too much. Nothing was saved. Retry.")
                else ecgPoorRecordingMessage(context = displayContext)
            } else displayContext?.getString(R.string.health_feature_ecg_short_data)
                ?: "Not enough usable ECG data. Nothing was saved. Rest your finger on the top button and retry.",
                if (capture.finalSignalRejected) EcgDiagCause.SQI_FAIL else EcgDiagCause.SHORT_DATA)
        }
        // Quality is deliberately applied only AFTER selecting the final native
        // window. A poor or BPM-unreliable result cannot trigger a second search
        // for a different rhythm or reach the record/store boundary.
        val rated = result.signalQuality
        val pct = result.badSqiPct
        ecgDiagnostic?.qualityEvaluated(rated, pct)
        if (result.sampleRateHz == 500 || rated != null || pct != null) {
            val validBpm = result.bpm?.let { it.isFinite() && it in 30.0..200.0 } == true
            val validQuality = pct != null && pct.isFinite() && when (rated) {
                EcgSignalQuality.GOOD -> pct >= 0.0 && pct < 10.0
                EcgSignalQuality.FAIR -> pct in 10.0..25.0
                else -> false
            }
            if (!validQuality || !validBpm || result.sampleRateHz != 500) {
                val stage = if (result.durationSec == 25) "native25" else "native30"
                when {
                    pct != null && pct.isFinite() && pct > 25.0 -> ecgDiagnostic?.gate("$stage.badSqiPct", pct, 25.0)
                    !validBpm -> ecgDiagnostic?.gate("$stage.bpmRequired", 0.0, 1.0)
                    else -> ecgDiagnostic?.gate("$stage.qualityRequired", 0.0, 1.0)
                }
                throw SessionIssue(ecgPoorRecordingMessage(pct, bpmUnavailable = !validBpm, context = displayContext), EcgDiagCause.SQI_FAIL)
            }
        }
        val record = result.record("samsung")
        ecgDiagnostic?.recordReady(result.durationSec, result.sampleRateHz, result.bpmSummary)
        record
    }

    suspend fun run(kind: Measure, breathingMinutes: Int, progress: (Progress) -> Unit): HealthRecord = coroutineScope {
        if (kind == Measure.ECG) return@coroutineScope ecg(resolvedTracker ?: HealthTrackers.ECG_ON_DEMAND, progress)
        if (kind in setOf(Measure.OXYGEN, Measure.TEMPERATURE, Measure.BODY, Measure.MFBIA)) {
            val type = resolvedTracker ?: kind.tracker!!
            val started = utc()
            val body = kind == Measure.BODY || kind == Measure.MFBIA
            if (body && profile == null) throw SessionIssue(txt(R.string.wear_measure_issue_save_profile, "Save a confirmed profile first."))
            var hint = when {
                body -> txt(R.string.wear_measure_hint_electrodes, "Touch both electrodes and keep arms apart")
                kind == Measure.OXYGEN -> txt(R.string.wear_measure_hint_oxygen_measuring, "Measuring oxygen… hold still")
                else -> txt(R.string.wear_measure_hint_measuring_still, "Measuring… hold wrist still")
            }
            var measuredFraction: Float? = if (body) 0f else null
            val clock = monotonic()
            progress(Progress(hint, kind.seconds, measuredFraction ?: 0f))
            val timer = launch {
                while (true) {
                    val elapsed = (monotonic() - clock).coerceIn(0,kind.seconds*1000L)
                    val fraction = measuredFraction ?: (elapsed / (kind.seconds*1000f))
                    val remaining = kind.seconds - (elapsed/1000).toInt()
                    progress(Progress(hint, remaining, fraction))
                    delay(250)
                }
            }
            try {
                val result = withTimeoutOrNull(kind.seconds*1000L) {
                    samples(type).mapNotNull { sample ->
                        val terminal = if (body) null else SamsungMeasurements.terminal(sample)
                        if (body) {
                            val fraction = SamsungMeasurements.bodyFraction(sample)
                            if (fraction != null) measuredFraction = fraction
                            hint = SamsungMeasurements.bodyHint(sample, displayContext)
                            progress(Progress(hint, (kind.seconds - ((monotonic()-clock)/1000).toInt()).coerceAtLeast(0), measuredFraction ?: 0f))
                        } else if (kind == Measure.OXYGEN) {
                            val status = sample.values.firstOrNull()?.intValue
                            if (status == 2 && terminal == null) {
                                val accuracy = sample.values.getOrNull(3)?.intValue
                                val percent = sample.values.getOrNull(1)?.intValue
                                val reason = when {
                                    accuracy != null && accuracy <= 0 -> "accuracy too low"
                                    percent != null && percent <= 70 -> "sensor floor clamp"
                                    else -> "insufficient signal quality"
                                }
                                throw SessionIssue(txt(R.string.wear_measure_issue_oxygen_low_quality, "Low-quality oxygen reading discarded ($reason). Snug the watch and retry."))
                            }
                            val nextHint = when (status) {
                                -6 -> throw SessionIssue(txt(R.string.wear_measure_issue_oxygen_timeout, "Oxygen timed out. Snug the watch 1 finger above wrist bone and retry."))
                                -5 -> txt(R.string.wear_measure_hint_oxygen_low, "Low signal · snug watch 1 finger above wrist bone")
                                -4 -> txt(R.string.wear_measure_hint_oxygen_motion, "Movement detected · rest elbow still")
                                else -> txt(R.string.wear_measure_hint_oxygen_measuring, "Measuring oxygen… hold still")
                            }
                            if (nextHint != hint) {
                                hint = nextHint
                                val elapsed = (monotonic() - clock).coerceIn(0, kind.seconds * 1000L)
                                progress(Progress(hint, (kind.seconds - (elapsed / 1000).toInt()).coerceAtLeast(0), elapsed / (kind.seconds * 1000f)))
                            }
                        }
                        if (body) SamsungMeasurements.terminal(sample) else terminal
                    }.first()
                } ?: throw SessionIssue(txt(R.string.wear_measure_issue_timeout, "Measurement timed out. Check contact and retry."))
                return@coroutineScope HealthRecord(UUID.randomUUID().toString(),kind.key,started,utc(),result,"samsung","measured")
            } finally { timer.cancelAndJoin() }
        }
        if (kind == Measure.RUN) throw SessionIssue(txt(R.string.wear_measure_not_exposed, "Running exercise session is unavailable."))
        require(breathingMinutes in setOf(1,3,5))
        val start = monotonic()
        val startUtc = utc()
        val duration = when (kind) {
            Measure.HEART -> 1_000L // briefly show live BPM and consume the whole delivered batch
            Measure.BREATHING -> breathingMinutes * 60_000L
            else -> kind.seconds * 1_000L
        }
        val warmupLimit = if (kind in setOf(Measure.HEART, Measure.VARIABILITY, Measure.STRESS)) 45_000L else 20_000L
        val collector = SpotCollector(kind, startUtc, expectedStressTracker = resolvedTracker.takeIf { kind == Measure.STRESS }, displayContext = displayContext)
        val tracker = if (kind == Measure.BREATHING) null else resolvedTracker ?: kind.tracker
        fun currentHint(elapsed: Long, offset: Long?): String = when {
            kind == Measure.BREATHING -> if ((elapsed/1000)%10<4) txt(R.string.wear_measure_hint_breathe_in, "Breathe in gently") else txt(R.string.wear_measure_hint_breathe_out, "Breathe out gently")
            offset == null -> collector.warmupHint(elapsed / 1000)
            kind == Measure.HEART -> collector.liveBpm?.let { txt(R.string.wear_measure_hint_bpm_hold_still, "$it bpm · Hold still", it) } ?: txt(R.string.wear_measure_hint_check_contact, "Check wrist contact")
            collector.badBeatStreak >= 8 -> txt(R.string.wear_measure_hint_weak_signal, "Weak beat signal · tighten strap")
            else -> collector.liveBpm?.let { txt(R.string.wear_measure_hint_bpm_beats_hold, "$it bpm · ${collector.beatCount} beats · Hold still", it, collector.beatCount) }
                ?: txt(R.string.wear_measure_hint_beats_hold, "${collector.beatCount} beats · Hold still", collector.beatCount)
        }
        fun emitProgress(elapsed: Long) {
            val offset = if (kind == Measure.BREATHING) 0L else collector.lockElapsed
            val active = if (offset == null) 0L else (elapsed - offset).coerceAtLeast(0L)
            val remaining = if (offset == null && kind in setOf(Measure.HEART, Measure.VARIABILITY, Measure.STRESS)) warmupLimit - elapsed else duration - active
            progress(Progress(currentHint(elapsed, offset), ((remaining + 999) / 1000).toInt().coerceAtLeast(0), active.toFloat() / duration))
        }
        emitProgress(0L)
        val sensorJob = tracker?.let { type -> launch {
            var lastShownBpm: Int? = null
            var lastShownStatus: Int? = null
            var lastShownBeats = 0
            var lastShownWarmup = 0
            var lastShownBadAlert = false
            var hadLock = false
            samples(type).collect { sample ->
                val sampleElapsed = monotonic() - start
                collector.add(sample, sampleElapsed)
                val nowLock = collector.lockElapsed != null
                val badAlert = collector.badBeatStreak >= 8
                if (nowLock != hadLock || collector.liveBpm != lastShownBpm || collector.lastStatus != lastShownStatus ||
                    collector.beatCount != lastShownBeats || collector.warmupCleanStreak != lastShownWarmup ||
                    badAlert != lastShownBadAlert) {
                    hadLock = nowLock
                    lastShownBpm = collector.liveBpm
                    lastShownStatus = collector.lastStatus
                    lastShownBeats = collector.beatCount
                    lastShownWarmup = collector.warmupCleanStreak
                    lastShownBadAlert = badAlert
                    emitProgress(sampleElapsed)
                }
            }
            throw SessionIssue(txt(R.string.wear_measure_issue_sensor_stopped, "The sensor stopped. Nothing was saved."))
        } }
        // Do not poll flush() every 5s during Stress/HRV — live 1 Hz events already stream,
        // and Samsung's flush returns empty while interrupting sensor config. Keep end-of-session flush.
        val flushJob = if (kind == Measure.HEART && tracker != null && onFlush != null && tracker.endsWith("CONTINUOUS")) launch {
            while (true) {
                wait(5_000L)
                onFlush.invoke(tracker)
            }
        } else null
        var elapsed: Long
        try {
            while (true) {
                elapsed = monotonic()-start
                val offset = if (kind == Measure.BREATHING) 0L else collector.lockElapsed
                if (offset == null && elapsed >= warmupLimit) throw SessionIssue(
                    if (kind == Measure.STRESS) collector.stressNoLockMessage()
                    else txt(R.string.wear_measure_issue_no_lock, "No sensor lock. Wear the watch snugly and try again.")
                )
                val active = if (offset == null) 0L else elapsed-offset
                if (active >= duration) break
                // Early finish for Stress/HRV once a clean >=30 s window with >=30 beats is ready.
                if (kind in setOf(Measure.STRESS, Measure.VARIABILITY) && active >= 30_000L &&
                    collector.beatCount >= 30 && collector.hasValidIntervals()) break
                emitProgress(elapsed)
                wait(minOf(if (offset == null || kind == Measure.HEART) 500L else 1000L, duration-active))
            }
            if (tracker != null && onFlush != null && tracker.endsWith("CONTINUOUS")) {
                withTimeoutOrNull(1_500L) { onFlush.invoke(tracker) }
            }
        } finally {
            flushJob?.cancelAndJoin()
            sensorJob?.cancelAndJoin()
        }
        // A final flush may deliver genuine beat data after the loop's deadline.
        // The manual stress record must include its actual elapsed observation.
        if (kind == Measure.STRESS) elapsed = monotonic() - start
        val end = startUtc+elapsed
        val result = if (kind == Measure.BREATHING) startUtc to mapOf("durationSec" to (duration/1000).toDouble())
            else try {
                collector.finish(end)
            } catch (issue: SessionIssue) {
                if (kind in setOf(Measure.VARIABILITY, Measure.STRESS)) {
                    runCatching { Log.w("LoxisStress", "${kind.key} failed: ${issue.display} | ${collector.telemetrySummary(end)}") }
                }
                throw issue
            }
        HealthRecord(id=UUID.randomUUID().toString(),kind=kind.key,startMs=result.first,endMs=collector.recordedEnd(end),
            values=result.second,source=if (kind == Measure.BREATHING) "manual" else collector.source.name.lowercase(),
            quality=if (kind == Measure.STRESS) "unknown" else "measured")
    }
}
