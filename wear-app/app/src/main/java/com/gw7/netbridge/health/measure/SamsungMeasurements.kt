package com.gw7.netbridge.health.measure

import android.content.Context
import com.gw7.netbridge.R
import com.gw7.netbridge.health.ipc.*

// Compose the retry instruction only when a failure is presented.
internal fun ecgFailureText(context: Context?, reasonRes: Int, fallback: String): String =
    context?.let { it.getString(reasonRes) + " " + it.getString(R.string.health_feature_ecg_nothing_saved) } ?: fallback

internal object SamsungMeasurements {
    // SemHrSensorParam.Accuracy.NORMAL is 0. ERROR (-1) and missing (500)
    // both break adjacency, even if the corresponding interval looks plausible.
    private const val NORMAL_IBI = 0
    private fun pairs(sample: SensorSample): List<Pair<Int?, Int?>> {
        val v = sample.values
        val status = v.getOrNull(2)?.intValue
        if (v.size < 4 || (status != 1 && status != 0)) return emptyList()
        val count = (v[3].intValue ?: 0).coerceIn(0, (v.size - 4) / 2)
        return List(count) { k -> v[4+2*k].intValue to v[5+2*k].intValue }
    }
    fun intervals(sample: SensorSample) = pairs(sample).map { (ibi, accuracy) ->
        ibi?.takeIf { it in 300..2000 && accuracy == NORMAL_IBI }
    }
    fun timedIntervals(batch: SensorBatch): List<Pair<Long, Int?>> {
        var endpoint = batch.samples.lastOrNull()?.timestampMs ?: return emptyList()
        val raw = batch.samples.flatMap(::pairs)
        val reversed = mutableListOf<Pair<Long,Int?>>()
        for ((interval,status) in raw.asReversed()) {
            if (interval == null || interval !in 300..2000) { reversed.add(endpoint to null); break }
            reversed.add(endpoint to interval.takeIf { status == NORMAL_IBI })
            endpoint -= interval
        }
        return reversed.asReversed()
    }
    fun bodyFraction(sample: SensorSample): Float? {
        val raw = sample.values.getOrNull(9)?.floatValue?.takeIf { it in 0f..100f } ?: return null
        return if (raw <= 1f) raw else raw / 100f
    }

    private fun bodyStatus(sample: SensorSample) =
        sample.values.getOrNull(if (sample.trackerType == HealthTrackers.BIA_ON_DEMAND) 0 else 8)?.intValue

    // Contact-quality screen for the terminal BIA packet; not a clinical classification.
    private fun plausibleBodyContact(sample: SensorSample): Boolean {
        fun value(index: Int) = sample.values.getOrNull(index)?.floatValue?.toDouble() ?: Double.NaN
        return value(10) in 100.0..5000.0 && value(11) in -5.0..25.0 && value(1) in 2.0..75.0
    }

    fun bodyHint(sample: SensorSample, context: Context? = null): String = when (bodyStatus(sample)) {
        0 -> if (sample.trackerType == HealthTrackers.BIA_ON_DEMAND &&
            (bodyFraction(sample) ?: 0f) >= .99f && !plausibleBodyContact(sample)) {
            context?.getString(R.string.wear_measure_body_contact) ?: "Check finger and wrist contact, then try again"
        } else {
            context?.getString(R.string.wear_measure_body_still) ?: "Hold still with arms apart"
        }
        4, 10 -> context?.getString(R.string.wear_measure_hint_snug) ?: "Snug the strap against your wrist"
        7, 8, 9 -> context?.getString(R.string.wear_measure_body_buttons) ?: "Rest one finger on each button"
        11 -> context?.getString(R.string.wear_measure_body_dry) ?: "Moisten dry fingertips slightly"
        14 -> context?.getString(R.string.wear_measure_body_apart) ?: "Keep your hands apart"
        15 -> context?.getString(R.string.wear_measure_body_case) ?: "Touch the buttons only, not the case"
        13, 17 -> context?.getString(R.string.wear_measure_body_still) ?: "Keep arms off your sides and hold still"
        18 -> context?.getString(R.string.wear_measure_body_profile) ?: "Check your profile and retry"
        else -> context?.getString(R.string.wear_measure_body_contact) ?: "Check wrist and finger contact"
    }

