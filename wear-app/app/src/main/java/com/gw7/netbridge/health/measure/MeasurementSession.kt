package com.gw7.netbridge.health.measure

import android.os.SystemClock
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.sync.HealthRecord
import java.util.UUID
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

internal enum class Measure(val key: String, val title: String, val seconds: Int, val tracker: String? = null) {
    HEART("heartRate","Heart rate",20,HealthTrackers.HEART_RATE_CONTINUOUS),
    VARIABILITY("hrv","Beat variability",60,HealthTrackers.HEART_BEAT_CONTINUOUS),
    BREATHING("breathing","Guided breathing",60),
    OXYGEN("spo2","Blood oxygen",30),
    TEMPERATURE("skinTemp","Wrist temperature",10),
    BODY("bia","Body composition",0),
    ECG("ecg","ECG trace",30),
    RUN("sweatLoss","Run sweat loss",0);

    fun supported(capabilities: Set<String>) = this == BREATHING || tracker in capabilities
    val needsPartner get() = this != BREATHING && tracker == null
}

internal data class Progress(val guidance: String, val remaining: Int, val fraction: Float)

internal class SessionIssue(val display: String) : Exception(display)

/** Bounded accumulator for the public HR / true beat-event backends. Never infer IBI from BPM. */
internal class SpotCollector(private val kind: Measure, private val startUtc: Long) {
    private var first: Long? = null
    private var last: Long? = null
    private val pulses = ArrayList<Int>()
    private val intervals = ArrayList<Int?>()
    var lockElapsed: Long? = null
        private set
    fun add(s: SensorSample, elapsed: Long) {
        if (s.trackerType != kind.tracker || s.timestampMs < startUtc || s.timestampMs > startUtc + elapsed + 1_000 ||
            s.timestampMs <= (last ?: -1L) || s.values.getOrNull(2)?.intValue != 1) return
        val lastAt = last
        when (kind) {
            Measure.HEART -> {
                val bpm = s.values.firstOrNull()?.intValue?.takeIf { it in 1..500 } ?: return
                if (pulses.size >= 512) throw SessionIssue("Too many sensor updates. Nothing was saved.")
                pulses.add(bpm)
            }
            Measure.VARIABILITY -> {
                val interval = s.values.getOrNull(4)?.intValue
                if (s.values.getOrNull(3)?.intValue != 1 || s.values.getOrNull(5)?.intValue != 0 ||
                    interval == null || interval !in 300..2000) return
                if (intervals.size >= 512) throw SessionIssue("Too many sensor updates. Nothing was saved.")
                // The public sensor sends one accepted peak at a time. Never bridge a missed peak.
                if (lastAt != null && kotlin.math.abs((s.timestampMs - lastAt) - interval) > 10) intervals.add(null)
                intervals.add(interval)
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
        if (endUtc-b !in -1000L..4_000L) throw SessionIssue("Lost the sensor signal. Nothing was saved.")
        return a to when (kind) {
            Measure.HEART -> {
                if (b-a < 12_000 || pulses.size < 3) throw SessionIssue("Too few heart-rate samples. Nothing was saved.")
                val sorted = pulses.sorted()
                mapOf("bpm" to (sorted[(sorted.size-1)/2] + sorted[sorted.size/2])/2.0)
            }
            Measure.VARIABILITY -> {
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
    constructor(client: HealthPlatformClient) : this({ client.samples(it) })

    suspend fun run(kind: Measure, breathingMinutes: Int, progress: (Progress) -> Unit): HealthRecord = coroutineScope {
        if (kind.needsPartner) throw SessionIssue("This build has no authorized source for this sensor.")
        require(breathingMinutes in setOf(1,3,5))
        val start = monotonic()
        val startUtc = utc()
        val duration = (if (kind == Measure.BREATHING) breathingMinutes*60 else kind.seconds)*1000L
        val collector = SpotCollector(kind, startUtc)
        val sensorJob = kind.tracker?.let { type -> launch {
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
            values=result.second,source=if (kind == Measure.BREATHING) "manual" else "wear",
            quality="measured")
    }
}
