package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.sync.HealthWire
import android.content.Context
import android.os.SystemClock
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.sqrt

internal const val EPOCH_MS = 30_000L
private const val MAX_EPOCHS = 1440
// Public non-wakeup cardiac reports can be dispatched after an epoch ends.
internal const val PUBLIC_NIGHT_CARDIAC_GRACE_MS = 65_000L
private const val SAMSUNG_ACC_SCALE = 9.81f * 4f / 16383.75f
internal enum class NightHrProfile(val flushMs: Long?, val retentionMs: Long, val graceMs: Long) {
    // Samsung documents up to 600 native HR reports per screen-off delivery.
    // Retain a full native batch plus dispatch slack if a periodic flush was missed.
    A0(60_000L, 720_000L, 65_000L),
    B1(120_000L, 720_000L, 125_000L),
    B2(180_000L, 720_000L, 185_000L),
    B3(null, 900_000L, 65_000L);
}
// One budget at stop only. Batched hardware callbacks and both consumers must
// finish normally; the extra scheduling allowance neither advances the fixed
// stop boundary nor changes any permission, registration or polling interval.
internal const val NIGHT_TERMINAL_DRAIN_MS = 5_000L
internal const val NIGHT_TERMINAL_COMMIT_MS = 3_000L
internal data class NightCapturePolicy(val hr: NightHrProfile = NightHrProfile.A0) {
    val retentionMs get() = hr.retentionMs
    val stopDeadlineMs = NIGHT_TERMINAL_DRAIN_MS
}

/** Each recorded motion slot represents measured axes. Unmeasured gaps stay empty. */
internal class SleepEpoch(val start: Long, val motionSource: SensorSource = SensorSource.WEAR) {
    private val motionAccumulator = SleepMotionAccumulator(start)
    private val beats = sortedMapOf<Int, Int>()
    private val pulse = sortedMapOf<Int, Int>()
    fun bpm(timeMs: Long, bpm: Int) {
        val offset = timeMs - start
        if (offset in 0 until EPOCH_MS && bpm in 35..190) pulse.putIfAbsent((offset / 1000).toInt(), bpm)
    }
    fun motion(sample: SensorSample): Boolean = decodeMotion(sample, motionSource) { x, y, z ->
        motionAccumulator.add(sample.timestampMs, x, y, z)
    }

    fun motionAxes(time: Long, x: Float, y: Float, z: Float) = motionAccumulator.add(time, x, y, z)
    fun rawMagnitudes(add: (Double) -> Unit) = motionAccumulator.rawMagnitudes(add)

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

    private fun variance(magnitudes: List<Double>): Double? {
        if (magnitudes.size < 675) return null
        val mean = magnitudes.average()
        return magnitudes.sumOf { (it - mean) * (it - mean) } / (magnitudes.size - 1)
    }
    fun motionVariance(): Double? = variance(motionAccumulator.magnitudes())
    fun hasQualifiedMotion(): Boolean = motionAccumulator.hasQualifiedCoverage()

    fun canCoverMotion(readyAt: Long): Boolean {
        val remainingBins = ((start + EPOCH_MS - readyAt).coerceIn(0L, EPOCH_MS) / 40L).toInt()
        return motionAccumulator.magnitudes().size + remainingBins >= 675
    }
    fun record(session: Long): HealthRecord {
        val magnitudes = motionAccumulator.magnitudes()
        val values = mutableMapOf("sessionMs" to session.toDouble(), "accSamples" to magnitudes.size.toDouble())
        variance(magnitudes)?.let { values["motionVariance"] = it }
        if (pulse.isNotEmpty()) {
            val p = pulse.values.sorted()
            values["hrMedianBpm"] = (p[(p.size-1)/2] + p[p.size/2]) / 2.0
            values["hrMinBpm"] = p.first().toDouble()
            values["hrBins"] = pulse.keys.map { it / 5 }.distinct().size.toDouble()
        } else if (beats.size >= 6) {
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
            values, "wear", if (magnitudes.isEmpty() && beats.isEmpty() && pulse.isEmpty()) "unknown" else "measured", payload)
    }
}

private inline fun decodeMotion(sample: SensorSample, source: SensorSource, add: (Float, Float, Float) -> Unit): Boolean {
    if (sample.source != source || sample.trackerType != HealthTrackers.ACCELEROMETER_CONTINUOUS ||
        sample.values.size != 3) return false
    val x = motionAxis(sample.values[0], source) ?: return false
    val y = motionAxis(sample.values[1], source) ?: return false
    val z = motionAxis(sample.values[2], source) ?: return false
    if (x !in -200f..200f || y !in -200f..200f || z !in -200f..200f) return false
    add(x, y, z)
    return true
}

private fun motionAxis(value: SensorValue, source: SensorSource): Float? = when (source) {
    SensorSource.WEAR -> value.floatValue
    SensorSource.SAMSUNG -> value.intValue?.let { it.toFloat() * SAMSUNG_ACC_SCALE }
}

// hrBins is set only by direct provider pulse samples in SleepEpoch.
// The fallback median from measured IBI remains a sleep-feature estimate,
// never an independent measured heartRate record sent to HealthKit.
internal enum class NightPulseProvenance { DIRECT, IBI_DERIVED, MISSING }
internal fun nightPulseProvenance(row: HealthRecord): NightPulseProvenance {
    val bpm = row.values["hrMedianBpm"]
    if (row.kind != "sleepEpoch" || row.quality != "measured" || bpm == null || !bpm.isFinite())
        return NightPulseProvenance.MISSING
    val bins = row.values["hrBins"]
    if (bins != null && bins in 1.0..6.0 && bins % 1.0 == 0.0 && bpm in 30.0..200.0)
        return NightPulseProvenance.DIRECT
    return if (bins == null && row.payloadBase64 != null) NightPulseProvenance.IBI_DERIVED
        else NightPulseProvenance.MISSING
}

