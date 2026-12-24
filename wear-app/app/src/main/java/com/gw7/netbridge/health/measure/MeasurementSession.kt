package com.gw7.netbridge.health.measure

import android.os.SystemClock
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.TrackerUserProfile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import com.gw7.netbridge.health.sync.HealthRecord
import java.util.UUID
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

internal enum class Measure(val key: String, val title: String, val seconds: Int, val tracker: String? = null) {
    HEART("heartRate","Heart rate",20,HealthTrackers.HEART_RATE_CONTINUOUS),
    VARIABILITY("hrv","Stress / HRV",60,HealthTrackers.HEART_BEAT_CONTINUOUS),
    BREATHING("breathing","Guided breathing",60),
    OXYGEN("spo2","Blood oxygen",45,HealthTrackers.SPO2_ON_DEMAND),
    TEMPERATURE("skinTemp","Wrist temperature",30,HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND),
    BODY("bia","Body composition",45,HealthTrackers.BIA_ON_DEMAND),
    ECG("ecg","ECG trace",30,HealthTrackers.ECG_ON_DEMAND),
    RUN("sweatLoss","Run sweat loss",0,HealthTrackers.SWEAT_LOSS),
    STRESS("stress","Experimental stress",60,HealthTrackers.HEART_BEAT_CONTINUOUS),
    MFBIA("mfbia","Multi-frequency BIA",45,HealthTrackers.MFBIA_ON_DEMAND);

    fun supported(capabilities: Set<String>) = this == BREATHING || tracker in capabilities || (this == MFBIA && HealthTrackers.MF_BIA_ON_DEMAND in capabilities)
    fun resolve(capabilities: com.gw7.netbridge.health.ipc.HealthCapabilities): String? =
        if (this in setOf(VARIABILITY, STRESS) && HealthTrackers.HEART_RATE_CONTINUOUS in capabilities.samsung) HealthTrackers.HEART_RATE_CONTINUOUS else tracker?.takeIf { supported(capabilities.all) }
    companion object { val primary = entries.filter { it != STRESS && it != MFBIA } }

}

internal data class Progress(val guidance: String, val remaining: Int, val fraction: Float)

internal class SessionIssue(val display: String) : Exception(display)

/** Bounded accumulator for measured heart rates and genuine beat intervals. */
internal class SpotCollector(private val kind: Measure, private val startUtc: Long) {
    var source = SensorSource.WEAR
        private set
    private var first: Long? = null
    private var last: Long? = null
    private val pulses = ArrayList<Int>()
    private val intervals = ArrayList<Int?>()
    var lockElapsed: Long? = null
        private set
    var liveBpm: Int? = null
        private set
    fun add(s: SensorSample, elapsed: Long) {
        if ((s.trackerType != kind.tracker && !(kind in setOf(Measure.VARIABILITY, Measure.STRESS) && s.source == SensorSource.SAMSUNG && s.trackerType == HealthTrackers.HEART_RATE_CONTINUOUS)) || s.timestampMs < startUtc - 5_000 || s.timestampMs > startUtc + elapsed + 5_000 ||
            s.timestampMs <= (last ?: -1L)) return
        if (s.values.getOrNull(2)?.intValue != 1) { liveBpm = null; return }
        source = s.source
        val lastAt = last
        when (kind) {
            Measure.HEART -> {
                val bpm = s.values.firstOrNull()?.intValue?.takeIf { it in 20..250 } ?: return
                if (pulses.size >= 512) throw SessionIssue("Too many sensor updates. Nothing was saved.")
                liveBpm = bpm
                pulses.add(bpm)
            }
            Measure.VARIABILITY, Measure.STRESS -> {
                val values = SamsungMeasurements.intervals(s)
                if (values.isEmpty() || (lockElapsed == null && values.all { it == null })) return
                if (intervals.size + values.size > 512) throw SessionIssue("Too many sensor updates. Nothing was saved.")
                if (lastAt != null && kotlin.math.abs((s.timestampMs - lastAt) - values.filterNotNull().sum()) > (if (s.source == SensorSource.WEAR) 10 else 1000)) intervals.add(null)
                intervals.addAll(values)
            }
            else -> return
        }
        if (lockElapsed == null) lockElapsed = elapsed
        if (first == null) first = s.timestampMs
        last = s.timestampMs
    }

    fun finish(endUtc: Long): Pair<Long, Map<String, Double>> {
        val a = first ?: throw SessionIssue("No reliable reading. Adjust the watch and try again.")
        val b = last ?: throw SessionIssue("No reliable reading.")
        if (endUtc-b !in -5000L..6_000L) throw SessionIssue("Lost the sensor signal. Nothing was saved.")
        return maxOf(startUtc,a) to when (kind) {
            Measure.HEART -> {
                if (b-a < 12_000 || pulses.size < 3) throw SessionIssue("Too few heart-rate samples. Nothing was saved.")
                val sorted = pulses.sorted()
                mapOf("bpm" to (sorted[(sorted.size-1)/2] + sorted[sorted.size/2])/2.0)
            }
            Measure.VARIABILITY, Measure.STRESS -> {
                val h = if (b-a >= 55_000) Intervals.analyze(intervals) else null
                if (h == null) throw SessionIssue("Not enough clean beat intervals. Nothing was saved.")
                mapOf("sdnnMs" to h.sdnnMs, "rmssdMs" to h.rmssdMs)
            }
            else -> throw SessionIssue("Unsupported measurement.")
        }
    }
}

