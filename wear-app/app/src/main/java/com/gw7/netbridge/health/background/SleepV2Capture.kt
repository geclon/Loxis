package com.gw7.netbridge.health.background

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.sqrt

private const val EPOCH_MS = 30_000L
private const val MAX_EPOCHS = 1440

/** Each 40 ms bin averages valid axes before taking the magnitude. Empty bins stay empty. */
internal class SleepEpoch(private val start: Long) {
    private val counts = IntArray(750)
    private val axes = Array(3) { DoubleArray(750) }
    private val beats = sortedMapOf<Int, Int>()
    fun motion(sample: SensorSample) {
        if (sample.source != SensorSource.WEAR || sample.trackerType != HealthTrackers.ACCELEROMETER_CONTINUOUS) return
        val offset = sample.timestampMs - start
        if (offset !in 0 until EPOCH_MS) return
        val xyz = (0..2).map { sample.values.getOrNull(it)?.floatValue?.toDouble() }
        if (xyz.any { it == null || !it.isFinite() || it !in -200.0..200.0 }) return
        val bin = (offset / 40).toInt()
        if (counts[bin] >= 32) return
        counts[bin]++
        xyz.forEachIndexed { axis, value -> axes[axis][bin] += requireNotNull(value) }
    }

    fun addBeat(timeMs: Long, intervalMs: Int) {
        val offset = timeMs - start
        if (intervalMs !in 300..2000 || offset !in 0 until EPOCH_MS || beats.size >= 128) return
        beats.putIfAbsent(offset.toInt(), intervalMs)
    }

    fun beat(sample: SensorSample) {
        if (sample.source != SensorSource.WEAR || sample.trackerType != HealthTrackers.HEART_BEAT_CONTINUOUS ||
            sample.values.getOrNull(2)?.intValue != 1 || sample.values.getOrNull(3)?.intValue != 1 ||
            sample.values.getOrNull(5)?.intValue != 0) return
        val interval = sample.values.getOrNull(4)?.intValue ?: return
        addBeat(sample.timestampMs, interval)
    }

    fun record(session: Long): HealthRecord {
        val magnitudes = counts.indices.filter { counts[it] > 0 }.map { bin ->
            sqrt(axes.sumOf { axis -> axis[bin] * axis[bin] }) / counts[bin]
        }
        val values = mutableMapOf("sessionMs" to session.toDouble(), "accSamples" to magnitudes.size.toDouble())
        if (magnitudes.size >= 675) {
            val mean = magnitudes.average()
            values["motionVariance"] = magnitudes.sumOf { (it - mean) * (it - mean) } / (magnitudes.size - 1)
        }
        if (beats.size >= 6) {
            val sorted = beats.values.sorted()
            val median = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
            values["hrMedianBpm"] = 60_000.0 / median
            values["hrMinBpm"] = 60_000.0 / sorted.last()
        }
        if (beats.size >= 20 && beats.lastKey() - beats.firstKey() >= 20_000) {
            val mean = beats.values.average()
            values["sdnnMs"] = sqrt(beats.values.sumOf { (it - mean) * (it - mean) } / (beats.size - 1))
            val squaredDiffs = beats.entries.zipWithNext().mapNotNull { (a, b) ->
                if (kotlin.math.abs(b.key - a.key - b.value) > 100) null
                else (b.value - a.value).toDouble().let { it * it }
            }
            if (squaredDiffs.size >= 19) values["rmssdMs"] = sqrt(squaredDiffs.average())
        }
        val payload = if (beats.isEmpty()) null else {
            val bytes = ByteBuffer.allocate(4 * beats.size).order(ByteOrder.LITTLE_ENDIAN)
            for ((offset, interval) in beats) bytes.putShort(offset.toShort()).putShort(interval.toShort())
            Base64.getEncoder().encodeToString(bytes.array())
        }
        return HealthRecord(stableId("sleepV2/$session/$start"), "sleepEpoch", start, start + EPOCH_MS,
            values, "wear", if (magnitudes.isEmpty() && beats.isEmpty()) "unknown" else "measured", payload)
    }
}

/** A stable, bounded 30 s UTC grid. Late callbacks cannot rewrite previously emitted epochs. */
internal class SleepEpochGrid(val session: Long, val limit: Int = MAX_EPOCHS) {
    init { require(session >= 0 && session % EPOCH_MS == 0L && limit in 1..MAX_EPOCHS) }
    private val windows = mutableMapOf<Long, SleepEpoch>()
    val end = session + limit * EPOCH_MS
    var next = session
        private set

