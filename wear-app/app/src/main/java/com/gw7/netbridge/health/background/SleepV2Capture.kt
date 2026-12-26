package com.gw7.netbridge.health.background

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWatchSync
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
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
        // five pending epochs rather than accumulating a whole night of raw axes.
        if (time < next || time >= minOf(end, next + 5 * EPOCH_MS) || time > now) return
        val slot = session + (time - session) / EPOCH_MS * EPOCH_MS
        val epoch = windows.getOrPut(slot) { SleepEpoch(slot) }
        when (sample.trackerType) {
            HealthTrackers.ACCELEROMETER_CONTINUOUS -> epoch.motion(sample)
            HealthTrackers.HEART_BEAT_CONTINUOUS -> epoch.beat(sample)
        }
    }

    @Synchronized fun addBeat(timeMs: Long, intervalMs: Int, now: Long) {
        // Allow small forward clock skew between Samsung hubUtc and monotonic wallAt.
        if (timeMs < next || timeMs >= minOf(end, next + 5 * EPOCH_MS) || timeMs > now + 2_000L) return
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

internal enum class SleepV2State { ACTIVE, NATURAL_END, GRACEFUL_END, INTERRUPTED }

/** Two long-lived listeners; no registration churn/constructed samples between epochs.
 * The end marker makes a complete session eligible for retrospective iPhone inference.
 * Manual preemption, power/consent loss, queue errors and process interruption are not ends,
 * except GRACEFUL_END (low battery / explicit wake) which emits sleepSession once >= 60 epochs exist. */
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
    appendBatch: (suspend (List<HealthRecord>, Boolean) -> Boolean)? = null,
    batchFlushEpochs: Int = 10,
    wakeChannel: Channel<Unit>? = null,
    awakeMotionThreshold: Double = 0.25,
    awakeMotionEpochs: Int = 3,
    onEpochEmitted: (suspend (Int, HealthRecord) -> Unit)? = null,
    onFinalized: (() -> Unit)? = null,
) {
    if (state() != SleepV2State.ACTIVE) return
    var committedEnd = grid.session
    var emittedEpochs = 0
    var interrupted = false
    var awakeByMotion = false
    var highMotionEpochs = 0
    val pendingBatch = mutableListOf<HealthRecord>()
    var pendingEpochCount = 0
    var hrBucketStart = -1L
    var hrBucketEnd = -1L
    val hrSamples = mutableListOf<Double>()

    fun buildHrWindowRecord(): HealthRecord? {
        if (hrBucketStart < 0L || hrSamples.isEmpty() || hrBucketEnd <= hrBucketStart) return null
        val sorted = hrSamples.sorted()
        val mid = sorted.size / 2
        val medianBpm = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        val winStart = hrBucketStart
        val winEnd = hrBucketEnd
        hrSamples.clear()
        hrBucketStart = -1L
        hrBucketEnd = -1L
        return HealthRecord(
            stableId("sleepV2/${grid.session}/hr/$winStart"),
            "heartRate",
            winStart,
            winEnd,
            mapOf("bpm" to medianBpm),
            "wear",
            "measured"
        )
    }

    suspend fun flushBatch(notify: Boolean): Boolean {
        if (pendingBatch.isEmpty()) return true
        val copy = pendingBatch.toList()
        pendingBatch.clear()
        pendingEpochCount = 0
        val ok = appendBatch?.invoke(copy, notify) ?: run {
            var allOk = true
            for (r in copy) { if (!append(r)) { allOk = false; break } }
            allOk
        }
        if (!ok) interrupted = true
        return ok
    }

    suspend fun enqueueRecord(record: HealthRecord) {
        if (appendBatch != null) {
            pendingBatch.add(record)
            if (record.kind == "sleepEpoch") pendingEpochCount++
        } else {
            if (!append(record)) interrupted = true
        }
    }

    suspend fun recordEpochHr(record: HealthRecord) {
        val bucketStart = grid.session + ((record.startMs - grid.session) / (60L * EPOCH_MS)) * (60L * EPOCH_MS)
        if (hrBucketStart != -1L && bucketStart != hrBucketStart) {
            buildHrWindowRecord()?.let { hrRecord ->
                withContext(NonCancellable) { enqueueRecord(hrRecord) }
            }
        }
        hrBucketStart = bucketStart
        record.values["hrMedianBpm"]?.let {
            hrSamples.add(it)
            hrBucketEnd = record.endMs
        }
    }

    suspend fun writeThrough(through: Long) {
        while (!interrupted) {
            currentCoroutineContext().ensureActive()
            val record = grid.takeElapsed(through) ?: break
            // Once the DB transaction starts, record its outcome before cancellation.
            // append revalidates local consent, session generation and pause in that transaction.
            withContext(NonCancellable) {
                enqueueRecord(record)
                if (!interrupted) {
                    committedEnd = record.endMs
                    emittedEpochs++
                    if (record.kind == "sleepEpoch") recordEpochHr(record)
                    if (appendBatch != null && pendingEpochCount >= batchFlushEpochs) {
                        flushBatch(notify = false)
                    }
                }
            }
            if (!interrupted && record.kind == "sleepEpoch") {
                onEpochEmitted?.invoke(emittedEpochs, record)
                if (autoAwakeMotionExit) {
                    val variance = record.values["motionVariance"]
                    if (variance != null && variance >= awakeMotionThreshold) {
                        if (++highMotionEpochs >= awakeMotionEpochs) { awakeByMotion = true; break }
                    } else if (variance != null) {
                        highMotionEpochs = 0
                    }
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
            val flushIntervalMs = if (beatSource == SensorSource.SAMSUNG) 60_000L else 25_000L
            val graceMs = if (beatSource == SensorSource.SAMSUNG) 65_000L else 2_000L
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
                    // Event-driven wakeup with bounded max wait (15 s) instead of 5 s polling.
                    val wait = (grid.next + EPOCH_MS + graceMs - now()).coerceIn(0, 15_000)
                    if (wait > 0) {
                        if (wakeChannel != null) {
                            withTimeoutOrNull(wait) { wakeChannel.receive() }
                        } else {
                            waitMs(wait)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    when (state()) {
                        SleepV2State.INTERRUPTED -> { interrupted = true; break }
                        SleepV2State.NATURAL_END, SleepV2State.GRACEFUL_END -> {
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
                if (ending == SleepV2State.NATURAL_END ||
                    ending == SleepV2State.GRACEFUL_END ||
                    (ending == SleepV2State.ACTIVE && (committedEnd == grid.end || awakeByMotion))
                ) {
                    // Sensors are unregistered. Preserve a fully elapsed final epoch inside the
                    // short delivery grace period, never invent the remaining partial epoch.
                    writeThrough(now())
                    buildHrWindowRecord()?.let { enqueueRecord(it) }
                    val count = (committedEnd - grid.session) / EPOCH_MS
                    val finalState = state()
                    val emitSession = !interrupted && count > 0 && finalState == ending &&
                        (ending != SleepV2State.GRACEFUL_END || count >= 60)
                    var finalized = false
                    if (emitSession) {
                        enqueueRecord(HealthRecord(stableId("sleepV2/${grid.session}/end"), "sleepSession",
                            grid.session, committedEnd, mapOf("epochs" to count.toDouble()), "wear", "measured"))
                        finalized = !interrupted
                    }
                    if (appendBatch != null && !interrupted && finalState == ending) {
                        flushBatch(notify = true)
                    }
                    if (finalized && !interrupted) onFinalized?.invoke()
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
    private val gracefulStopRequested: () -> Boolean = { false },
    private val wakeChannel: Channel<Unit>? = null,
    private val onEpochCaptured: ((Int) -> Unit)? = null,
    private val onCheckStepWake: (suspend (Int) -> Unit)? = null,
    private val onFinalized: (() -> Unit)? = null,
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
            if (stopRequested() || HealthBackground.manual.value || client.policyBlocked() ||
                kotlin.math.abs(clock() - now) > 2_000 ||
                !HealthPermissions.backgroundAllowedFor(context, beatRoute.first, beatRoute.second) ||
                (config.scheduleStartHour == null && !HealthBackground.activityGranted(context)) ||
                store.settings() != config || store.paused(now)) return SleepV2State.INTERRUPTED
            if (powerPaused(context) || gracefulStopRequested()) return SleepV2State.GRACEFUL_END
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
        val spotScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var spotJob: Job? = null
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
                appendBatch = { records, notify -> store.appendBatch(records, config, notify = notify) },
                batchFlushEpochs = 10,
                wakeChannel = wakeChannel,
                onEpochEmitted = { count, record ->
                    onEpochCaptured?.invoke(count)
                    val variance = record.values["motionVariance"]
                    if (count >= 60 && variance != null && variance >= 0.15) {
                        onCheckStepWake?.invoke(count)
                    }
                    if (count >= 180 && variance != null && variance < 0.04 &&
                        !powerPaused(context) && spotJob?.isActive != true
                    ) {
                        val now = System.currentTimeMillis()
                        val spo2Due = config.sleepSpo2 && HealthBackground.isPeriodicSpotDue(context, true, now)
                        val tempDue = config.sleepSkinTemp && HealthBackground.isPeriodicSpotDue(context, false, now)
                        if (spo2Due || tempDue) {
                            spotJob = spotScope.launch {
                                try {
                                    withTimeoutOrNull(75_000L) {
                                        HeartMonitor(context, store, config).capturePeriodicSpots(checkStillForSpo2 = false)
                                    }
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { }
                            }
                        }
                    }
                },
                onFinalized = {
                    HealthWatchSync.syncNow(context)
                    onFinalized?.invoke()
                },
            )
        } finally {
            spotScope.cancel()
            if (lock.isHeld) lock.release()
        }
    }
}