    // Public SweatLossSet.STATUS: a failed estimate is feedback, never a measurement.
    fun sweatIssue(sample: SensorSample, context: Context? = null): String? {
        if (sample.trackerType != HealthTrackers.SWEAT_LOSS) return null
        val status = sample.values.getOrNull(1)?.intValue
            ?: return context?.getString(R.string.wear_measure_run_no_estimate) ?: "Missing sweat estimate status. Nothing was saved."
        return when {
            status == 0 -> null
            status == -4 -> context?.getString(R.string.wear_measure_run_busy) ?: "Another app took over the sweat tracker. End its workout before retrying."
            status < 0 -> context?.getString(R.string.wear_measure_issue_no_reliable_reading) ?: "The watch could not read the run. Check wrist contact and try again."
            status and 1 != 0 -> context?.getString(R.string.wear_measure_run_minimum) ?: "The watch recorded less than 5 minutes of running."
            status and 2 != 0 -> context?.getString(R.string.wear_measure_run_minimum) ?: "The watch did not record enough running distance or activity for an estimate."
            status and 4 != 0 -> context?.getString(R.string.wear_measure_run_low) ?: "The sweat estimate was below the watch's 100 mL reporting threshold."
            status and 8 != 0 -> context?.getString(R.string.wear_measure_run_heart) ?: "Too many heart rate readings were missing. Check wrist contact before the next run."
            status and 16 != 0 -> context?.getString(R.string.wear_measure_run_cadence) ?: "Too many cadence readings were missing during the run."
            status and 32 != 0 -> context?.getString(R.string.wear_measure_run_busy) ?: "The sweat tracker did not initialize. End other workouts and try again."
            status and 64 != 0 -> context?.getString(R.string.wear_measure_run_slow) ?: "Average cadence did not meet the watch's running threshold."
            else -> context?.getString(R.string.wear_measure_run_no_estimate) ?: "The watch could not estimate sweat loss for this run."
        }
    }

    fun terminal(sample: SensorSample): Map<String, Double>? {
        fun i(n: Int) = sample.values.getOrNull(n)?.intValue
        fun f(n: Int) = sample.values.getOrNull(n)?.floatValue?.toDouble()?.takeIf { it.isFinite() }
        return when (sample.trackerType) {
            HealthTrackers.SPO2_ON_DEMAND -> {
                val status = i(0)
                val percent = i(1)
                val bpm = i(2)
                val accuracy = i(3)
                if (status != 2 || percent == null || percent !in 71..100) return null
                // Reject explicit error accuracy, low-accuracy readings below 88%, and severely low (<85%) readings without a locked HR & positive accuracy.
                if (accuracy != null && accuracy < 0) return null
                if (percent < 88 && accuracy == 0) return null
                if (percent < 85 && (accuracy == null || bpm == null || bpm !in 20..250)) return null
                buildMap {
                    put("percent", percent.toDouble())
                    bpm?.takeIf { it in 20..250 }?.let { put("bpm", it.toDouble()) }
                    accuracy?.let { put("accuracy", it.toDouble()) }
                }
            }
            HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS, HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND -> if (i(2) == 0 && f(0)?.let { it in 10.0..45.0 } == true) buildMap {
                put("celsius",f(0)!!); f(1)?.let { put("ambientCelsius",it) }
            } else null
            HealthTrackers.BIA_ON_DEMAND -> {
                if (bodyStatus(sample) != 0 || (bodyFraction(sample) ?: return null) < .99f) return null
                if (!plausibleBodyContact(sample)) return null
                val fields = listOf("bodyFatPercent", "bodyFatMassKg", "totalBodyWaterLiters", "skeletalMusclePercent", "skeletalMuscleMassKg", "bmrKcal", "fatFreePercent", "leanMassKg", "impedanceOhm", "impedanceDegrees")
                val values = listOf(1,2,3,4,5,6,7,8,10,11).map { f(it) ?: return null }
                if (values.take(9).any { it < 0 } || listOf(0,3,6).any { values[it] > 100 } || listOf(2,4,5,7,8).any { values[it] <= 0 }) return null
                fields.zip(values).toMap()
            }
            HealthTrackers.MFBIA_ON_DEMAND, HealthTrackers.MF_BIA_ON_DEMAND -> {
                if (bodyStatus(sample) != 0 || (bodyFraction(sample) ?: return null) < .99f) return null
                buildMap { listOf(5,10,50,250).forEachIndexed { k, hz ->
                    put("impedance${hz}KOhm", f(k*2)?.takeIf { it > 0 } ?: return null)
                    put("impedance${hz}KDegrees", f(k*2+1) ?: return null)
                } }
            }
            HealthTrackers.SWEAT_LOSS -> if (i(1) == 0) f(0)?.takeIf { it >= 100.0 }?.let { mapOf("sweatLossMl" to it) } else null
            else -> null
        }
    }
}

