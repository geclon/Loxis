package com.gw7.netbridge.health.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.gw7.netbridge.R
import android.os.SystemClock
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.Intervals
import com.gw7.netbridge.health.measure.SamsungMeasurements
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Three-axis variance, including changes of orientation. Missing samples never imply rest. */
internal class WristMotion {
    private val mean = DoubleArray(3)
    private var sum = 0.0
    private var count = 0
    fun add(axes: List<SensorValue>) {
        if (axes.size != 3 || axes.any { it.floatValue?.isFinite() != true }) return
        count++
        for (i in mean.indices) {
            val value = axes[i].floatValue!!.toDouble()
            val delta = value - mean[i]
            mean[i] += delta/count
            sum += delta*(value - mean[i])
        }
    }
    val enoughSamples get() = count >= 8
    fun still() = enoughSamples && sum/(count-1) < 0.65 && mean.sumOf { it*it } in 64.0..144.0
}

internal suspend fun stillWrist(c: Context): Boolean {
    val motion = WristMotion()
    return try {
        withTimeoutOrNull(6_000) {
            PublicSensorClient(c).samples(HealthTrackers.ACCELEROMETER_CONTINUOUS).take(12).collect { motion.add(it.values) }
        }
        motion.still()
    } catch (_: HealthClientException) { false }
}

// Android's public batching API bounds FIFO latency even when the screen is off.
internal const val STILL_BATCH_US = 4_000_000
internal fun validStillPulse(sample: SensorSample, start: Long, now: Long) =
    sample.source == SensorSource.WEAR && sample.trackerType == HealthTrackers.HEART_RATE_CONTINUOUS &&
        sample.timestampMs in start..now && now-sample.timestampMs <= 15_000L &&
        sample.values.getOrNull(2)?.intValue == 1 &&
        sample.values.firstOrNull()?.intValue?.let { it in 20..250 } == true

internal suspend fun firstStillPulse(start: Long, now: () -> Long, read: (Int) -> Flow<SensorSample>): SensorSample =
    read(STILL_BATCH_US).first { validStillPulse(it, start, now()) }

internal suspend fun publicStillMotion(samples: Flow<SensorSample>): Boolean {
    var motion = WristMotion()
    var windowStart = -1L
    var last = -1L
    var found = false
    withTimeoutOrNull(8_000L) {
        samples.takeWhile { sample ->
            val t = sample.timestampMs
            if (t <= last || sample.source != SensorSource.WEAR ||
                sample.trackerType != HealthTrackers.ACCELEROMETER_CONTINUOUS ||
                sample.values.size != 3 || sample.values.any { it.floatValue?.isFinite() != true }) return@takeWhile true
            if (windowStart < 0) windowStart = t
            last = t
            motion.add(sample.values)
            if (motion.enoughSamples && last - windowStart >= 1200L) {
                if (motion.still()) { found = true; return@takeWhile false }
                // Slide to a fresh 1.2 s window if brief wrist movement occurred.
                motion = WristMotion()
                windowStart = -1L
            }
            true
        }.collect()
    }
    return found
}

internal enum class StillResult(val labelRes: Int) {
    IN_PROGRESS(R.string.hw_check_checking),
    SAVED(R.string.wear_measure_hr_saved),
    NO_READING(R.string.hw_check_no_reading),
    NOT_STILL(R.string.hw_check_motion),
    UNAVAILABLE(R.string.health_feature_sensor_unavailable),
    PERMISSION(R.string.health_feature_sensor_permission_needed),
    POWER(R.string.hw_check_power),
    BUSY(R.string.hw_check_busy),
    NIGHT(R.string.hw_check_night),
    PAUSED(R.string.hw_check_paused),
    POLICY(R.string.health_feature_samsung_sensor_denied),
    STORE_REJECTED(R.string.health_feature_not_saved_check_storage),
    INTERRUPTED(R.string.hw_check_interrupted),
    SYSTEM(R.string.hw_check_delayed)
}