internal class MeasurementSession(
    private val samples: (String) -> Flow<SensorSample>,
    private val monotonic: () -> Long = SystemClock::elapsedRealtime,
    private val utc: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private var client: HealthPlatformClient? = null
    private var profile: TrackerUserProfile? = null
    constructor(client: HealthPlatformClient, profile: TrackerUserProfile? = null) : this({ client.samples(it, profile) }) { this.client = client; this.profile = profile }

    suspend fun run(kind: Measure, breathingMinutes: Int, progress: (Progress) -> Unit): HealthRecord = coroutineScope {
        if (kind in setOf(Measure.OXYGEN, Measure.TEMPERATURE, Measure.BODY, Measure.MFBIA, Measure.ECG)) {
            val type = kind.tracker!!
            val started = utc()
            val ecg = if (kind == Measure.ECG) EcgContactCollector() else null
            val body = kind == Measure.BODY || kind == Measure.MFBIA
            if (body && profile == null) throw SessionIssue("Save a confirmed profile first.")
            var hint = when {
                body -> "Touch both electrodes and keep arms apart"
                ecg != null -> "Touch electrode gently"
                else -> "Measuring… hold wrist still"
            }
            var measuredFraction: Float? = null
            val clock = monotonic()
            val timer = launch {
                while (true) {
                    val elapsed = (monotonic() - clock).coerceIn(0,kind.seconds*1000L)
                    val fraction = measuredFraction ?: (elapsed / (kind.seconds*1000f))
                    val remaining = if (ecg == null) kind.seconds - (elapsed/1000).toInt()
                        else (15_000 - ecg.count + 499)/500
                    progress(Progress(hint, remaining, fraction))
                    delay(250)
                }
            }
            try {
                if (ecg != null) {
                    withTimeoutOrNull(45_000) {
                        samples(type).first {
                            ecg.add(it)
                            hint = if (ecg.contact) "Contact detected. Hold still" else "Touch electrode gently"
                            measuredFraction = ecg.count/15_000f
                            ecg.count == 15_000
                        }
                    }
                    val result = ecg.result() ?: throw SessionIssue("ECG contact or signal lost. Touch the electrode gently and try again.")
                    return@coroutineScope result.record("samsung")
                }
                val result = withTimeoutOrNull(kind.seconds*1000L) {
                    samples(type).mapNotNull { sample ->
                        if (body) {
                            val percent = sample.values.getOrNull(9)?.floatValue?.takeIf { it.isFinite() }?.coerceIn(0f,100f)
                            measuredFraction = percent?.div(100f)
                            hint = (percent?.let { "${it.toInt()}% · " } ?: "") + "Keep two fingers on electrodes"
                        } else if (kind == Measure.OXYGEN) {
                            hint = when (sample.values.firstOrNull()?.intValue) {
                                -6 -> throw SessionIssue("Oxygen timed out. Adjust the watch and retry.")
                                -4 -> "Low signal. Keep wrist still"
                                else -> "Measuring oxygen… hold still"
                            }
                        }
                        SamsungMeasurements.terminal(sample)
                    }.first()
                } ?: throw SessionIssue("Measurement timed out. Check contact and retry.")
                return@coroutineScope HealthRecord(UUID.randomUUID().toString(),kind.key,started,utc(),result,"samsung","measured")
            } finally { timer.cancelAndJoin() }
        }
        if (kind == Measure.RUN) throw SessionIssue("Running exercise session is unavailable.")
        require(breathingMinutes in setOf(1,3,5))
        val start = monotonic()
        val startUtc = utc()
        val duration = (if (kind == Measure.BREATHING) breathingMinutes*60 else kind.seconds)*1000L
        val collector = SpotCollector(kind, startUtc)
        val tracker = if (kind == Measure.BREATHING) null else client?.capabilities()?.let { kind.resolve(it) } ?: kind.tracker
        val sensorJob = tracker?.let { type -> launch {
            samples(type).collect { collector.add(it, monotonic()-start) }
            throw SessionIssue("The sensor stopped. Nothing was saved.")
        } }
        var elapsed: Long
        try {
            while (true) {
                elapsed = monotonic()-start
                val offset = if (kind == Measure.BREATHING) 0L else collector.lockElapsed
                if (offset == null && elapsed >= 20_000) throw SessionIssue("No sensor lock. Wear the watch snugly and try again.")
                val active = if (offset == null) 0L else elapsed-offset
                if (active>=duration) break
                val hint=when {
                    kind == Measure.BREATHING -> if ((elapsed/1000)%10<4) "Breathe in gently" else "Breathe out gently"
                    kind == Measure.HEART -> collector.liveBpm?.let { "$it bpm · Hold still" } ?: "Measuring… hold wrist still"
                    offset == null -> "Hold your wrist still. Waiting for a signal."
                    else -> "Keep your wrist still"
                }
                progress(Progress(hint, ((duration-active+999)/1000).toInt(),active.toFloat()/duration))
                wait(minOf(1000,duration-active))
            }
        } finally {
            sensorJob?.cancelAndJoin()
        }
        val end = startUtc+elapsed
        val result = if (kind == Measure.BREATHING) startUtc to mapOf("durationSec" to (duration/1000).toDouble())
            else collector.finish(end)
        HealthRecord(id=UUID.randomUUID().toString(),kind=kind.key,startMs=result.first,endMs=end,
            values=result.second,source=if (kind == Measure.BREATHING) "manual" else collector.source.name.lowercase(),
            quality=if (kind == Measure.STRESS) "unknown" else "measured")
    }
}