/** Reconstructs contiguous beat timestamps from real Samsung HEART_RATE_CONTINUOUS reports.
 * Never fabricates IBIs from BPM or bridges across bad accuracy, missing beats, or gaps > 2 s. */
internal class SamsungBeatSequencer {
    private var lastBeatTime: Long? = null
    private var lastReportTime: Long? = null

    /** An ordinary sleep-report suffix can be replayed from its preceding input. */
    data class Checkpoint(val beatTime: Long?, val reportTime: Long?)

    fun checkpoint(): Checkpoint = Checkpoint(lastBeatTime, lastReportTime)

    fun restore(checkpoint: Checkpoint?) {
        lastBeatTime = checkpoint?.beatTime
        lastReportTime = checkpoint?.reportTime
    }

    fun process(sample: SensorSample): List<Pair<Long, Int>> {
        if (sample.source != SensorSource.SAMSUNG || sample.trackerType != HealthTrackers.HEART_RATE_CONTINUOUS) {
            return emptyList()
        }
        val v = sample.values
        if (v.size < 4) { breakChain(); return emptyList() }
        val reportTs = sample.timestampMs
        val prevReport = lastReportTime
        if (prevReport != null && reportTs < prevReport) return emptyList()
        if (prevReport != null && reportTs - prevReport > MAX_REPORT_GAP_MS) lastBeatTime = null
        lastReportTime = reportTs

        val flag = v[2].intValue ?: run { breakChain(); return emptyList() }
        if (flag != 0 && flag != 1) { breakChain(); return emptyList() }

        val count = (v[3].intValue ?: 0).coerceIn(0, (v.size - 4) / 2)
        if (count == 0) { lastBeatTime = null; return emptyList() }
        val pairs = List(count) { k -> v[4 + 2 * k].intValue to v[5 + 2 * k].intValue }

        val hasInvalid = pairs.any { (ibi, acc) -> ibi == null || ibi !in 300..2000 || acc != NORMAL_IBI }
        val prevBeat = lastBeatTime
        if (!hasInvalid && prevBeat != null) {
            val valid = pairs.map { (ibi, _) -> requireNotNull(ibi) }
            val stepped = ArrayList<Pair<Long, Int>>(valid.size)
            var t = prevBeat
            for (ibi in valid) {
                t += ibi
                stepped.add(t to ibi)
            }
            if (t <= reportTs && reportTs - t <= MAX_DRIFT_MS) {
                lastBeatTime = t
                return stepped
            }
        }

        // Back-project valid beats from reportTs. Any invalid beat breaks the chain;
        // beats before an un-timed invalid beat (outside 300..2000) are not assigned guessed times.
        val out = ArrayList<Pair<Long, Int>>(pairs.size)
        var cursor = reportTs
        var sawBreak = false
        for (i in pairs.indices.reversed()) {
            val (ibi, acc) = pairs[i]
            if (ibi == null || ibi !in 300..2000) {
                sawBreak = true
                break
            }
            if (acc != NORMAL_IBI) {
                sawBreak = true
                cursor -= ibi
                continue
            }
            out.add(cursor to ibi)
            cursor -= ibi
        }
        out.reverse()
        lastBeatTime = if (pairs.last().let { (ibi, acc) -> ibi != null && ibi in 300..2000 && acc == NORMAL_IBI }) {
            reportTs
        } else {
            null
        }
        if (sawBreak && out.isEmpty()) lastBeatTime = null
        return out
    }