/** A stable, bounded 30 s UTC grid. Late callbacks cannot rewrite previously emitted epochs. */
internal class SleepEpochGrid(
    session: Long, val limit: Int = MAX_EPOCHS, preCount: Int = 0,
    val policy: NightCapturePolicy = NightCapturePolicy(),
    val motionSource: SensorSource = SensorSource.WEAR,
    val diagnostics: SleepDiagnostics? = null,
) {
    init { require(session >= 0 && session % EPOCH_MS == 0L && limit in 1..MAX_EPOCHS && preCount in 0..limit) }
    private val windows = mutableMapOf<Long, SleepEpoch>()
    var session = session
        private set
    var preCount = preCount
        private set
    val end get() = session + limit * EPOCH_MS
    private val start get() = session + preCount * EPOCH_MS
    // Sensor acquisition and export have different terminal boundaries:
    // keep measured pre-stop anchors for back-projection, but serialize only
    // full UTC-grid epochs. The stop boundary is exclusive and immutable.
    private var actualStop = end
    private var captureEnd = end
    // Real processed coverage is distinct from expiry. Later reports cannot
    // close an unknown earlier gap until its retention deadline.
    private var samsungThrough = start
    private var motionThrough = start
    private val hrSpans = java.util.TreeMap<Long, Long>()
    private val nativeDelivery = NightNativeHeartDelivery()
    @Synchronized fun needsPeriodicHrFlush(now: Long, interval: Long): Boolean =
        !nativeDelivery.covers(now, interval)
    private var motionNext = start
    private val windowLimit = (policy.retentionMs / EPOCH_MS).toInt() + 12
    // Allow up to eight source reports or break markers per backlog second.
    private var samsungSequencer: SamsungBeatSequencer? = null
    private val samsungReports = SleepSamsungReportJournal(windowLimit * (EPOCH_MS / 1_000L).toInt() * 8)
    private fun epoch(slot: Long): SleepEpoch = windows.getOrPut(slot) {
        if (windows.size >= windowLimit)
            throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Sleep capture backlog exceeded")
        SleepEpoch(slot, motionSource)
    }
    /** Shift the first active slot before publishing any PRE or ACTIVE rows. */
    @Synchronized fun beginColdCapture(readyAt: Long) {
        check(next == start && motionNext == start)
        val first = firstDaytimeSleepSlot(readyAt, start)
        if (first == start) return
        session = if (preCount == 0) first else maxOf(session, first - minOf(120, limit - 1) * EPOCH_MS)
        preCount = ((first - session) / EPOCH_MS).toInt()
        next = first
        motionNext = first
        samsungThrough = maxOf(first, samsungThrough)
        motionThrough = maxOf(first, motionThrough)
        windows.keys.removeAll { it < first }
        actualStop = end
        captureEnd = end
    }

    @Synchronized fun canCoverFirstMotion(readyAt: Long): Boolean =
        windows[start]?.canCoverMotion(readyAt) == true

    @Synchronized fun stopAt(time: Long) {
        actualStop = minOf(actualStop, time)
        captureEnd = minOf(captureEnd, (actualStop / EPOCH_MS * EPOCH_MS).coerceAtLeast(start))
    }
    private fun hrCoverage(now: Long): Long {
        val expired = now - policy.retentionMs
        var through = maxOf(samsungThrough, expired)
        while (true) {
            val entry = hrSpans.firstEntry() ?: break
            val (a, b) = entry
            if (a > through + 2_000L) break
            hrSpans.pollFirstEntry()
            if (b > through) {
                through = b
                samsungThrough = maxOf(samsungThrough, b)
            }
        }
        return through
    }
    private fun coverHr(first: Long, last: Long) {
        if (last < start || first >= captureEnd) return
        var a = maxOf(first, start)
        var b = minOf(last, captureEnd)
        val prior = hrSpans.floorEntry(a)
        if (prior != null && prior.value + 2_000L >= a) {
            a = prior.key; b = maxOf(b, prior.value); hrSpans.remove(prior.key)
        }
        while (true) {
            val later = hrSpans.ceilingEntry(a) ?: break
            if (later.key > b + 2_000L) break
            b = maxOf(b, later.value); hrSpans.remove(later.key)
        }
        hrSpans[a] = b
        // A sparse stream cannot create an unbounded set of gap intervals.
        if (hrSpans.size > policy.retentionMs / 1_000L + 2)
            throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Sleep HR coverage backlog exceeded")
    }
    @Synchronized fun hrAtRisk(now: Long): Boolean = hrCoverage(now) <= now - 660_000L
    private fun reorderHold(grace: Long) = minOf(policy.retentionMs, grace + 60_000L)
    @Synchronized fun motionReady(now: Long, grace: Long): Long {
        val through = minOf(now - grace, maxOf(motionThrough, now - policy.retentionMs), captureEnd)
        // A point in a later callback proves nothing about the previous slot.
        // Give sparse rows two more epochs to receive their measured late batch;
        // already qualified slots proceed immediately, and actual gaps still expire.
        val expiredThrough = now - reorderHold(grace)
        var slot = maxOf(next, expiredThrough / EPOCH_MS * EPOCH_MS)
        while (slot + EPOCH_MS <= through) {
            if (slot + EPOCH_MS > expiredThrough && windows[slot]?.hasQualifiedMotion() != true) return slot
            slot += EPOCH_MS
        }
        return through
    }
    @Synchronized fun readyThrough(now: Long, grace: Long, batchedHeart: Boolean, motionGrace: Long? = null): Long {
        val hrReady = if (batchedHeart) minOf(now - grace, hrCoverage(now)) else now - grace
        return minOf(hrReady, motionGrace?.let { motionReady(now, it) } ?: captureEnd, captureEnd)
    }
    @Synchronized fun waitForEpoch(now: Long, grace: Long, batchedHeart: Boolean, tick: Long,
                                   motionGrace: Long? = null): Long {
        val edge = next + EPOCH_MS
        if (readyThrough(now, grace, batchedHeart, motionGrace) >= edge) return 0L
        val hrHold = if (batchedHeart && hrCoverage(now) < edge) maxOf(policy.retentionMs, grace) else grace
        val motionHold = when {
            motionGrace == null -> 0L
            motionThrough < edge -> maxOf(policy.retentionMs, motionGrace)
            now - motionGrace < edge -> motionGrace
            motionReady(now, motionGrace) < edge -> reorderHold(motionGrace)
            else -> motionGrace
        }
        return (edge + maxOf(hrHold, motionHold) - now).coerceIn(1L, tick.coerceAtLeast(1L))
    }
    data class MotionReview(val count: Int, val variance: Double?, val end: Long)
    @Synchronized fun takeMotionReview(through: Long): MotionReview? {
        val edge = motionNext + EPOCH_MS
        if (edge > minOf(through, captureEnd)) return null
        val review = MotionReview(((edge - start) / EPOCH_MS).toInt(), windows[motionNext]?.motionVariance(), edge)
        motionNext = edge
        return review
    }

    var lateIbi = 0
        private set
    var expiredIbi = 0
        private set
    var expiredMotion = 0
        private set
    var maxHrLagMs = 0L
        private set
    var receivedHrPoints = 0
        private set
    var ibiBatches = 0
        private set
    var ambiguousIbiBatches = 0
        private set
    var next = session + preCount * EPOCH_MS
        private set

    // Transfer only the unfinished epoch at the first writable slot. Ownership
    // moved out of MotionHistory, and finalized prefixes are never revisited.
    @Synchronized fun seedActive(activeStart: Long, epoch: SleepEpoch?) {
        if (epoch != null && epoch.motionSource == motionSource && epoch.start == activeStart && activeStart == next && activeStart in session until end)
            windows.putIfAbsent(activeStart, epoch)
    }

    @Synchronized fun add(sample: SensorSample, now: Long) {
        if (sample.trackerType == HealthTrackers.ACCELEROMETER_CONTINUOUS && sample.source != motionSource) return
        val time = sample.timestampMs
        // After suspend, retain the newest bounded slice even when the writer is behind.
        if (time < maxOf(next, now - policy.retentionMs) || time >= captureEnd || time > now) {
            if (sample.trackerType == HealthTrackers.ACCELEROMETER_CONTINUOUS && time < now - policy.retentionMs) expiredMotion++
            return
        }
        val slot = session + (time - session) / EPOCH_MS * EPOCH_MS
        when (sample.trackerType) {
            HealthTrackers.ACCELEROMETER_CONTINUOUS -> decodeMotion(sample, motionSource) { x, y, z ->
                epoch(slot).motionAxes(time, x, y, z)
                motionThrough = maxOf(motionThrough, time)
            }
            HealthTrackers.HEART_BEAT_CONTINUOUS -> epoch(slot).beat(sample)
            HealthTrackers.HEART_RATE_CONTINUOUS -> if (sample.source == SensorSource.WEAR &&
                sample.values.getOrNull(2)?.intValue == 1) {
                val bpm = sample.values.firstOrNull()?.intValue ?: return
                maxHrLagMs = maxOf(maxHrLagMs, now - time)
                epoch(slot).bpm(time, bpm)
            }
        }
    }

    @Synchronized fun addBeat(timeMs: Long, intervalMs: Int, now: Long) {
        // Allow small forward clock skew between Samsung hubUtc and monotonic wallAt.
        if (rejectIbi(timeMs, next, now - policy.retentionMs) || timeMs >= captureEnd || timeMs > now + 2_000L) return
        storeBeat(timeMs, intervalMs)
    }

    private fun rejectIbi(timeMs: Long, writableFrom: Long, retainedFrom: Long): Boolean {
        if (timeMs < writableFrom) {
            if (timeMs >= start) lateIbi++
            return true
        }
        if (timeMs >= retainedFrom) return false
        expiredIbi++
        return true
    }

    private fun storeBeat(timeMs: Long, intervalMs: Int) {
        val slot = session + (timeMs - session) / EPOCH_MS * EPOCH_MS
        epoch(slot).addBeat(timeMs, intervalMs)
    }

    @Synchronized fun samsung(samples: List<SensorSample>, sequencer: SamsungBeatSequencer, now: Long) {
        val hr = samples.filter { it.source == SensorSource.SAMSUNG &&
            it.trackerType == HealthTrackers.HEART_RATE_CONTINUOUS && it.timestampMs in 0..(now + 2_000L) }
        if (hr.isEmpty()) {
            nativeDelivery.reset()
            samsungReports.breakAfterTail()
            if (samples.isNotEmpty()) ambiguousIbiBatches++
            return
        }
        val retainedFrom = now - policy.retentionMs
        samsungSequencer = sequencer
        val ambiguityBefore = ambiguousIbiBatches
        ambiguousIbiBatches += samsungReports.confirmThrough(now, sequencer, next, retainedFrom, actualStop, captureEnd) {
            time, writableSince -> rejectIbi(time, writableSince, retainedFrom)
        }
        receivedHrPoints += hr.size
        for (sample in hr) {
            val t = sample.timestampMs
            if (t in start until captureEnd) maxHrLagMs = maxOf(maxHrLagMs, now - t)
            if (t < maxOf(next, retainedFrom) || t >= captureEnd || sample.values.getOrNull(2)?.intValue != 1) continue
            val bpm = sample.values.firstOrNull()?.intValue ?: continue
            val key = t / EPOCH_MS * EPOCH_MS
            epoch(key).bpm(t, bpm)
        }
        // Aggregated interval lists may occupy only part of the measured callback
        // window. Never anchor them to the first HR point, or borrow an end from
        // a callback whose source or timestamps had to be filtered out.
        val timing = if (hr.size == samples.size) SleepSamsungBatchTiming.resolve(hr) else null
        if (timing == null || timing.ambiguous) {
            ambiguousIbiBatches++
            samsungReports.breakAt(hr.map { it.timestampMs }, sequencer, maxOf(next, retainedFrom), actualStop)
        } else if (timing.packed) {
            ibiBatches++
            val windowStart = requireNotNull(timing.windowStartMs)
            val packed = timing.reports.single()
            if (samsungReports.packed(windowStart, packed, sequencer, next, retainedFrom, actualStop, captureEnd, now) {
                    time, writableSince -> rejectIbi(time, writableSince, retainedFrom)
                }) ambiguousIbiBatches++
        } else {
            // One contradictory ordinary timestamp invalidates only its own
            // chain, not independently timed reports elsewhere in this callback.
            if (timing.conflictedAnchors.isNotEmpty())
                samsungReports.breakAt(timing.conflictedAnchors, sequencer, maxOf(next, retainedFrom), actualStop)
            val conflict = samsungReports.add(timing.reports, sequencer, next, retainedFrom, actualStop) { time, writableSince ->
                rejectIbi(time, writableSince, retainedFrom)
            }
            if (conflict || timing.conflictedAnchors.isNotEmpty()) ambiguousIbiBatches++
        }
        if (ambiguousIbiBatches == ambiguityBefore && timing != null && !timing.ambiguous && !timing.packed && hr.size == 1 &&
            timing.conflictedAnchors.isEmpty() && hr.single().timestampMs in maxOf(next, retainedFrom) until captureEnd)
            nativeDelivery.observe(hr.single(), now)
        else nativeDelivery.reset()
        if (timing != null && !timing.ambiguous && timing.conflictedAnchors.isEmpty() &&
            hr.zipWithNext().none { (a, b) -> b.timestampMs < a.timestampMs }) {
            val times = hr.map { it.timestampMs }.filter { it >= now - policy.retentionMs }
            if (times.isNotEmpty()) {
                var first = times.first()
                var last = first
                for (t in times.drop(1)) {
                    if (t - last > 2_000L) { coverHr(first, last); first = t }
                    last = t
                }
                coverHr(first, last)
                hrCoverage(now)
            }
        }
    }

    @Synchronized fun finishMotionDiagnostics(through: Long) {
        val diag = diagnostics ?: return
        for (slot in next..(minOf(through, captureEnd) - EPOCH_MS) step EPOCH_MS) {
            val epoch = windows[slot]
            diag.epoch(epoch, epoch?.motionVariance())
        }
    }

    fun takeElapsed(through: Long, observedNow: Long = through): HealthRecord? {
        val snapshot = synchronized(this) {
            if (next >= captureEnd || next + EPOCH_MS > through) return null
            samsungSequencer?.let { seq ->
                val retainedFrom = observedNow - policy.retentionMs
                ambiguousIbiBatches += samsungReports.confirmThrough(observedNow, seq, next, retainedFrom, actualStop, captureEnd) {
                    time, writableSince -> rejectIbi(time, writableSince, retainedFrom)
                }
            }
            ambiguousIbiBatches += samsungReports.seal(next, next + EPOCH_MS, actualStop, captureEnd, ::storeBeat)
            (windows.remove(next) ?: SleepEpoch(next)).also { next += EPOCH_MS }
        }
        return snapshot.record(session).also { row ->
            diagnostics?.epoch(snapshot, row.values["motionVariance"])
        }
    }
}