    @Synchronized fun add(sample: SensorSample, now: Long) {
        val time = sample.timestampMs
        // No historical replay or future timestamps. If storage stalls, retain at most
        // three pending epochs rather than accumulating a whole night of raw axes.
        if (time < next || time >= minOf(end, next + 3 * EPOCH_MS) || time > now) return
        val slot = session + (time - session) / EPOCH_MS * EPOCH_MS
        val epoch = windows.getOrPut(slot) { SleepEpoch(slot) }
        when (sample.trackerType) {
            HealthTrackers.ACCELEROMETER_CONTINUOUS -> epoch.motion(sample)
            HealthTrackers.HEART_BEAT_CONTINUOUS -> epoch.beat(sample)
        }
    }

    @Synchronized fun addBeat(timeMs: Long, intervalMs: Int, now: Long) {
        // Allow small forward clock skew between Samsung hubUtc and monotonic wallAt.
        if (timeMs < next || timeMs >= minOf(end, next + 3 * EPOCH_MS) || timeMs > now + 2_000L) return
        val slot = session + (timeMs - session) / EPOCH_MS * EPOCH_MS
        windows.getOrPut(slot) { SleepEpoch(slot) }.addBeat(timeMs, intervalMs)
    }

    fun takeElapsed(through: Long): HealthRecord? {
        val snapshot = synchronized(this) {
            if (next >= end || next + EPOCH_MS > through) return null
            (windows.remove(next) ?: SleepEpoch(next)).also { next += EPOCH_MS }
        }
        return snapshot.record(session)
    }
}

internal enum class SleepV2State { ACTIVE, NATURAL_END, INTERRUPTED }

/** Two long-lived listeners; no registration churn/constructed samples between epochs.
 * The end marker makes a complete session eligible for retrospective iPhone inference.
 * Manual preemption, power/consent loss, queue errors and process interruption are not ends. */
internal suspend fun captureSleepEpochs(
    grid: SleepEpochGrid,
    now: () -> Long,
    state: suspend () -> SleepV2State,
    samples: (String) -> kotlinx.coroutines.flow.Flow<SensorSample>,
    append: suspend (HealthRecord) -> Boolean,
    waitMs: suspend (Long) -> Unit = { delay(it) },
    beatTracker: String = HealthTrackers.HEART_BEAT_CONTINUOUS,
    beatSource: SensorSource = SensorSource.WEAR,
    onBeatFlush: (suspend () -> Unit)? = null,
    autoAwakeMotionExit: Boolean = false,
) {
    if (state() != SleepV2State.ACTIVE) return
    var committedEnd = grid.session
    var interrupted = false
    var awakeByMotion = false
    var highMotionEpochs = 0
    suspend fun writeThrough(through: Long) {
        while (!interrupted) {
            currentCoroutineContext().ensureActive()
            val record = grid.takeElapsed(through) ?: break
            // Once the DB transaction starts, record its outcome before cancellation.
            // append revalidates local consent, session generation and pause in that transaction.
            withContext(NonCancellable) {
                if (append(record)) committedEnd = record.endMs else interrupted = true
            }
            if (autoAwakeMotionExit && record.kind == "sleepEpoch") {
                val variance = record.values["motionVariance"]
                if (variance != null && variance >= 0.35) {
                    if (++highMotionEpochs >= 4) { awakeByMotion = true; break }
                } else if (variance != null) {
                    highMotionEpochs = 0
                }
            }
        }
    }
    try {
        coroutineScope {
            val jobs = mutableListOf<Job>()
            jobs.add(launch {
                samples(HealthTrackers.ACCELEROMETER_CONTINUOUS).collect { sample -> grid.add(sample, now()) }
                throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Sleep sensor stopped")
            })
            jobs.add(launch {
                val sequencer = if (beatSource == SensorSource.SAMSUNG) SamsungBeatSequencer() else null
                samples(beatTracker).collect { sample ->
                    val current = now()
                    if (sequencer != null) {
                        for ((beatTime, ibi) in sequencer.process(sample)) {
                            grid.addBeat(beatTime, ibi, current)
                        }
                    } else {
                        grid.add(sample, current)
                    }
                }
                throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Sleep sensor stopped")
            })
            val flushIntervalMs = if (beatSource == SensorSource.SAMSUNG) 12_000L else 25_000L
            val graceMs = if (beatSource == SensorSource.SAMSUNG) 35_000L else 2_000L
            if (onBeatFlush != null) {
                jobs.add(launch {
                    while (true) {
                        waitMs(flushIntervalMs)
                        onBeatFlush()
                    }
                })
            }
            try {
                while (grid.next < grid.end && !interrupted) {
                    // Permission/power/consent checks run even if neither sensor emits.
                    val wait = (grid.next + EPOCH_MS + graceMs - now()).coerceIn(0, 5_000)
                    if (wait > 0) waitMs(wait)
                    currentCoroutineContext().ensureActive()
                    when (state()) {
                        SleepV2State.INTERRUPTED -> { interrupted = true; break }
                        SleepV2State.NATURAL_END -> {
                            if (onBeatFlush != null) withTimeoutOrNull(2_000) { onBeatFlush() }
                            break
                        }
                        SleepV2State.ACTIVE -> {
                            writeThrough(now() - graceMs)
                            if (awakeByMotion) {
                                if (onBeatFlush != null) withTimeoutOrNull(2_000) { onBeatFlush() }
                                break
                            }
                        }
                    }
                }
                if (!interrupted && grid.next >= grid.end && onBeatFlush != null) {
                    withTimeoutOrNull(2_000) { onBeatFlush() }
                }
            } finally { jobs.forEach { it.cancel() } }
        }
    } catch (e: CancellationException) {
        // Service teardown can also be a real scheduled/observed wake. Recheck below.
        throw e
    } catch (e: Throwable) {
        interrupted = true
        throw e
    } finally {
        if (!interrupted) withContext(NonCancellable) {
            withTimeoutOrNull(3_000) {
                val ending = state()
                if (ending == SleepV2State.NATURAL_END || (ending == SleepV2State.ACTIVE && (committedEnd == grid.end || awakeByMotion))) {
                    // Sensors are unregistered. Preserve a fully elapsed final epoch inside the
                    // short delivery grace period, never invent the remaining partial epoch.
                    writeThrough(now())
                    val count = (committedEnd - grid.session) / EPOCH_MS
                    if (!interrupted && count > 0 && state() == ending) {
                        append(HealthRecord(stableId("sleepV2/${grid.session}/end"), "sleepSession",
                            grid.session, committedEnd, mapOf("epochs" to count.toDouble()), "wear", "measured"))
                    }
                }
            }
        }
    }
}