    /** A new independently timed batch or ambiguous input breaks prior clock continuity. */
    fun reset() {
        lastBeatTime = null
        lastReportTime = null
    }

    private fun breakChain() {
        lastBeatTime = null
    }

    companion object {
        private const val NORMAL_IBI = 0
        private const val MAX_REPORT_GAP_MS = 2_000L
        private const val MAX_DRIFT_MS = 1_500L
    }
}

/** A single attempt; never fills holes or joins contact windows. Times within a validated
 * 5/10-point packet may share its anchor; each position still needs its own measured voltage. */
internal class EcgContactCollector(
    private val diagnostic: EcgAttemptDiagnostics? = null,
    private val context: Context? = null
) {
    companion object {
        const val HZ = 500
        const val REQUIRED = 30 * HZ
        private const val MIN_NATIVE_SHORT = 25 * HZ
        private const val STABLE = 2 * HZ
        // The legacy raw-ADC layout exposes no calibrated ECG_MV reading.
        private const val UNAVAILABLE_CALIBRATED_MV = -9999f
        // The provider may assign one wall-clock arrival stamp to the whole packet.
        // Shared packet stamps represent delivery, not the electrode sample clock.
        // Keep the normal phase/cadence envelope, but tolerate bounded queuing only
        // when complete, in-sequence packets demonstrably catch up. These limits
        // describe transport behavior, not a measured or calibrated sampling rate.
        private const val ARRIVAL_LOCAL_SLOP_MS = 12L
        private const val ARRIVAL_PHASE_SLOP_MS = 32L
        private const val ARRIVAL_WINDOW_MS = 1_000L
        private const val ARRIVAL_HARD_GAP_MS = 120L
        private const val ARRIVAL_BURST_SLOP_MS = 120L
        private const val ARRIVAL_CATCHUP_MS = 1_000L
        // Engineering allowance of 0.5% of nominal elapsed time, rounded up in ms.
        private fun arrivalPhaseSlop(elapsedMs: Long) = ARRIVAL_PHASE_SLOP_MS + (elapsedMs + 199L) / 200L
        private fun supported(s: SensorSample): Boolean {
            val v = s.values
            return s.source == SensorSource.SAMSUNG && s.trackerType == HealthTrackers.ECG_ON_DEMAND &&
                (v.size == 4 || v.size == 6) && v[0].floatValue != null &&
                v[1].intValue != null && v[2].intValue != null && v[3].intValue != null &&
                (v.size == 4 || v[4].floatValue != null && v[5].floatValue != null)
        }

        // Check the callback boundary before MeasurementSession flattens its samples.
        fun checkPacket(samples: List<SensorSample>, context: Context? = null) {
            fun invalid(): Nothing = throw SessionIssue(
                ecgFailureText(context, R.string.wear_measure_ecg_packet_error,
                    "Unrecognized ECG packet. Nothing was saved. Retry on a supported watch."),
                EcgDiagCause.PACKET_LAYOUT
            )
            if (samples.size != 5 && samples.size != 10 || samples.any { !supported(it) }) invalid()
            val header = samples.first()
            if ((header.values.getOrNull(2)?.intValue ?: -1) < 0) invalid()
            val seq = header.values.getOrNull(3)?.intValue ?: invalid()
            if (seq !in 0..255) invalid()
            val sharedTime = samples.all { it.timestampMs == header.timestampMs }
            for (i in 1 until samples.size) {
                val point = samples[i]
                val n = point.values.getOrNull(3)?.intValue
                if (point.values.getOrNull(2)?.intValue != -1 || (n != -1 && n != seq)) invalid()
                if (!sharedTime && point.timestampMs <= samples[i - 1].timestampMs) invalid()
            }
        }
    }

    private val points = ArrayList<EcgTrace.Point>(REQUIRED)
    val count get() = points.size
    private var seq = -1
    private var packetSize = 0
    private var packetAnchor = -1L
    private var packetSharesAnchor: Boolean? = null
    private var lastSampleStamp = -1L
    private var previousPacketLastStamp = -1L
    private var firstMs = -1L
    private data class Arrival(val elapsedMs: Long, val phaseMs: Long)
    private data class Burst(val startedMs: Long, val baselinePhase: Long)
    // Only normal or recovered anchors become rolling references. A transient
    // delayed packet cannot become a later reference that rejects its recovery.
    private val arrivals = java.util.ArrayDeque<Arrival>()
    private var burst: Burst? = null
    private var maxMv: Float? = null
    private var minMv: Float? = null
    var issue: String? = null
        private set
    var locked = false
        private set
    // Distinguish a qualified window rejected by final processing from a
    // short/incomplete or interrupted acquisition; none of these are saved.
    var finalSignalRejected = false
        private set
    var finalSignalDriftRejected = false
        private set

    // The native short path reports a terminal gate only if no window
    // qualifies. Preserve the existing diagnostic and capture only the
    // presentation category, never any sample or numeric gate values.
    private fun finalQualityGate(name: String, value: Double?, threshold: Double?) {
        finalSignalDriftRejected = name.endsWith(".driftStepMv") || name.endsWith(".driftSlopeMv")
        diagnostic?.gate(name, value, threshold)
    }

    private enum class Waiting(val label: String, val timeout: String) {
        CONTACT("Rest your finger lightly on the electrode", "Stable electrode contact was not detected."),
        VOLTAGE("Waiting for calibrated ECG readings", "The watch did not provide usable calibrated ECG readings."),
        SIGNAL("Waiting for a clean ECG signal", "A continuous, usable ECG signal was not received.")
    }
    private var waiting = Waiting.CONTACT
    // This property is read at sensor cadence while waiting for contact.
    // Resolve the static presentation strings once before acquisition.
    private val contactTimeout = ecgFailureText(context, R.string.wear_measure_ecg_acquire_contact,
        "${Waiting.CONTACT.timeout} Nothing was saved. Retry.")
    private val voltageTimeout = ecgFailureText(context, R.string.wear_measure_ecg_acquire_voltage,
        "${Waiting.VOLTAGE.timeout} Nothing was saved. Check finger contact and retry.")
    private val signalTimeout = ecgFailureText(context, R.string.wear_measure_ecg_acquire_signal,
        "${Waiting.SIGNAL.timeout} Nothing was saved. Retry.")
    private val contactHint = context?.getString(R.string.health_feature_ecg_hold_button) ?: Waiting.CONTACT.label
    private val voltageHint = context?.getString(R.string.wear_measure_ecg_wait_calibrated) ?: Waiting.VOLTAGE.label
    private val signalHint = context?.getString(R.string.wear_measure_ecg_wait_clean) ?: Waiting.SIGNAL.label
    private val checkingHint = context?.getString(R.string.wear_measure_ecg_check_contact) ?: "Checking finger contact"
    private val recordingHint = context?.getString(R.string.wear_measure_ecg_recording) ?: "Recording ECG. Keep still"
    val acquisitionTimeoutMessage get() = when (waiting) {
        Waiting.CONTACT -> contactTimeout
        Waiting.VOLTAGE -> voltageTimeout
        Waiting.SIGNAL -> signalTimeout
    }

    // Never splice a restarted candidate onto even one earlier voltage. Once qualified,
    // the same discontinuity is terminal. ABI, source and timestamp domain failures are
    // always terminal; this state machine cannot make unauthorized/unknown data usable.
    var lastDiagCause: EcgDiagCause = EcgDiagCause.UNKNOWN
        private set
    private fun reject(reason: String, recoverable: Waiting? = null, code: EcgDiagCause = EcgDiagCause.PACKET_LAYOUT) {
        lastDiagCause = code
        diagnostic?.rejected(code, count)
        if (locked || recoverable == null) {
            val reasonRes = when (code) {
                EcgDiagCause.LEAD_OFF -> R.string.wear_measure_ecg_contact_lost
                EcgDiagCause.SIGNAL_INTERRUPTED -> R.string.wear_measure_ecg_signal_interrupted
                EcgDiagCause.TIMING -> R.string.wear_measure_ecg_timing_interrupted
                EcgDiagCause.CALIBRATION, EcgDiagCause.RAILS -> R.string.wear_measure_ecg_voltage_invalid
                EcgDiagCause.PACKET_LAYOUT, EcgDiagCause.SOURCE, EcgDiagCause.SEQUENCE -> R.string.wear_measure_ecg_packet_error
                else -> R.string.health_feature_ecg_poor_signal
            }
            issue = ecgFailureText(context, reasonRes, "$reason Nothing was saved. Retry.")
        }
        if (recoverable != null) waiting = recoverable
        points.clear()
        locked = false
        seq = -1
        packetSize = 0
        packetAnchor = -1L
        packetSharesAnchor = null
        lastSampleStamp = -1L
        previousPacketLastStamp = -1L
        firstMs = -1L
        arrivals.clear()
        burst = null
        maxMv = null
        minMv = null
    }

    private fun timingFailure(name: String, value: Long, threshold: Long, fatal: Boolean = false): Boolean {
        if (locked || fatal) diagnostic?.timingGate("collector." + name, value.toDouble(), threshold.toDouble())
        return false
    }

    private fun checkArrival(stamp: Long, elapsedMs: Long): Boolean {
        val phase = stamp - (firstMs + elapsedMs)
        val normal = arrivalPhaseSlop(elapsedMs)
        val absolutePhase = kotlin.math.abs(phase)
        if (absolutePhase > normal + ARRIVAL_BURST_SLOP_MS)
            return timingFailure("phaseAbs", absolutePhase, normal + ARRIVAL_BURST_SLOP_MS)
        val interval = 2L * packetSize
        val delta = if (packetAnchor < 0) 0L else stamp - packetAnchor
        if (packetAnchor >= 0 && delta < 0L)
            return timingFailure("anchorOrder", delta, 0L)
        if (packetAnchor >= 0 && delta > ARRIVAL_HARD_GAP_MS)
            return timingFailure("localDeltaMax", delta, ARRIVAL_HARD_GAP_MS)
        val localOutside = packetAnchor >= 0 && kotlin.math.abs(delta - interval) > ARRIVAL_LOCAL_SLOP_MS
        val previousPhase = if (packetAnchor < 0) phase else packetAnchor - (firstMs + elapsedMs - interval)
        // Nominal packet spacing is at least 10 ms, retaining at most 101 stable anchors.
        while (arrivals.isNotEmpty() && elapsedMs - arrivals.first.elapsedMs > ARRIVAL_WINDOW_MS)
            arrivals.removeFirst()
        val oldest = arrivals.peekFirst()
        val rolling = oldest?.let { kotlin.math.abs(phase - it.phaseMs) } ?: 0L
        val rollingNormal = arrivalPhaseSlop(oldest?.let { elapsedMs - it.elapsedMs } ?: 0L)
        if (rolling > rollingNormal + ARRIVAL_BURST_SLOP_MS)
            return timingFailure("rollingPhaseAbs", rolling, rollingNormal + ARRIVAL_BURST_SLOP_MS)
        val globalOutside = absolutePhase > normal
        val rollingOutside = rolling > rollingNormal
        if (burst == null && (localOutside || globalOutside || rollingOutside)) {
            val baseline = if (rollingOutside && !localOutside) oldest?.phaseMs ?: previousPhase else previousPhase
            burst = Burst(elapsedMs, baseline)
        }
        burst?.let { pending ->
            val offset = kotlin.math.abs(phase - pending.baselinePhase)
            if (offset > ARRIVAL_BURST_SLOP_MS)
                return timingFailure("catchupPhaseAbs", offset, ARRIVAL_BURST_SLOP_MS)
            val age = elapsedMs - pending.startedMs
            if (age > ARRIVAL_CATCHUP_MS)
                return timingFailure("catchupElapsed", age, ARRIVAL_CATCHUP_MS)
            if (offset <= ARRIVAL_LOCAL_SLOP_MS && !globalOutside && !rollingOutside) burst = null
        }
        if (burst == null) arrivals.addLast(Arrival(elapsedMs, phase))
        return true
    }

    private fun completedTiming(): Boolean {
        if (burst == null) return true
        timingFailure("unresolvedBurst", 1L, 0L)
        reject("ECG packet timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
        diagnostic?.accepted(count, locked)
        return false
    }

    fun add(s: SensorSample) {
        if (issue != null) return
        if (!supported(s)) return reject("Unrecognized ECG source or data layout.", code = EcgDiagCause.SOURCE)
        if (s.timestampMs !in 0..Long.MAX_VALUE - 30_000L) {
            timingFailure("timestampDomain", 1L, 0L, fatal = true)
            return reject("Invalid ECG timestamp.", code = EcgDiagCause.TIMING)
        }
        val lead = s.values[2].intValue!!
        val n = s.values[3].intValue!!
        if (lead != 0 && lead != -1) return reject("Finger contact was lost.", Waiting.CONTACT, EcgDiagCause.LEAD_OFF)
        if (lead == 0) {
            if (n !in 0..255) return reject("Unrecognized ECG sequence.", code = EcgDiagCause.SEQUENCE)
            if (seq >= 0 && ((seq + 1) % 256 != n || packetSize != 5 && packetSize != 10))
                return reject("A packet was missing or repeated.", Waiting.SIGNAL, EcgDiagCause.SEQUENCE)
            if (firstMs < 0) firstMs = s.timestampMs
            // A shared packet may arrive in the very same millisecond as the
            // preceding one. An individually timed predecessor must still end
            // strictly before the new packet starts, even if its mode changes.
            if (packetSharesAnchor == false && s.timestampMs <= lastSampleStamp) {
                timingFailure("sampleOrder", s.timestampMs - lastSampleStamp, 1L)
                return reject("ECG packet timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
            }
            if (!checkArrival(s.timestampMs, count * 2L))
                return reject("ECG packet timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
            previousPacketLastStamp = lastSampleStamp
            seq = n
            packetSize = 0
            packetAnchor = s.timestampMs
            packetSharesAnchor = null
            val hi = s.values.getOrNull(4)?.floatValue
            val lo = s.values.getOrNull(5)?.floatValue
            if (hi == null && lo == null || hi == -1f && lo == -1f) {
                maxMv = null
                minMv = null
            } else {
                if (hi == null || lo == null || !hi.isFinite() || !lo.isFinite() || hi <= lo)
                    return reject("Invalid ECG voltage limits.", Waiting.VOLTAGE, EcgDiagCause.RAILS)
                maxMv = hi
                minMv = lo
            }
        } else {
            if (seq < 0) return // ignore the remainder of a rejected/non-contact packet
            if (n != -1 && n != seq || packetSize >= 10) return reject("Missing ECG packet header.")
        }
        if (count >= REQUIRED) return
        val expected = firstMs + count * 2L
        if (packetSize > 0) {
            val shared = s.timestampMs == packetAnchor
            if (packetSharesAnchor?.let { it != shared } == true) {
                timingFailure("mixedStampMode", 1L, 0L)
                return reject("ECG sample timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
            }
            packetSharesAnchor = shared
            if (!shared) {
                // Actual per-point stamps retain the strict nominal grid and
                // monotonic order, including transitions from shared packets.
                val expectedHeader = expected - packetSize * 2L
                val headerError = kotlin.math.abs(packetAnchor - expectedHeader)
                val sampleError = kotlin.math.abs(s.timestampMs - expected)
                when {
                    packetAnchor <= previousPacketLastStamp -> {
                        timingFailure("sampleOrder", packetAnchor - previousPacketLastStamp, 1L)
                        return reject("ECG sample timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
                    }
                    s.timestampMs <= lastSampleStamp -> {
                        timingFailure("sampleOrder", s.timestampMs - lastSampleStamp, 1L)
                        return reject("ECG sample timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
                    }
                    headerError > 1L -> {
                        timingFailure("headerPhaseAbs", headerError, 1L)
                        return reject("ECG sample timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
                    }
                    sampleError > 1L -> {
                        timingFailure("samplePhaseAbs", sampleError, 1L)
                        return reject("ECG sample timing was interrupted.", Waiting.SIGNAL, EcgDiagCause.TIMING)
                    }
                }
            }
        }
        val mv = s.values[0].floatValue!!
        // ECG_MV is calibrated before baseline removal and can contain a DC offset.
        // Int16 microvolt limits apply only to the centered output in EcgTrace.
        // Keep real saturation rails in this absolute mV coordinate system.
        if (!mv.isFinite() || mv == UNAVAILABLE_CALIBRATED_MV)
            return reject("Invalid ECG voltage.", Waiting.VOLTAGE, EcgDiagCause.CALIBRATION)
        if (maxMv?.let { mv >= it } == true || minMv?.let { mv <= it } == true)
            return reject("The ECG signal clipped.", Waiting.SIGNAL, EcgDiagCause.RAILS)
        if (points.lastOrNull()?.let { kotlin.math.abs(mv.toDouble() - it.mv) > 5.0 } == true)
            return reject("The ECG signal was interrupted.", Waiting.SIGNAL, EcgDiagCause.SIGNAL_INTERRUPTED)
        packetSize++
        lastSampleStamp = s.timestampMs
        // The record uses the nominal 500 Hz grid anchored to the first provider stamp.
        // For shared stamps this is packet-relative timing, not absolute per-point sensor time.
        points.add(EcgTrace.Point(expected, mv.toDouble(), true))
        waiting = Waiting.SIGNAL
        if (count == STABLE) {
            if (points.maxOf { it.mv } - points.minOf { it.mv } < .02)
                return reject("No usable signal during contact check.", Waiting.SIGNAL, EcgDiagCause.SQI_FAIL)
            locked = true
        }
    }

    fun progress(): Progress {
        if (!locked) {
            val hint = when {
                count > 0 -> checkingHint
                waiting == Waiting.CONTACT -> contactHint
                waiting == Waiting.VOLTAGE -> voltageHint
                else -> signalHint
            }
            return Progress(hint, 30, 0f)
        }
        val tail = points.subList((count - 2 * HZ).coerceAtLeast(0), count).map { it.mv.toFloat() }
        return Progress(recordingHint, (REQUIRED - count + HZ - 1) / HZ, count.toFloat() / REQUIRED, tail)
    }

    fun result(): EcgTrace.Result? = if (issue == null && count == REQUIRED && completedTiming())
        EcgTrace.processFull(points, HZ, diagnostic = ::finalQualityGate) else null

    // For a clean stream end/deadline only. A flat flow alone cannot distinguish five
    // points of a ten-point packet from a complete five-point packet until the next header.
    fun finishAvailable(atKnownPacketBoundary: Boolean = false): EcgTrace.Result? {
        finalSignalRejected = false
        finalSignalDriftRejected = false
        if (issue != null || !locked || !completedTiming()) return null
        // Never rescue a failed full-window quality check by shortening it.
        if (count == REQUIRED) {
            diagnostic?.fallbackSelection("full_contiguous_window", count, REQUIRED)
            return result().also { finalSignalRejected = it == null }
        }
        val end = if (packetSize == 10 || packetSize == 5 && atKnownPacketBoundary) count else count - packetSize
        // Record the actual final complete point count, not the intended
        // duration or discarded partial tail. Selection is not an SQI pass.
        val selection = when {
            end < MIN_NATIVE_SHORT && end < count -> "insufficient_for_fallback_after_partial_tail"
            end < MIN_NATIVE_SHORT -> "insufficient_for_fallback"
            end < count -> "partial_tail_excluded_at_normal_end"
            else -> "insufficient_contiguous_samples_at_normal_end"
        }
        diagnostic?.fallbackSelection(selection, end, REQUIRED)
        if (end < MIN_NATIVE_SHORT) return null
        // Keep the actual calibrated 500 Hz samples. The native short path
        // selects one continuous, qualified 25 s window; it never resamples
        // a Samsung capture into the older 250 Hz format.
        return EcgTrace.processNative25(points.subList(0, end), HZ, diagnostic = ::finalQualityGate)
            .also { finalSignalRejected = it == null }
    }
}