internal enum class SleepV2State { ACTIVE, NATURAL_END, GRACEFUL_END, INTERRUPTED }

internal class OvernightSleepState(
    private val activeStart: Long,
    private val scheduled: Boolean,
    private val earlyStart: Boolean,
) {
    private val tail = NightTail()
    private var wasAsleep = false
    var unknownWakeAt: Long? = null
        private set

    suspend fun state(now: Long, inside: Boolean, wake: Long?,
                      observedWakeSince: suspend (Long) -> Boolean,
                      observedUnknownAfterSleepSince: suspend (Long) -> Long?): SleepV2State {
        if (inside) wasAsleep = true
        val qualifiedWakeSince = activeStart + 30 * 60_000L
        unknownWakeAt = if (!inside && wasAsleep && !scheduled)
            observedUnknownAfterSleepSince(qualifiedWakeSince) else null
        val systemAwake = !inside && (scheduled && wasAsleep || unknownWakeAt != null ||
            observedWakeSince(if (wasAsleep) activeStart else qualifiedWakeSince))
        if (!inside && !systemAwake && (!earlyStart || wasAsleep) && wake == null)
            return SleepV2State.INTERRUPTED
        val awake = systemAwake || wake != null
        NightPhaseAudit.setTail(awake)
        return if (tail.finished(now, awake)) SleepV2State.NATURAL_END else SleepV2State.ACTIVE
    }
}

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
    appendBatch: (suspend (List<HealthRecord>, Boolean) -> Boolean)? = null,
    batchFlushEpochs: Int = 10,
    wakeChannel: Channel<Unit>? = null,
    emitHrWindow: Boolean = true,
    onEpochEmitted: (suspend (Int, HealthRecord) -> Unit)? = null,
    onFinalized: (suspend () -> Unit)? = null,
    markerStats: () -> Map<String, Double> = { emptyMap() },
    samsungBatches: kotlinx.coroutines.flow.Flow<SensorBatch>? = null,
    motionBatchMs: Long = 4_000L,
    nightHr: SamsungNightHrControl? = null,
    publicBeat: PublicBeatControl? = null,
    onStopping: (Long) -> Unit = {},
    // This fence is checked again at SQLite commit, including after a writer lock wait.
    appendTerminal: (suspend (List<HealthRecord>, Boolean, () -> Boolean) -> Boolean)? = null,
    activeMotion: ActiveMotionControl? = null,
    audit: NightCaptureAudit? = null,
    onMotionRegistered: ((MotionPlan) -> Unit)? = null,
    onMotionEpoch: (suspend (SleepEpochGrid.MotionReview) -> Unit)? = null,
    // Actual manual command time in the grid's monotonic-derived UTC scale,
    // not the later time at which SQLite or service state returns.
    manualStopAt: () -> Long? = { null },
    // Only explicit manual commands on this same capture, clock-verified
    // and still allowed. Bed/wake use the grid's monotonic-derived UTC.
    manualObservationBounds: () -> Pair<Long, Long>? = { null },
    samsungMotionBatches: kotlinx.coroutines.flow.Flow<SensorBatch>? = null,
    nightMotion: SamsungNightHrControl? = null,
    captureContext: ((Int, SleepV2State) -> SleepCaptureContext)? = null,
    onProvidersRegistered: (() -> Unit)? = null,
    daytimeStopAt: () -> Long? = { null },
    coldDaytimeStart: Boolean = false,
    requireMeasuredMotion: Boolean = false,
    onDaytimeGridReady: (suspend () -> Boolean)? = null,
    // Separate from the sensor drain: observing a wake never certifies all
    // samples arrived, a full night, or a score.
    onObservedEnd: (suspend (SleepV2State, Long) -> Unit)? = null,
) {
    if (state() != SleepV2State.ACTIVE) return
    var stagedEnd = grid.next
    var durableEnd = grid.next
    var ending: SleepV2State? = null
    val owner = currentCoroutineContext().job
    var stopDeadline: Long? = null
    fun canCommit(): Boolean = owner.isActive && stopDeadline?.let { now() < it } != false
    fun applyManualCutoff(): Long? = listOfNotNull(manualStopAt(), daytimeStopAt()).minOrNull()?.let { at ->
        val cutoff = minOf(at, grid.end)
        grid.stopAt(cutoff)
        cutoff
    }
    var drainComplete = false
    var terminalOutcome = NightTerminalOutcome.FAILED
    var actualStop: Long? = null
    var finalThrough = grid.next
    var emittedEpochs = 0
    var firstUnmeasuredEnd: Long? = null
    var interrupted = false
    val pendingBatch = mutableListOf<HealthRecord>()
    var pendingEpochCount = 0
    // Keep direct BPM tied to its epoch until the aggregate commits.
    val hrSamples = sortedMapOf<Long, Double>()
    val hrWindowMs = 60L * EPOCH_MS
    fun hrBucket(start: Long) = grid.session + (start - grid.session) / hrWindowMs * hrWindowMs

    fun hrWindows(through: Long, final: Boolean): List<HealthRecord> =
        hrSamples.entries.filter { (start, _) ->
            start + EPOCH_MS <= through && (final || hrBucket(start) + hrWindowMs <= through)
        }.groupBy { hrBucket(it.key) }.map { (bucket, samples) ->
            val sorted = samples.map { it.value }.sorted()
            val median = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
            HealthRecord(stableId("sleepV2/${grid.session}/hr/$bucket"), "heartRate",
                samples.first().key, samples.last().key + EPOCH_MS, mapOf("bpm" to median), "wear", "measured")
        }

    fun trimDaytimeSuffix(): Boolean {
        val wake = daytimeStopAt() ?: return true
        if (wake < durableEnd) return false
        if (wake < stagedEnd) {
            stagedEnd = wake / EPOCH_MS * EPOCH_MS
            pendingBatch.removeAll { it.endMs > stagedEnd }
            pendingEpochCount = pendingBatch.count { it.kind == "sleepEpoch" }
            hrSamples.keys.removeAll { it >= stagedEnd }
        }
        return true
    }

    suspend fun flushBatch(notify: Boolean): Boolean {
        val windows = if (notify) emptyList() else hrWindows(stagedEnd, final = false)
        val copy = pendingBatch.toList() + windows
        if (copy.isEmpty()) return true
        val ok = if (!canCommit()) false
        else if (stopDeadline != null && appendTerminal != null) {
            val observation = copy.singleOrNull { it.kind == "sleepObservationV1" }
            appendTerminal(copy, notify) {
                canCommit() && daytimeStopAt()?.let { it >= stagedEnd } != false && (observation == null || manualObservationBounds()?.let { (bed, wake) ->
                    bed.toDouble() == observation.values["bedMs"] && wake.toDouble() == observation.values["wakeMs"]
                } == true)
            }
        }
        else appendBatch?.invoke(copy, notify) ?: run {
            var allOk = true
            for (r in copy) { if (!append(r)) { allOk = false; break } }
            allOk
        }
        if (ok) {
            pendingBatch.clear()
            pendingEpochCount = 0
            windows.lastOrNull()?.let { window -> hrSamples.keys.removeAll { it < hrBucket(window.startMs) + hrWindowMs } }
            audit?.committed(copy)
            copy.filter { it.kind == "sleepEpoch" }.maxOfOrNull { it.endMs }?.let {
                durableEnd = it
                grid.diagnostics?.activeEpochs = ((durableEnd - grid.session) / EPOCH_MS).toInt() - grid.preCount
            }
        }
        return ok
    }

    suspend fun enqueueRecord(record: HealthRecord) {
        if (appendBatch != null) {
            pendingBatch.add(record)
            if (record.kind == "sleepEpoch") pendingEpochCount++
        } else {
            if (!append(record)) interrupted = true
            else {
                audit?.committed(listOf(record))
                if (record.kind == "sleepEpoch") durableEnd = record.endMs
            }
        }
    }

    suspend fun recordEpochHr(record: HealthRecord) {
        if (!emitHrWindow) return
        if (appendBatch == null) {
            hrWindows(record.startMs, final = false).forEach { enqueueRecord(it) }
            hrSamples.keys.removeAll { it < hrBucket(record.startMs) }
        }
        if (nightPulseProvenance(record) == NightPulseProvenance.DIRECT)
            hrSamples[record.startMs] = record.values.getValue("hrMedianBpm")
    }

    suspend fun writeThrough(through: Long) {
        while (!interrupted) {
            currentCoroutineContext().ensureActive()
            if (!canCommit()) { interrupted = true; break }
            val at = now()
            applyManualCutoff()
            val record = grid.takeElapsed(through, at) ?: break
            // Once the DB transaction starts, record its outcome before cancellation.
            // append revalidates local consent, session generation and pause in that transaction.
            withContext(NonCancellable) {
                // A full group is still a possible terminal group, including on
                // short-grace public sensors. Flush it only after the next epoch exists.
                if (appendBatch != null && pendingEpochCount >= batchFlushEpochs && !flushBatch(notify = false)) {
                    // SQLite may see a wake after the last poll. Keep the batch
                    // for terminal trimming if that wake fenced it out.
                    if (state() == SleepV2State.NATURAL_END &&
                        daytimeStopAt()?.let { it < stagedEnd } == true) ending = SleepV2State.NATURAL_END
                    else interrupted = true
                    return@withContext
                }
                enqueueRecord(record)
                if (!interrupted) {
                    stagedEnd = record.endMs
                    emittedEpochs++
                    if (record.kind == "sleepEpoch") {
                        if (record.quality != "measured" ||
                            (record.values["accSamples"] ?: 0.0) < 675.0 ||
                            record.values["motionVariance"]?.isFinite() != true)
                            firstUnmeasuredEnd = firstUnmeasuredEnd ?: record.endMs
                        recordEpochHr(record)
                    }
                }
            }
            if (ending == SleepV2State.NATURAL_END && stopDeadline == null) break
            if (!interrupted && record.kind == "sleepEpoch") {
                onEpochEmitted?.invoke(emittedEpochs, record)
            }
        }
    }
    suspend fun reviewMotion(through: Long) {
        while (onMotionEpoch != null) {
            val review = grid.takeMotionReview(through) ?: break
            onMotionEpoch(review)
        }
    }

    try {
        coroutineScope {
            val motionJob = launch {
                var lastSignal = 0L
                if (samsungMotionBatches != null) samsungMotionBatches.collect { batch ->
                    val current = now()
                    applyManualCutoff()
                    grid.diagnostics?.batch(current, batch.samples)
                    batch.samples.forEach { grid.add(it, current) }
                    wakeChannel?.trySend(Unit)
                } else samples(HealthTrackers.ACCELEROMETER_CONTINUOUS).collect { sample ->
                    val current = now()
                    applyManualCutoff()
                    grid.diagnostics?.callback(current, 1, sample.timestampMs)
                    grid.add(sample, current)
                    if (current - lastSignal >= 30_000) {
                        lastSignal = current
                        wakeChannel?.trySend(Unit)
                    }
                }
                if (activeMotion?.request?.isCompleted != true && nightMotion?.finishRequest?.isCompleted != true)
                    throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Sleep sensor stopped")
            }
            val heartJob = launch {
                var lastSignal = Long.MIN_VALUE
                val sequencer = if (beatSource == SensorSource.SAMSUNG) SamsungBeatSequencer() else null
                if (samsungBatches != null && sequencer != null) {
                    samsungBatches.collect { batch ->
                        val current = now()
                        applyManualCutoff()
                        grid.samsung(batch.samples, sequencer, current)
                        // Conflate screen-on 1 Hz deliveries. The timed wait still checks every epoch.
                        if (current / EPOCH_MS != lastSignal) {
                            lastSignal = current / EPOCH_MS
                            wakeChannel?.trySend(Unit)
                        }
                    }
                } else samples(beatTracker).collect { sample ->
                    val current = now()
                    applyManualCutoff()
                    if (sequencer != null) {
                        grid.samsung(listOf(sample), sequencer, current)
                    } else grid.add(sample, current)
                }
                if (nightHr?.finishRequest?.isCompleted != true && publicBeat?.request?.isCompleted != true)
                    throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Sleep sensor stopped")
            }
            var flushJob: Job? = null
            var registrationJob: Job? = null
            try {
                val actualPlan = activeMotion?.let { withTimeout(5_000L) { it.registered.await() } }
                actualPlan?.let { onMotionRegistered?.invoke(it) }
                suspend fun awaitProviders() {
                    nightMotion?.flushAction?.await()
                    nightHr?.flushAction?.await()
                    publicBeat?.ready?.await()
                }
                if (coldDaytimeStart || onDaytimeGridReady != null) {
                    withTimeout(5_000L) { awaitProviders() }
                    val readyAt = now()
                    if (coldDaytimeStart || !grid.canCoverFirstMotion(readyAt)) grid.beginColdCapture(readyAt)
                    stagedEnd = grid.next
                    durableEnd = grid.next
                    if (onDaytimeGridReady?.invoke() == false) return@coroutineScope
                    onProvidersRegistered?.invoke()
                } else if (onProvidersRegistered != null) registrationJob = launch {
                    awaitProviders()
                    if (stopDeadline == null) onProvidersRegistered()
                }
                val motionGrace = if (samsungMotionBatches != null) grid.policy.hr.graceMs
                    else (actualPlan?.batchUs?.div(1000L) ?: motionBatchMs) + 6_000L
                // Keep reference grace/cadence unchanged when the opt-in is OFF.
                val hrGrace = when {
                    beatSource == SensorSource.SAMSUNG -> grid.policy.hr.graceMs
                    publicBeat != null -> PUBLIC_NIGHT_CARDIAC_GRACE_MS
                    else -> 10_000L
                }
                val graceMs = maxOf(motionGrace, hrGrace)
                val useMotionWatermark = motionGrace.takeIf { activeMotion != null || samsungMotionBatches != null }
                val flushInterval = if (beatSource == SensorSource.SAMSUNG) grid.policy.hr.flushMs else 25_000L
                if (flushInterval != null && (onBeatFlush != null || nightHr != null)) {
                    flushJob = launch {
                        while (true) {
                            waitMs(flushInterval)
                            if (nightHr != null) {
                                if (!grid.needsPeriodicHrFlush(now(), flushInterval)) continue
                                audit?.let { it.attempts++ }
                                if (nightHr.flush()) audit?.let { it.acknowledged++ }
                            } else onBeatFlush?.invoke()
                        }
                    }
                }
                while (grid.next < grid.end && !interrupted && ending == null) {
                    val beforeWait = now()
                    val wait = minOf(grid.end - beforeWait, grid.waitForEpoch(beforeWait, graceMs, samsungBatches != null,
                        if (wakeChannel == null) 15_000L else 30_000L, useMotionWatermark))
                    if (wait > 0) {
                        if (wakeChannel != null) withTimeoutOrNull(wait) { wakeChannel.receive() }
                        else waitMs(wait)
                    }
                    currentCoroutineContext().ensureActive()
                    when (val currentState = state()) {
                        SleepV2State.INTERRUPTED -> { interrupted = true; break }
                        SleepV2State.NATURAL_END, SleepV2State.GRACEFUL_END -> {
                            ending = currentState
                            break
                        }
                        SleepV2State.ACTIVE -> {
                            val at = now()
                            if (at >= grid.end) {
                                // The last legal sample is strictly before end. Waiting for a
                                // subsequent sensor timestamp would add a full retention period.
                                ending = currentState
                                break
                            }
                            val reviewedThrough = grid.motionReady(at, motionGrace)
                            reviewMotion(reviewedThrough)
                            val ready = grid.readyThrough(at, graceMs, samsungBatches != null, useMotionWatermark)
                            writeThrough(if (onMotionEpoch == null) ready else minOf(ready, reviewedThrough))
                        }
                    }
                }
                if (!interrupted && ending == null && grid.next >= grid.end) ending = SleepV2State.ACTIVE
                if (!interrupted && ending != null) {
                    // Stop at one immutable elapsed boundary. Late tail callbacks
                    // can supply pre-stop points, but cannot extend the session.
                    val stopStarted = now()
                    val commandCutoff = applyManualCutoff()
                    val stop = minOf(stopStarted, grid.end, commandCutoff ?: grid.end)
                    actualStop = stop
                    if (manualStopAt() != null) ending = SleepV2State.GRACEFUL_END
                    // Never certify a session whose immutable prior output
                    // somehow exceeds an earlier command cutoff.
                    if (durableEnd > stop || stagedEnd > stop && stop != daytimeStopAt()) interrupted = true
                    stopDeadline = stopStarted + grid.policy.stopDeadlineMs + NIGHT_TERMINAL_COMMIT_MS
                    grid.stopAt(stop)
                    registrationJob?.cancelAndJoin()
                    onStopping(stop)
                    flushJob?.cancel()
                    if (interrupted || state() != ending) interrupted = true
                    else {
                        val endState = checkNotNull(ending)
                        if (onObservedEnd != null && endState != SleepV2State.ACTIVE) launch {
                            // Do not spend the hardware drain budget waiting for SQLite.
                            try {
                                withTimeoutOrNull(NIGHT_TERMINAL_COMMIT_MS) { onObservedEnd(endState, stop) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // A failed evidence-only outbox write must not cancel a
                                // valid sensor drain or turn failure into a completion.
                            }
                        }
                        val outcome = withTimeoutOrNull(stopStarted + grid.policy.stopDeadlineMs - now()) {
                            flushJob?.join()
                            val heart = async {
                                (if (nightHr != null) {
                                    val outcome = nightHr.finish()
                                    heartJob.join()
                                    if (heartJob.isCancelled) NightTerminalOutcome.FAILED else outcome
                                } else if (publicBeat != null) {
                                    val ack = publicBeat.finish()
                                    heartJob.join()
                                    if (ack && !heartJob.isCancelled) NightTerminalOutcome.STRICT else NightTerminalOutcome.FAILED
                                } else {
                                    onBeatFlush?.invoke()
                                    NightTerminalOutcome.STRICT
                                }).also { grid.diagnostics?.hrDrain = it }
                            }
                            val motion = async {
                                (if (nightMotion != null) {
                                    val outcome = nightMotion.finish()
                                    motionJob.join()
                                    if (motionJob.isCancelled) NightTerminalOutcome.FAILED else outcome
                                } else if (activeMotion != null) {
                                    val ack = activeMotion.finish()
                                    motionJob.join()
                                    if (ack && !motionJob.isCancelled) NightTerminalOutcome.STRICT else NightTerminalOutcome.FAILED
                                } else NightTerminalOutcome.STRICT).also { grid.diagnostics?.accDrain = it }
                            }
                            // Join both routes independently: an ambiguous heart
                            // ACK is not permission to skip the motion drain.
                            val h = heart.await()
                            val m = motion.await()
                            if (m != NightTerminalOutcome.STRICT ||
                                h == NightTerminalOutcome.AMBIGUOUS_ACK && activeMotion == null && nightMotion == null)
                                NightTerminalOutcome.FAILED else h
                        }
                        terminalOutcome = outcome ?: NightTerminalOutcome.FAILED
                        grid.diagnostics?.completionReason = when (outcome) {
                            null -> "drain-deadline"
                            NightTerminalOutcome.STRICT -> "commit-pending"
                            NightTerminalOutcome.AMBIGUOUS_ACK -> "ambiguous-ack"
                            NightTerminalOutcome.FAILED -> "provider-drain-failed"
                        }
                        grid.diagnostics?.let {
                            it.drainMs = (now() - stopStarted).coerceAtLeast(0)
                            if (it.hrDrain == null) it.hrDrain = NightTerminalOutcome.FAILED
                            if (it.accDrain == null) it.accDrain = NightTerminalOutcome.FAILED
                        }
                        drainComplete = terminalOutcome == NightTerminalOutcome.STRICT
                        audit?.drain = drainComplete
                        // Failed/uncertain drains keep only the completed,
                        // processed prefix; they never advertise completion.
                        finalThrough = if (drainComplete) stop
                            else grid.readyThrough(stop, graceMs, samsungBatches != null, useMotionWatermark)
                    }
                }
            } finally {
                registrationJob?.cancel()
                flushJob?.cancel()
                motionJob.cancel()
                heartJob.cancel()
            }
        }
    } catch (e: CancellationException) {
        interrupted = true
        throw e
    } catch (e: Throwable) {
        interrupted = true
        throw e
    } finally {
        val endState = ending
        val deadline = stopDeadline
        if (!interrupted && endState != null && deadline != null) withContext(NonCancellable) {
            var committedMarker = false
            suspend fun stillEnding(): Boolean {
                if (state() != endState) interrupted = true
                return !interrupted
            }
            val commitStarted = now()
            val commitUntil = minOf(deadline, commitStarted + NIGHT_TERMINAL_COMMIT_MS)
            stopDeadline = commitUntil
            withTimeoutOrNull(commitUntil - commitStarted) {
                if (canCommit() && stillEnding()) {
                    writeThrough(finalThrough)
                    while (canCommit() && stillEnding()) {
                        if (!trimDaytimeSuffix()) { interrupted = true; break }
                        val attemptedEnd = stagedEnd
                        hrWindows(stagedEnd, final = true).forEach { enqueueRecord(it) }
                        val count = (stagedEnd - grid.session) / EPOCH_MS
                        val stillAllowed = canCommit()
                        val activeEpochs = count.toInt() - grid.preCount
                        val settled = drainComplete && !interrupted && stillAllowed && activeEpochs > 0 &&
                            (!requireMeasuredMotion || firstUnmeasuredEnd?.let { it > stagedEnd } != false) &&
                            daytimeStopAt()?.let { it >= stagedEnd } != false
                        val context = if (settled) captureContext?.invoke(activeEpochs, endState) else null
                        val emitSession = settled && if (captureContext != null) context != null && context.role != 0 && activeEpochs >= 60
                            else endState != SleepV2State.GRACEFUL_END || activeEpochs >= 60
                        var emittedObservation = false
                        if (emitSession) {
                            enqueueRecord(HealthRecord(stableId("sleepV2/${grid.session}/end"), "sleepSession",
                                grid.session, stagedEnd, markerStats() + ("epochs" to count.toDouble()), "wear", "measured"))
                        } else if (terminalOutcome == NightTerminalOutcome.AMBIGUOUS_ACK &&
                            !interrupted && stillAllowed && endState == SleepV2State.GRACEFUL_END &&
                            appendBatch != null && appendTerminal != null && beatSource == SensorSource.SAMSUNG &&
                            grid.policy.hr == NightHrProfile.A0 && activeEpochs >= 60) {
                            // Only durable prefix rows and this last pending group
                            // may establish an incomplete observation. Strict marker
                            // and strict finalization deliberately remain unavailable.
                            val stop = actualStop
                            val bounds = manualObservationBounds()
                            val pendingSlots = pendingBatch.filter { it.kind == "sleepEpoch" }
                            val pendingComplete = pendingSlots.withIndex().all { (i, row) ->
                                row.values["sessionMs"] == grid.session.toDouble() &&
                                    row.startMs == durableEnd + i * EPOCH_MS && row.endMs == row.startMs + EPOCH_MS
                            } && durableEnd + pendingSlots.size * EPOCH_MS == stagedEnd
                            if (stop != null && bounds != null && bounds.second == stop && pendingComplete) {
                                sleepObservationRecord(grid, stagedEnd, stop, bounds.first, bounds.second)
                                    ?.let { enqueueRecord(it); emittedObservation = true }
                            }
                        }
                        context?.let { enqueueRecord(it.record(grid.session, stagedEnd, grid.preCount, activeEpochs)) }
                        // Final pending epochs and their metadata share one DB
                        // transaction. Advance durableEnd only upon its success.
                        val committed = withContext(NonCancellable) {
                            val ok = !interrupted && stillAllowed && (appendBatch == null || flushBatch(notify = true))
                            committedMarker = ok && emitSession && durableEnd == stagedEnd
                            ok
                        }
                        if (!committed && stillEnding() && daytimeStopAt()?.let { it < attemptedEnd } == true) {
                            pendingBatch.removeAll { it.kind != "sleepEpoch" }
                            continue
                        }
                        grid.diagnostics?.let { diag ->
                            diag.completionReason = when {
                                !committed -> "terminal-transaction-rejected"
                                committedMarker -> "marker-committed"
                                emittedObservation -> "bounded-prefix-committed"
                                !drainComplete -> diag.completionReason
                                activeEpochs < 60 -> "short-session"
                                requireMeasuredMotion && firstUnmeasuredEnd?.let { it <= stagedEnd } == true -> "motion-gap"
                                context?.role == 0 && context.confirmation == 0 -> "no-start-confirmation"
                                context?.role == 0 -> "unconfirmed-end"
                                else -> "no-eligible-context"
                            }
                        }
                        grid.diagnostics?.wakeDisposition = when {
                            !committed || !drainComplete -> "failed"
                            context?.role == 1 -> "confirmed-main"
                            context?.role == 2 -> "release-nap"
                            else -> "release-diagnostic"
                        }
                        break
                    }
                }
            }
            grid.diagnostics?.let {
                if (interrupted) it.completionReason = "terminal-state-changed"
                else if (it.completionReason == "commit-pending") it.completionReason = "terminal-commit-deadline"
            }
            if (!interrupted) grid.diagnostics?.endState = endState
            // A successful transaction is authoritative even if timeout arrived on return.
            if (committedMarker && owner.isActive) onFinalized?.invoke()
        }
    }

}

internal data class SleepCaptureContext(val role: Int, val confirmation: Int, val zone: String?) {
    fun record(start: Long, end: Long, preEpochs: Int, activeEpochs: Int): HealthRecord =
        HealthRecord(stableId("sleepV2/$start/$end/contextV1"), HealthWire.SLEEP_CONTEXT_V1, start, end,
            mapOf("version" to 1.0, "role" to role.toDouble(), "confirmation" to confirmation.toDouble(),
                "preEpochs" to preEpochs.toDouble(), "activeEpochs" to activeEpochs.toDouble()), "wear", "measured",
            timeZoneIdentifier = zone?.takeIf(HealthWire::validTimeZone))
}

internal fun eligibleSleepCaptureEnd(end: SleepV2State, manualBed: Boolean, cutoffNanos: Long?,
                                     wake: ExplicitSleepBoundary?, safeManualEnd: Boolean): Boolean = when (end) {
    SleepV2State.NATURAL_END, SleepV2State.ACTIVE -> true
    SleepV2State.GRACEFUL_END -> cutoffNanos != null && safeManualEnd &&
        // A receipt-only or rejected wake still stops the sensors. It is not
        // explicit wake evidence for a night confirmed by manual bedtime.
        (!manualBed || wake?.elapsedNanos == cutoffNanos)
    SleepV2State.INTERRUPTED -> false
}

internal fun sleepCaptureContext(activeEpochs: Int, nap: Boolean, confirmation: Int,
                                 eligibleEnd: Boolean, zone: String?,
                                 autoNap: Boolean = false): SleepCaptureContext {
    val role = when {
        !eligibleEnd -> 0
        nap && confirmation == 1 && activeEpochs >= 40 -> 2
        // Daytime auto-sleep (20-89 min) or brief auto-sleep (20-29 min) classifies as nap.
        !nap && confirmation == 2 && activeEpochs >= 40 && (autoNap && activeEpochs < 180 || activeEpochs < 60) -> 2
        !nap && confirmation != 0 && activeEpochs >= 60 -> 1
        else -> 0
    }
    return SleepCaptureContext(role, confirmation, zone)
}

internal fun isAutoDaytimeNapStart(manualBed: Boolean, isNap: Boolean, scheduleStartHour: Int?,
                                   startMs: Long, zoneId: String?, mode: AutomaticSleepMode? = null): Boolean {
    if (manualBed || isNap || zoneId == null) return false
    if (mode != null) return mode == AutomaticSleepMode.WHS_DAYTIME_NAP
    if (scheduleStartHour != null) return false
    val zone = runCatching { java.time.ZoneId.of(zoneId) }.getOrNull() ?: return false
    return java.time.Instant.ofEpochMilli(startMs).atZone(zone).hour in 10..19
}

/** Distinct, incomplete observation. This is not a session-completion marker.
 * All values are measured grid/command boundaries, never interpolated stages. */
internal fun sleepObservationRecord(grid: SleepEpochGrid, prefixEnd: Long, actualStop: Long,
                                    bed: Long, wake: Long): HealthRecord? {
    val session = grid.session
    val count = (prefixEnd - session) / EPOCH_MS
    val gridBed = (bed + EPOCH_MS - 1) / EPOCH_MS * EPOCH_MS
    val expectedEnd = wake / EPOCH_MS * EPOCH_MS
    if (grid.policy.hr != NightHrProfile.A0 || session < 0 || session % EPOCH_MS != 0L ||
        prefixEnd != session + count * EPOCH_MS || count !in 1..MAX_EPOCHS.toLong() ||
        grid.preCount !in 0..120 || grid.preCount >= count ||
        bed < session || bed >= minOf(prefixEnd, wake) || gridBed < session + grid.preCount * EPOCH_MS ||
        expectedEnd <= gridBed || expectedEnd > grid.end || prefixEnd <= gridBed ||
        wake > actualStop || prefixEnd > actualStop || actualStop > grid.end ||
        (minOf(prefixEnd, expectedEnd) - gridBed) / EPOCH_MS < 60L) return null
    return HealthRecord(stableId("sleepV2/$session/observationV1"), "sleepObservationV1", session, prefixEnd,
        mapOf("version" to 1.0, "incomplete" to 1.0, "reason" to 1.0, "profile" to 0.0,
            "sessionMs" to session.toDouble(), "preEpochs" to grid.preCount.toDouble(),
            "bedMs" to bed.toDouble(), "wakeMs" to wake.toDouble(), "wakeSource" to 1.0,
            "actualStopMs" to actualStop.toDouble(), "prefixEndMs" to prefixEnd.toDouble(),
            "committedEpochs" to count.toDouble(), "expectedEndMs" to expectedEnd.toDouble()),
        "wear", "unknown")
}

/** Active overnight motion and cardiac capture using independently selected sensor routes. */
internal class SleepV2Capture(
    private val context: Context,
    private val store: HealthRecordStore,
    private val client: HealthPlatformClient,
    private val config: HealthSettings,
    private val stopRequested: () -> Boolean = { false },
    private val gracefulStopRequested: () -> Boolean = { false },
    private val wakeChannel: Channel<Unit>? = null,
    private val onEpochCaptured: (suspend (Int, Double?, Long) -> Unit)? = null,
    private val onCheckStepWake: (suspend (Int) -> Unit)? = null,
    private val onStopping: (Long) -> Unit = {},
    private val onFinalized: (suspend () -> Unit)? = null,
    private val history: MotionHistory = MotionHistory(),
    private val bedTime: Long? = null,
    private val earlyStart: Boolean = false,
    private val contact: WristContact? = null,
    private val autoWakeAt: () -> Long? = { null },
    private val manualWakeCutoffNanos: () -> Long? = { null },
    private val manualBounds: ManualNightBounds? = null,
    private val automaticAdmission: AutomaticSleepAdmission? = null,
    private val verifiedQuietStart: Boolean = false,
    private val wakeFence: () -> PendingPreWake.Token? = { null },
    private val onProvidersRegistered: (() -> Boolean) -> Unit = {},
) {
    suspend fun run() {
        if (!config.enabled || !config.overnight || !config.sleepV2) return
        val caps = client.capabilities()
        val beatRoute = client.sleepV2CardiacRoute(caps) ?: run {
            SleepDiagnostics.logSleepAdmission(automaticAdmission?.mode, SleepReason.PROVIDER_FAILED)
            return
        }
        val motionTracker = HealthTrackers.ACCELEROMETER_CONTINUOUS
        val motionSource = client.sleepV2MotionSource(context, caps) ?: run {
            SleepDiagnostics.logSleepAdmission(automaticAdmission?.mode, SleepReason.PROVIDER_FAILED)
            return
        }
        val usesSamsung = beatRoute.second == SensorSource.SAMSUNG || motionSource == SensorSource.SAMSUNG
        val created = System.currentTimeMillis()
        val elapsedNs = SystemClock.elapsedRealtimeNanos()
        val uptime = SystemClock.uptimeMillis()
        val revision = HealthBackground.consentRevision.value
        // Prefix records must already be over when they enter the watch queue.
        val earliest = store.firstSleepSlot()
        val roundedStart = maxOf(earliest, created / EPOCH_MS * EPOCH_MS)
        val automaticMode = automaticAdmission?.mode
        val daytime = automaticMode == AutomaticSleepMode.WHS_DAYTIME_NAP
        val requiresActivity = config.scheduleStartHour == null || daytime
        val captureZone = automaticAdmission?.zone ?: java.time.ZoneId.systemDefault()
        val daytimeAsleepAt = if (daytime) automaticAdmission?.asleepAt ?: return else null
        val daytimeCutoff = DaytimeWakeCutoff()
        val isNap = manualBounds?.nap == true
        if (isNap) history.clear()
        val handoff = history.takeForCapture(roundedStart, earliest,
            originMs = created - elapsedNs / 1_000_000L, revision = revision)
        val activeStart = roundedStart
        val partial = if (daytime) handoff.daytimeActive(motionSource, created) else handoff.active
        val coldDaytime = daytime && partial == null
        val prefix = handoff.prefix
        val session = prefix.firstOrNull()?.startMs ?: activeStart
        var plan = if (motionSource == SensorSource.WEAR) MotionPlan.choose(context, false) else MotionPlan(false, 0)
        val activeMotion = if (motionSource == SensorSource.WEAR)
            ActiveMotionControl(com.gw7.netbridge.BuildConfig.LOXIS_NIGHT_EXTENDED_MOTION) else null
        val hrProfile = if (usesSamsung)
            NightHrProfile.valueOf(com.gw7.netbridge.BuildConfig.LOXIS_NIGHT_HR_PROFILE) else NightHrProfile.A0
        val power = SleepPower(context)
        val diagnostics = if (com.gw7.netbridge.BuildConfig.DEBUG ||
            com.gw7.netbridge.BuildConfig.ENABLE_SLEEP_DIAGNOSTICS) SleepDiagnostics() else null
        diagnostics?.let {
            it.preSource = handoff.source
            it.powerSave = context.getSystemService(android.os.PowerManager::class.java).isPowerSaveMode
        }
        val grid = SleepEpochGrid(session, preCount = prefix.size, policy = NightCapturePolicy(hrProfile),
            motionSource = motionSource, diagnostics = diagnostics)
        grid.seedActive(activeStart, partial)
        val overnightState = OvernightSleepState(activeStart, config.scheduleStartHour != null, earlyStart)
        var automaticConfirmation = verifiedQuietStart || daytimeAsleepAt != null
        var whsEpisodeAt = daytimeAsleepAt // one live overnight/nap capture owns this proof

        // Both SensorEvent clocks and the grid use one monotonic origin, independent of
        // wall-clock changes between the two registration callbacks.
        fun wallAt(nanos: Long) = created + (nanos - elapsedNs) / 1_000_000L
        fun clock() = wallAt(SystemClock.elapsedRealtimeNanos())
        fun verifiedBed(): Long? {
            val bounds = manualBounds ?: return null
            if (bounds.consentRevision != revision) return null
            val bed = bounds.bed ?: return null
            if (bed.elapsedNanos > elapsedNs) return null
            val b = wallAt(bed.elapsedNanos)
            if (kotlin.math.abs(b - bed.utcMs) > 2_000L ||
                (b + EPOCH_MS - 1) / EPOCH_MS != (bed.utcMs + EPOCH_MS - 1) / EPOCH_MS ||
                b < session || (b + EPOCH_MS - 1) / EPOCH_MS * EPOCH_MS < activeStart) return null
            return b
        }
        fun verifiedManualBounds(): Pair<Long, Long>? {
            val bed = manualBounds?.bed ?: return null
            val b = verifiedBed() ?: return null
            val wake = manualBounds.wake ?: return null
            if (wake.elapsedNanos <= bed.elapsedNanos || wake.elapsedNanos > SystemClock.elapsedRealtimeNanos() ||
                manualWakeCutoffNanos() != wake.elapsedNanos || power.charging() || power.charged ||
                sleepPowerPaused(context) || gracefulStopRequested() || contact?.onBody == false) return null
            val w = wallAt(wake.elapsedNanos)
            // Both explicit wall/elapsed stamps agree with this session's
            // monotonic grid, including exact rounding edges.
            if (kotlin.math.abs(w - wake.utcMs) > 2_000L || w / EPOCH_MS != wake.utcMs / EPOCH_MS ||
                kotlin.math.abs(clock() - System.currentTimeMillis()) > 2_000L) return null
            return b to w
        }
        fun activityStillAllowed(): Boolean {
            if (!requiresActivity) return true
            val grant = ActivityGrantFence.current(context) ?: return false
            return automaticAdmission?.grantToken?.let { it == grant.token } != false
        }

        fun activityZoneValid() = java.time.ZoneId.systemDefault() == captureZone &&
            (manualBounds == null || manualBounds.captureTimeZone() == captureZone.id)
        suspend fun state(): SleepV2State {
            val now = System.currentTimeMillis()
            if (stopRequested() || HealthBackground.manual.value || (usesSamsung && client.policyBlocked()) ||
                HealthBackground.consentRevision.value != revision ||
                kotlin.math.abs(clock() - now) > 2_000 ||
                !HealthPermissions.backgroundAllowedFor(context, beatRoute.first, beatRoute.second) ||
                !HealthPermissions.backgroundAllowedFor(context, motionTracker, motionSource) ||
                !activityStillAllowed() ||
                (requiresActivity && !activityZoneValid()) ||
                store.settings() != config || store.paused(now)) return SleepV2State.INTERRUPTED
            if (manualWakeCutoffNanos() != null) return SleepV2State.GRACEFUL_END
            if (power.charging() || sleepPowerPaused(context) || gracefulStopRequested() ||
                contact?.offAt?.let { SystemClock.elapsedRealtime() - it >= 300_000 } == true)
                return SleepV2State.GRACEFUL_END
            if (daytimeAsleepAt != null) {
                val proof = store.daytimeSleepState(daytimeAsleepAt)
                val wall = clock()
                proof.wakeAt?.let { daytimeCutoff.observe(it, daytimeAsleepAt, maxOf(wall, System.currentTimeMillis())) }
                autoWakeAt()?.let { daytimeCutoff.observe(it, daytimeAsleepAt, wall) }
                if (daytimeCutoff.at != null) return SleepV2State.NATURAL_END
                if (!proof.asleep) return SleepV2State.INTERRUPTED
                return SleepV2State.ACTIVE
            }
            // Pin the actual, authorized ASLEEP episode, not a wall-clock window.
            // An explicitly observed new sleep replaces the old episode after a return
            // to sleep; repeat AWAKE or UNKNOWN may not shift its first confirmed wake.
            val oldest = if (config.scheduleStartHour == null) now - 12 * 60 * 60_000L else activeStart
            val observed = store.verifiedAsleepSince()?.takeIf {
                it in maxOf(oldest, now - SystemClock.elapsedRealtime())..now
            }
            if (observed != null) {
                if (!isNap) automaticConfirmation = true
                if (whsEpisodeAt != observed && store.beginDaytimeSleepCapture(observed)) whsEpisodeAt = observed
            }
            val inside = HealthBackground.inNightWindow(config, store, now)
            return overnightState.state(now, inside, autoWakeAt(),
                { since -> store.observedWakeSince(since) ||
                    whsEpisodeAt != null && store.verifiedWakeAtSince(since, whsEpisodeAt) != null },
                store::observedUnknownAfterSleepSince)
        }
        if (contact?.onBody == false ||
            daytimeAsleepAt != null && !store.beginDaytimeSleepCapture(daytimeAsleepAt) ||
            state() != SleepV2State.ACTIVE) return
        val captureJob = currentCoroutineContext().job
        fun captureAllowed() = captureJob.isActive && !stopRequested() && !HealthBackground.manual.value && (!usesSamsung || !client.policyBlocked()) &&
            HealthBackground.consentRevision.value == revision &&
            kotlin.math.abs(clock() - System.currentTimeMillis()) <= 2_000 &&
            HealthPermissions.backgroundAllowedFor(context, beatRoute.first, beatRoute.second) &&
            HealthPermissions.backgroundAllowedFor(context, motionTracker, motionSource) &&
            activityStillAllowed() &&
            (!requiresActivity || activityZoneValid())
        val publicBeat = if (beatRoute.second == SensorSource.WEAR) PublicBeatControl() else null
        val nightHr = if (beatRoute.second == SensorSource.SAMSUNG) SamsungNightHrControl(::captureAllowed) else null
        val nightMotion = if (motionSource == SensorSource.SAMSUNG) SamsungNightHrControl(::captureAllowed) else null
        if (!daytime && prefix.isNotEmpty() && !power.commit { store.appendNightBatch(prefix, config, revision, notify = false, mayCommit = ::captureAllowed) }) return
        val audit = NightCaptureAudit.begin()
        var cutoff: Long? = null
        var finalUnknownWakeAt: Long? = null
        try {
            captureSleepEpochs(
                audit = audit,
                grid = grid,
                manualStopAt = { manualWakeCutoffNanos()?.let(::wallAt) },
                daytimeStopAt = { daytimeCutoff.at },
                coldDaytimeStart = coldDaytime,
                requireMeasuredMotion = daytime,
                onDaytimeGridReady = if (daytime) suspend {
                    state() == SleepV2State.ACTIVE && power.commit {
                        store.appendNightBatch(handoff.prefixThrough(grid.session, grid.next), config, revision,
                            notify = false, daytimeAsleepAt = daytimeAsleepAt, mayCommit = ::captureAllowed)
                    }
                } else null,
                manualObservationBounds = { if (isNap) null else verifiedManualBounds() },
                captureContext = { activeEpochs, end ->
                    finalUnknownWakeAt = overnightState.unknownWakeAt.takeIf { end == SleepV2State.NATURAL_END }
                    val manualBed = manualBounds?.bed != null && manualBounds.consentRevision == revision
                    val confirmation = when {
                        manualBed -> 1
                        automaticConfirmation -> 2
                        else -> 0
                    }
                    val eligibleEnd = eligibleSleepCaptureEnd(end, manualBed, manualWakeCutoffNanos(),
                        manualBounds?.wake, !gracefulStopRequested() && !sleepPowerPaused(context) &&
                            !power.charging() && contact?.onBody != false)
                    val zone = manualBounds?.captureTimeZone() ?: captureZone.id.takeIf {
                        manualBounds == null && java.time.ZoneId.systemDefault() == captureZone
                    }
                    val autoNap = isAutoDaytimeNapStart(manualBed, isNap, config.scheduleStartHour,
                        daytimeAsleepAt ?: activeStart, zone, automaticMode)
                    sleepCaptureContext(activeEpochs, isNap, confirmation, eligibleEnd, zone, autoNap = autoNap)
                },
                onProvidersRegistered = { onProvidersRegistered(::captureAllowed) },
                now = ::clock,
                state = ::state,
                samples = { tracker ->
                    client.sleepV2Samples(tracker, ::wallAt, plan.batchUs, plan.wake,
                        mayFinishOnFlush = ::captureAllowed,
                        publicBeat = publicBeat.takeIf { tracker == beatRoute.first },
                        activeMotion = activeMotion.takeIf { tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS })
                },
                samsungBatches = nightHr?.let { client.batchesResolved(caps, beatRoute.first, nightHr = it) },
                samsungMotionBatches = nightMotion?.let { client.batchesResolved(caps, motionTracker, nightHr = it) },
                nightMotion = nightMotion,
                motionBatchMs = if (nightMotion == null) plan.batchUs / 1000L else 0L,
                nightHr = nightHr,
                publicBeat = publicBeat,
                onStopping = { cutoff = it; onStopping(it) },
                onObservedEnd = observed@{ endState, stop ->
                    // Do not publish retrospective evidence after a process restart, a
                    // changed owner/clock, or a forced power/contact/privacy stop.
                    fun safe() = captureAllowed() && manualBounds?.consentRevision == revision &&
                        !power.charging() && !power.charged && !sleepPowerPaused(context) &&
                        !gracefulStopRequested() && contact?.onBody != false
                    if (!safe()) return@observed
                    val manual = manualBounds?.observedWake?.takeIf { action ->
                        manualWakeCutoffNanos() == action.elapsedNanos &&
                            action.elapsedNanos <= SystemClock.elapsedRealtimeNanos() &&
                            kotlin.math.abs(wallAt(action.elapsedNanos) - action.utcMs) <= 2_000L
                    }?.let { wallAt(it.elapsedNanos) }
                    val episode = whsEpisodeAt
                    val whs = if (endState == SleepV2State.NATURAL_END && episode != null)
                        store.verifiedWakeAtSince(activeStart, episode) else null
                    val record = observedSleepEndRecord(grid.session, activeStart, stop, endState,
                        manual, autoWakeAt(), whs) ?: return@observed
                    power.commit {
                        store.appendObservedWake(record, config, revision, episode) {
                            safe() && (record.values["wakeSource"] != 2.0 || autoWakeAt() == record.endMs)
                        }
                    }
                },
                appendTerminal = { records, notify, inBudget ->
                    power.commit {
                        store.appendNightBatch(records, config, revision, notify, wakeFence(), daytimeAsleepAt,
                            unknownWakeAt = finalUnknownWakeAt) {
                            inBudget() && captureAllowed()
                        }
                    }
                },
                activeMotion = activeMotion,
                onMotionRegistered = { plan = it },
                markerStats = { power.stats(plan, grid, verifiedBed()) },
                append = { record -> store.appendNightBatch(listOf(record), config, revision, mayCommit = ::captureAllowed) },
                beatTracker = beatRoute.first,
                beatSource = beatRoute.second,
                appendBatch = { records, notify ->
                    power.commit {
                        store.appendNightBatch(records, config, revision, notify,
                            daytimeAsleepAt = daytimeAsleepAt, mayCommit = ::captureAllowed)
                    }
                },
                batchFlushEpochs = 10,
                wakeChannel = wakeChannel,
                emitHrWindow = config.heartRateMode != HeartRateMode.MANUAL_ONLY,
                onMotionEpoch = { review ->
                    val count = review.count
                    val variance = review.variance
                    val elapsedEnd = elapsedNs / 1_000_000L + review.end - created
                    onEpochCaptured?.invoke(count, variance, elapsedEnd)
                    if ((daytime || count >= 60) && count % 3 == 0 && variance != null && variance.isFinite() &&
                        variance >= 0.25 && SystemClock.elapsedRealtime() - elapsedEnd in 0..180_000L) {
                        onCheckStepWake?.invoke(count)
                    }
                },
                onFinalized = onFinalized,
            )
        } finally {
            grid.finishMotionDiagnostics(cutoff ?: clock())
            diagnostics?.motionRegistrations =
                if (activeMotion?.registered?.isCompleted == true || nightMotion?.flushAction?.isCompleted == true) 1 else 0
            diagnostics?.powerSave = context.getSystemService(android.os.PowerManager::class.java).isPowerSaveMode
            diagnostics?.log(grid, (SystemClock.elapsedRealtimeNanos() - elapsedNs) / 1_000_000L,
                SystemClock.uptimeMillis() - uptime, clock())
            if (audit != null) {
                val expected = ((minOf(cutoff ?: clock(), grid.end) - (grid.session + grid.preCount * EPOCH_MS)).coerceAtLeast(0) / EPOCH_MS).toInt()
                NightCaptureAudit.end(audit, if (captureAllowed())
                    audit.summary(grid, expected, power.held, plan.batchUs) else null)
            }
        }
    }
}