internal class RestAlert(private val settings: HealthSettings) {
    private var start = 0L
    private var last = -1L
    private var fired = false
    fun motion(time: Long, still: Boolean) {
        if (!still || time - last !in 1..5000) { start = time; fired = false }
        last = time
    }
    fun check(time: Long, bpm: Int): Boolean {
        if (!settings.alerts || last < 0 || time-last !in 0..35_000 || last-start < 600_000) return false
        val outside = (settings.highAlert && bpm >= settings.highBpm) || (settings.lowAlert && bpm <= settings.lowBpm)
        if (!outside) fired = false
        if (!outside || fired) return false
        fired = true
        return true
    }
}

/** Preserve independent HR and true-beat routes. Capability alone is not a grant. */
internal fun requestedStillTrackers(settings: HealthSettings): Set<String> = buildSet {
    if (settings.checkStill) {
        if (settings.heartRateMode == HeartRateMode.EVERY_10_MIN_STILL)
            add(HealthTrackers.HEART_RATE_CONTINUOUS)
        if (settings.stressMode == StressMode.CONTINUOUS)
            add(HealthTrackers.HEART_BEAT_CONTINUOUS)
    }
}

internal data class StillRoutes(val trackers: Set<String>, val failure: StillResult?)

internal fun stillRoutes(settings: HealthSettings, caps: Set<String>, granted: (String) -> Boolean): StillRoutes {
    val requested = requestedStillTrackers(settings)
    val advertised = requested.intersect(caps)
    val selected = advertised.filterTo(mutableSetOf(), granted)
    val motion = HealthTrackers.ACCELEROMETER_CONTINUOUS
    val failure = when {
        requested.isEmpty() -> StillResult.INTERRUPTED
        advertised.isEmpty() || motion !in caps -> StillResult.UNAVAILABLE
        selected.isEmpty() || !granted(motion) -> StillResult.PERMISSION
        else -> null
    }
    return StillRoutes(if (failure == null) selected else emptySet(), failure)
}

internal class HeartMonitor(private val context: Context, private val store: HealthRecordStore, private val settings: HealthSettings) {
    private val client = HealthPlatformClient(context)
    private val alerts = RestAlert(settings)
    @Volatile private var activeStillRoute: String? = null
    internal fun activeStillRouteGranted(): Boolean =
        activeStillRoute?.let { HealthPermissions.backgroundAllowedFor(context, it, SensorSource.WEAR) } ?: true

