package com.gw7.netbridge.health.measure

import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.health.ipc.HealthCapabilities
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
import kotlin.math.roundToInt

internal enum class Measure(val key: String, val title: String, val seconds: Int, val tracker: String? = null) {
    HEART("heartRate","Heart rate",45,HealthTrackers.HEART_RATE_CONTINUOUS),
    VARIABILITY("hrv","Stress / HRV",60,HealthTrackers.HEART_BEAT_CONTINUOUS),
    BREATHING("breathing","Guided breathing",60),
    OXYGEN("spo2","Blood oxygen",60,HealthTrackers.SPO2_ON_DEMAND),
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

internal data class Progress(val guidance: String, val remaining: Int, val fraction: Float)

internal class SessionIssue(val display: String) : Exception(display)

/** Bounded accumulator for measured heart rates and genuine beat intervals. */
internal class SpotCollector(private val kind: Measure, private val startUtc: Long) {
    var source = SensorSource.WEAR
        private set
    private var first: Long? = null
    private var last: Long? = null
    private var lastClean: Long? = null
    private var heartLastObserved: Long? = null
    private val pulses = ArrayList<Int>()
    private val intervals = ArrayList<Int?>()
    private val flagCounts = sortedMapOf<Int, Int>()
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
    fun telemetrySummary(endUtc: Long): String {
        val diag = Intervals.diagnose(intervals)
        val spanMs = if (first != null && lastClean != null) lastClean!! - first!! else 0L
        val flags = if (flagCounts.isEmpty()) "none" else flagCounts.entries.joinToString("/") { "${it.key}:${it.value}" }
        return "clean=${diag.kept}, bad=$badBeats, out=${diag.outliers}, pairs=${diag.pairs}, gaps=$gapBreaks, spanMs=$spanMs, endLagMs=${lastClean?.let { endUtc - it } ?: -1L}, flags=$flags"
    }
    fun warmupHint(elapsedSec: Long): String = liveBpm?.let { "$it bpm · Waiting for beats…" } ?: when {
        lastStatus == null -> "Starting sensor…"
        lastStatus == -999 -> "Sensor busy with another app"
        lastStatus == -8 || lastStatus == -10 -> "Adjust watch snugly against skin"
        lastStatus == -2 || lastStatus == -3 -> "Hold wrist still"
        warmupCleanStreak > 0 -> "Signal found · $warmupCleanStreak beat${if (warmupCleanStreak == 1) "" else "s"}…"
        rawBeatsSeen -> "Signal found · stabilizing…"
        lastStatus == 0 -> "Preparing sensor…"
        lastStatus == 1 -> "Signal found · waiting for beats…"
        else -> "Warming up sensor… hold wrist still"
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
            if (pulses.size >= 512) throw SessionIssue("Too many sensor updates. Nothing was saved.")
            pulses.add(bpm)
            liveBpm = bpm
            if (first == null) first = t
            if (lockElapsed == null) lockElapsed = elapsed
            last = t
            source = s.source
            return
        }
        if ((s.trackerType != kind.tracker && !(kind in setOf(Measure.VARIABILITY, Measure.STRESS) &&
                s.source == SensorSource.SAMSUNG && s.trackerType == HealthTrackers.HEART_RATE_CONTINUOUS)) ||
            t < startUtc - 5_000 || t > startUtc + elapsed + 5_000 || t <= (last ?: -1L)) return
        lastStatus = status
        recordFlag(status)
        if (status != 1 && status != 0) {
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
        source = s.source
        val lastAt = lastClean ?: last
        when (kind) {
            Measure.VARIABILITY, Measure.STRESS -> {
                val values = SamsungMeasurements.intervals(s)
                val rawCount = s.values.getOrNull(3)?.intValue ?: 0
                val cleanCount = values.count { it != null }
                // Distinguish empty/zero-beat 1s ticks (common at resting HR < 60 bpm) from real
                // rejected beats (ibi in 300..2000 with bad accuracy) so valid consecutive pairs survive.
                var rawIntervalSum = 0
                val filteredValues = buildList<Int?> {
                    val v = s.values
                    val n = (v.getOrNull(3)?.intValue ?: 0).coerceIn(0, ((v.size - 4).coerceAtLeast(0)) / 2)
                    for (k in 0 until n) {
                        val ibi = v[4 + 2 * k].intValue
                        val acc = v[5 + 2 * k].intValue
                        if (ibi == null || ibi == 0) continue
                        if (ibi in 300..2000) rawIntervalSum += ibi
                        add(ibi.takeIf { it in 300..2000 && acc == 0 })
                    }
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
                } else {
                    // Already locked: ignore empty/zero-beat ticks and allow brief flag=0 dips with clean IBIs.
                    if (filteredValues.isEmpty()) {
                        s.values.firstOrNull()?.intValue?.takeIf { it in 20..250 }?.let { liveBpm = it }
                        if (lastAt != null && s.timestampMs - lastAt > 3_500L) interrupted = true
                        return
                    }
                    if (status == 0 && cleanCount == 0) {
                        badBeats += filteredValues.size
                        badBeatStreak += filteredValues.size
                        interrupted = true
                        last = s.timestampMs
                        if (intervals.lastOrNull() != null) intervals.add(null)
                        return
                    }
                }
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
                if (intervals.size + filteredValues.size > 512) throw SessionIssue("Too many sensor updates. Nothing was saved.")
                beatCount += good.size
                for (ibi in filteredValues) {
                    if (ibi == null) { badBeats++; badBeatStreak++ } else badBeatStreak = 0
                }
                s.values.firstOrNull()?.intValue?.takeIf { it in 20..250 }?.let { liveBpm = it }
                intervals.addAll(filteredValues)
                if (good.isNotEmpty()) lastClean = s.timestampMs
            }
            else -> return
        }
        if (lockElapsed == null) lockElapsed = elapsed
        if (first == null) first = s.timestampMs
        last = s.timestampMs
    }