/** Public accelerometer + public beat sensor when present, or authorized Samsung HR IBIs on Watch7. */
internal class SleepV2Capture(
    private val context: Context,
    private val store: HealthRecordStore,
    private val client: HealthPlatformClient,
    private val config: HealthSettings,
    private val stopRequested: () -> Boolean = { false },
) {
    suspend fun run() {
        if (!config.enabled || !config.overnight || !config.sleepV2) return
        val beatRoute = client.sleepV2BeatRoute() ?: return
        val samsungCaps = if (beatRoute.second == SensorSource.SAMSUNG) {
            client.capabilities().also { if (beatRoute.first !in it.samsung) return }
        } else null
        val created = System.currentTimeMillis()
        val elapsedNs = SystemClock.elapsedRealtimeNanos()
        val session = (created / EPOCH_MS + 1) * EPOCH_MS
        // Both SensorEvent clocks and the grid use one monotonic origin, independent of
        // wall-clock changes between the two registration callbacks.
        fun wallAt(nanos: Long) = created + (nanos - elapsedNs) / 1_000_000L
        fun clock() = wallAt(SystemClock.elapsedRealtimeNanos())
        suspend fun state(): SleepV2State {
            val now = System.currentTimeMillis()
            if (stopRequested() || HealthBackground.manual.value || client.policyBlocked() || powerPaused(context) ||
                kotlin.math.abs(clock() - now) > 2_000 ||
                !HealthPermissions.backgroundAllowedFor(context, beatRoute.first, beatRoute.second) ||
                (config.scheduleStartHour == null && !HealthBackground.activityGranted(context)) ||
                store.settings() != config || store.paused(now)) return SleepV2State.INTERRUPTED
            return when {
                HealthBackground.inNightWindow(config, store, now) -> SleepV2State.ACTIVE
                config.scheduleStartHour != null || store.observedWakeSince(session) -> SleepV2State.NATURAL_END
                else -> SleepV2State.INTERRUPTED // unknown/cleared activity is not a measured wake
            }
        }
        if (state() != SleepV2State.ACTIVE) return
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Loxis:SleepV2")
        val flush: (suspend () -> Unit)? = if (beatRoute.second == SensorSource.SAMSUNG) {
            {
                try { client.flush(beatRoute.first) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
            }
        } else null
        try {
            lock.acquire(MAX_EPOCHS * EPOCH_MS + 60_000)
            captureSleepEpochs(
                grid = SleepEpochGrid(session),
                now = ::clock,
                state = ::state,
                samples = { tracker ->
                    if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS || samsungCaps == null) {
                        client.sleepV2Samples(tracker, ::wallAt)
                    } else {
                        kotlinx.coroutines.flow.flow {
                            client.batchesResolved(samsungCaps, tracker).collect { batch ->
                                for (sample in batch.samples) emit(sample)
                            }
                        }
                    }
                },
                append = { record -> store.append(record, config) },
                beatTracker = beatRoute.first,
                beatSource = beatRoute.second,
                onBeatFlush = flush,
                autoAwakeMotionExit = config.scheduleStartHour == null,
            )
        } finally { if (lock.isHeld) lock.release() }
    }
}