    /** Short, on-device capture. Public HR is an on-change sensor: a steady pulse need
     * not produce five events. Store only an actual, in-session, contact-qualified value.
     * No fallback from a denied provider and no inferred beat intervals. */
    suspend fun stillWindow(revision: Long = HealthBackground.consentRevision.value,
                            sessionAllowed: () -> Boolean = { true },
                            onContactQualifiedHrSaved: () -> Unit = {}): StillResult {
        val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        val beat = HealthTrackers.HEART_BEAT_CONTINUOUS
        val motion = HealthTrackers.ACCELEROMETER_CONTINUOUS
        val public = PublicSensorClient(context)
        fun granted(type: String) = HealthPermissions.backgroundAllowedFor(context, type, SensorSource.WEAR)
        val caller = currentCoroutineContext().job
        fun live() = caller.isActive && sessionAllowed() && HealthBackground.consentRevision.value == revision &&
            settings.checkStill && !HealthBackground.manual.value && !powerPaused(context) && !client.policyBlocked()
        suspend fun allowed() = live() && store.settings() == settings && !store.paused(System.currentTimeMillis()) && live()
        // Resolve supported and independently granted routes before acquiring the
        // CPU lock or opening the motion sensor (notably stress-only without IBI).
        if (!allowed()) return StillResult.INTERRUPTED
        val routes = stillRoutes(settings, public.getSupportedHealthTrackerTypes(), ::granted)
        routes.failure?.let { return it }
        if (!allowed() || !granted(motion) || routes.trackers.none(::granted)) return StillResult.INTERRUPTED
        val lock = context.getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Loxis:StillHeart")
        var holdStart: Long? = null
        val deadline = SystemClock.elapsedRealtime() + 105_000L
        fun acquireHold() {
            if (lock?.isHeld == true) return
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) return
            lock?.acquire(remaining)
            if (lock?.isHeld == true) {
                holdStart = SystemClock.elapsedRealtime()
                StillAudit.count("wakeLockAcquisitions")
            }
        }
        fun releaseHold() {
            if (lock?.isHeld == true) lock.release()
            holdStart?.let {
                StillAudit.count("requestedWakeLockMs", (minOf(SystemClock.elapsedRealtime(), deadline) - it).coerceAtLeast(0L))
            }
            holdStart = null
        }
        return try {
            acquireHold()
            if (!live() || !granted(motion) || routes.trackers.none(::granted)) return StillResult.INTERRUPTED
            activeStillRoute = motion
            val still = StillAudit.measure("motion") { publicStillMotion(public.samples(motion)) }
            if (!live()) return StillResult.INTERRUPTED
            if (!granted(motion) || routes.trackers.none(::granted)) return StillResult.PERMISSION
            if (!still) return StillResult.NOT_STILL
            val started = System.currentTimeMillis()
            var saved = false
            var rejected = false
            if (tracker in routes.trackers && granted(tracker)) {
                activeStillRoute = tracker
                val sample = StillAudit.measure("hr") {
                    withTimeoutOrNull(if (settings.stressMode == StressMode.CONTINUOUS) 28_000L else 43_000L) {
                        firstStillPulse(started, System::currentTimeMillis) { latency -> public.samples(tracker, batchUs = latency, preferWakeUp = true) }
                    }
                }
                // Never hold the capture CPU lock while waiting for a potentially
                // blocked SQLite writer. Reacquire only for a later real sensor.
                releaseHold()
                if (sample != null && granted(tracker) && allowed()) {
                    val t = sample.timestampMs
                    saved = store.appendStill(HealthRecord(stableId("monitor/hr/$t"), "heartRate", t, t,
                        mapOf("bpm" to sample.values[0].intValue!!.toDouble()), "wear", "measured"),
                        settings, revision) { live() && granted(tracker) }
                    if (saved) onContactQualifiedHrSaved()
                    rejected = !saved
                }
            }
            if (beat in routes.trackers && granted(beat) && live()) {
                releaseHold()
                if (!allowed()) return if (saved) StillResult.SAVED else StillResult.INTERRUPTED
                if (SystemClock.elapsedRealtime() >= deadline) return if (saved) StillResult.SAVED else StillResult.NO_READING
                acquireHold()
                activeStillRoute = beat
                val intervals = mutableListOf<Int?>()
                var first = 0L
                var last = 0L
                val baseline = System.currentTimeMillis()
                val result = StillAudit.measure("beat") { withTimeoutOrNull(63_000L) {
                    public.samples(beat, batchUs = STILL_BATCH_US).mapNotNull { sample ->
                        val t = sample.timestampMs
                        if (t !in baseline..System.currentTimeMillis() || t <= last) return@mapNotNull null
                        val ibi = sample.values.getOrNull(4)?.intValue?.takeIf { it in 300..2000 } ?: return@mapNotNull null
                        if (last > 0L && t-last > 2500L) intervals.add(null)
                        if (first == 0L) first = t
                        last = t
                        intervals.add(ibi)
                        Intervals.analyze(intervals)
                    }.first()
                } }
                releaseHold()
                if (result != null && granted(beat) && allowed()) {
                    val record = HealthRecord(stableId("monitor/stress/$first"), "stress", first, last,
                        mapOf("sdnnMs" to result.sdnnMs, "rmssdMs" to result.rmssdMs), "wear", "unknown")
                    val prepared = store.stressWithBaseline(record)
                    val accepted = store.appendStill(prepared, settings, revision) { live() && granted(beat) }
                    rejected = rejected || !accepted
                    saved = saved || accepted
                }
            }
            when {
                saved -> StillResult.SAVED
                rejected -> StillResult.STORE_REJECTED
                routes.trackers.none(::granted) -> StillResult.PERMISSION
                else -> StillResult.NO_READING
            }
        } catch (e: HealthClientException) {
            if (e.reason == HealthFailure.PERMISSION_DENIED) StillResult.PERMISSION else StillResult.UNAVAILABLE
        } finally {
            activeStillRoute = null
            releaseHold()
        }
    }

    suspend fun continuous() = coroutineScope {
        if (settings.alerts) launch {
            var motion = WristMotion()
            var n = 0
            try {
                PublicSensorClient(context).samples(HealthTrackers.ACCELEROMETER_CONTINUOUS, batchUs = 30_000_000).collect {
                    motion.add(it.values)
                    if (++n == 12) {
                        synchronized(alerts) { alerts.motion(it.timestampMs, motion.still()) }
                        motion = WristMotion()
                        n = 0
                    }
                }
            } catch (_: HealthClientException) { /* No rest evidence, no alerts. */ }
        }
        collectHeart(single = false)
    }

    private suspend fun collectHeart(single: Boolean) {
        val started = System.currentTimeMillis()
        val stress = settings.stressMode == StressMode.CONTINUOUS
        val hr = settings.heartRateMode != HeartRateMode.MANUAL_ONLY
        val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        val caps = client.capabilities()
        val type = if (stress && tracker !in caps.samsung && !hr) HealthTrackers.HEART_BEAT_CONTINUOUS else tracker
        val beats = mutableListOf<Int?>()
        val pulses = mutableListOf<Int>()
        var window = started
        var last = -1L
        var nextPowerCheck = started
        if (HealthBackground.manual.value) return
        client.batchesResolved(caps, type).takeWhile { batch ->
            if (HealthBackground.manual.value) return@takeWhile false
            val now = System.currentTimeMillis()
            if (now >= nextPowerCheck) {
                if (powerPaused(context) || !HealthPermissions.backgroundAllowedFor(context,type,batch.source)) return@takeWhile false
                nextPowerCheck = now + 5000
            }
            for (sample in batch.samples) {
                val t = sample.timestampMs
                if (t !in started-5000..now+5000 || t <= last) continue
                if (last >= 0 && t-last > 5000) beats.add(null)
                last = t
                if (sample.values.getOrNull(2)?.intValue != 1) { if (beats.isNotEmpty()) beats.add(null); continue }
                val bpm = sample.values.firstOrNull()?.intValue?.takeIf { it in 20..250 }
                if (hr && bpm != null && pulses.size < 512) {
                    pulses.add(bpm)
                    if (synchronized(alerts) { alerts.check(t,bpm) }) notifyAlert(bpm)
                }
                if (stress && beats.size < 512) beats.addAll(SamsungMeasurements.intervals(sample))
            }
            val end = maxOf(window, minOf(now, last))
            val ready = if (single && !stress) {
                (pulses.size >= 3 && end - window >= 6_000) || pulses.size >= 5
            } else {
                end - window >= 60_000
            }
            if (!ready) return@takeWhile true
            val source = batch.source.name.lowercase()
            if (pulses.size >= 3) {
                pulses.sort()
                val record = HealthRecord(stableId("monitor/hr/$window"),"heartRate",window,end,
                    mapOf("bpm" to pulses[pulses.size/2].toDouble()),source,"measured")
                if (!store.append(record,settings)) return@takeWhile false
            }
            if (stress) Intervals.analyze(beats)?.let {
                val record = HealthRecord(stableId("monitor/stress/$window"), "stress", window,end,
                    mapOf("sdnnMs" to it.sdnnMs,"rmssdMs" to it.rmssdMs),source,"unknown")
                if (!store.append(store.stressWithBaseline(record),settings)) return@takeWhile false
            }
            window = end
            pulses.clear()
            beats.clear()
            !single
        }.collect()
    }

    private fun notifyAlert(bpm: Int) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "loxis_resting_hr"
        val title = context.getString(R.string.hw_resting_hr)
        val pulse = context.getString(R.string.wear_workout_hr, bpm)
        manager.createNotificationChannel(NotificationChannel(channel, title, NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(0x4c4801, Notification.Builder(context, channel).setContentTitle("$title · $pulse")
            .setContentText(context.getString(R.string.hw_resting_hr_alert))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(android.R.drawable.ic_dialog_info).build())
    }
}