    // TYPE_HEART_RATE is on-change: one fresh, contact-qualified hardware BPM is
    // a measured spot reading. Silence isn't additional evidence or an interval.
    val heartReady: Boolean get() = kind == Measure.HEART && liveBpm != null && pulses.isNotEmpty()
    fun hasValidIntervals(): Boolean = Intervals.analyze(intervals) != null
    fun recordedEnd(endUtc: Long): Long = if (kind == Measure.HEART) last?.coerceIn(startUtc, endUtc) ?: endUtc else endUtc

    fun finish(endUtc: Long): Pair<Long, Map<String, Double>> {
        val a = first ?: throw SessionIssue("No reliable reading. Adjust the watch and try again.")
        val b = last ?: throw SessionIssue("No reliable reading.")
        val endLagMax = if (kind in setOf(Measure.VARIABILITY, Measure.STRESS)) 20_000L else 6_000L
        if (endUtc-b !in -5000L..endLagMax) throw SessionIssue("Lost the sensor signal. Nothing was saved.")
        val start = if (kind == Measure.HEART) a.coerceIn(startUtc, endUtc) else maxOf(startUtc, a)
        return start to when (kind) {
            Measure.HEART -> {
                if (!heartReady) throw SessionIssue("Too few heart-rate samples. Nothing was saved.")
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
                    val flags = if (flagCounts.isEmpty()) "none" else flagCounts.entries.joinToString("/") { "${it.key}:${it.value}" }
                    throw SessionIssue("Not enough clean beat intervals (clean=${diag.kept}, bad=$badBeats, pairs=${diag.pairs}, flags=$flags). Nothing was saved.")
                }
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
    private val onFlush: (suspend (String) -> Unit)? = null,
) {
    private var resolvedTracker: String? = null
    private var profile: TrackerUserProfile? = null
    constructor(client: HealthPlatformClient, caps: com.gw7.netbridge.health.ipc.HealthCapabilities?,
                resolvedTracker: String?, profile: TrackerUserProfile? = null) : this({ tracker ->
        kotlinx.coroutines.flow.flow {
            val route = requireNotNull(caps)
            val publicSpot = tracker == HealthTrackers.HEART_RATE_CONTINUOUS && route.samsungName(tracker) == null
            client.batchesResolved(route, tracker, profile, foregroundSpot = publicSpot).collect { batch ->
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
    }) { this.resolvedTracker = resolvedTracker; this.profile = profile }

    suspend fun run(kind: Measure, breathingMinutes: Int, progress: (Progress) -> Unit): HealthRecord = coroutineScope {
        if (kind in setOf(Measure.OXYGEN, Measure.TEMPERATURE, Measure.BODY, Measure.MFBIA, Measure.ECG)) {
            val type = resolvedTracker ?: kind.tracker!!
            val started = utc()
            val ecg = if (kind == Measure.ECG) EcgContactCollector() else null
            val body = kind == Measure.BODY || kind == Measure.MFBIA
            if (body && profile == null) throw SessionIssue("Save a confirmed profile first.")
            var hint = when {
                body -> "Touch both electrodes and keep arms apart"
                ecg != null -> "Touch electrode gently"
                else -> "Measuring… hold wrist still"
            }
            var measuredFraction: Float? = if (body) 0f else null
            val clock = monotonic()
            progress(Progress(hint, kind.seconds, measuredFraction ?: 0f))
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
                        val terminal = if (body) null else SamsungMeasurements.terminal(sample)
                        if (body) {
                            val fraction = SamsungMeasurements.bodyFraction(sample)
                            if (fraction != null) measuredFraction = fraction
                            hint = (fraction?.let { "${(it*100).roundToInt()}% · " } ?: "") + SamsungMeasurements.bodyHint(sample)
                            progress(Progress(hint, (kind.seconds - ((monotonic()-clock)/1000).toInt()).coerceAtLeast(0), measuredFraction ?: 0f))
                        } else if (kind == Measure.OXYGEN) {
                            val status = sample.values.firstOrNull()?.intValue
                            if (status == 2 && terminal == null) {
                                throw SessionIssue("Low-quality oxygen reading discarded. Snug the watch and retry.")
                            }
                            val nextHint = when (status) {
                                -6 -> throw SessionIssue("Oxygen timed out. Snug the watch 1 finger above wrist bone and retry.")
                                -5 -> "Low signal · snug watch 1 finger above wrist bone"
                                -4 -> "Movement detected · rest elbow still"
                                else -> "Measuring oxygen… hold still"
                            }
                            if (nextHint != hint) {
                                hint = nextHint
                                val elapsed = (monotonic() - clock).coerceIn(0, kind.seconds * 1000L)
                                progress(Progress(hint, (kind.seconds - (elapsed / 1000).toInt()).coerceAtLeast(0), elapsed / (kind.seconds * 1000f)))
                            }
                        }
                        if (body) SamsungMeasurements.terminal(sample) else terminal
                    }.first()
                } ?: throw SessionIssue("Measurement timed out. Check contact and retry.")
                return@coroutineScope HealthRecord(UUID.randomUUID().toString(),kind.key,started,utc(),result,"samsung","measured")
            } finally { timer.cancelAndJoin() }
        }
        if (kind == Measure.RUN) throw SessionIssue("Running exercise session is unavailable.")
        require(breathingMinutes in setOf(1,3,5))
        val start = monotonic()
        val startUtc = utc()
        val duration = when (kind) {
            Measure.HEART -> 1_000L // briefly show live BPM and consume the whole delivered batch
            Measure.BREATHING -> breathingMinutes * 60_000L
            else -> kind.seconds * 1_000L
        }
        val warmupLimit = if (kind in setOf(Measure.HEART, Measure.VARIABILITY, Measure.STRESS)) 45_000L else 20_000L
        val collector = SpotCollector(kind, startUtc)
        val tracker = if (kind == Measure.BREATHING) null else resolvedTracker ?: kind.tracker
        fun currentHint(elapsed: Long, offset: Long?): String = when {
            kind == Measure.BREATHING -> if ((elapsed/1000)%10<4) "Breathe in gently" else "Breathe out gently"
            offset == null -> collector.warmupHint(elapsed / 1000)
            kind == Measure.HEART -> collector.liveBpm?.let { "$it bpm · Hold still" } ?: "Check wrist contact"
            collector.badBeatStreak >= 8 -> "Adjust strap snugly · hold still"
            else -> collector.liveBpm?.let { "$it bpm · ${collector.beatCount} beats · Hold still" } ?: "${collector.beatCount} beats · Hold still"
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
            throw SessionIssue("The sensor stopped. Nothing was saved.")
        } }
        val flushJob = if (tracker != null && onFlush != null && tracker.endsWith("CONTINUOUS")) launch {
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
                if (offset == null && elapsed >= warmupLimit) throw SessionIssue("No sensor lock. Wear the watch snugly and try again.")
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
