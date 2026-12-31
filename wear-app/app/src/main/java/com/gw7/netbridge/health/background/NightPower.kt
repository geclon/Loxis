package com.gw7.netbridge.health.background

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthRecord
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred

internal data class MotionPlan(val wake: Boolean, val batchUs: Int) {
    companion object {
        private const val EXTENDED_BATCH_US = 120_000_000
        private const val EXTENDED_RESERVED_EVENTS = 3750
        // The shared FIFO maximum is not a per-listener guarantee. Preserve the
        // proven reference cadence unless this exact registered wake-up sensor
        // has enough reserved capacity for 120s + 20% headroom at 25 Hz.
        fun active(fifo: Int, reserved: Int, wake: Boolean, experimental: Boolean): MotionPlan =
            MotionPlan(wake, if (experimental && wake && fifo >= EXTENDED_RESERVED_EVENTS &&
                reserved >= EXTENDED_RESERVED_EVENTS) EXTENDED_BATCH_US else latency(fifo, false))

        fun latency(fifo: Int, pre: Boolean): Int {
            // Allow capacity for other users of the sensor hub and delivery jitter.
            val cap = if (pre) 180_000_000L else HealthPlatformClient.SLEEP_V2_ACCEL_BATCH_US.toLong()
            return (fifo.coerceAtLeast(0).toLong() * 32_000L).coerceAtMost(cap).toInt()
        }
        fun choose(context: Context, pre: Boolean): MotionPlan {
            val manager = context.getSystemService(SensorManager::class.java)
            val wake = if (pre) null else manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
                ?.takeIf { it.fifoMaxEventCount >= 64 }
            val chosen = wake ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            return MotionPlan(wake != null, latency(chosen?.fifoMaxEventCount ?: 0, pre))
        }
    }
}

/** Registration and drain belong to one active accelerometer collection only.
 * A flush acknowledgement is not a consumer/commit acknowledgement. The owner
 * must join the normal collector and enforce the shared terminal deadline. */
internal class ActiveMotionControl(val experimentalBatching: Boolean = false) {
    val registered = CompletableDeferred<MotionPlan>()
    val request = CompletableDeferred<Unit>()
    val flushed = CompletableDeferred<Boolean>()
    suspend fun finish(): Boolean {
        request.complete(Unit)
        return flushed.await()
    }
}

internal class SleepPower(private val context: Context) {
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Loxis:SleepWrite")
    private val battery = context.getSystemService(BatteryManager::class.java)
    private fun level() = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    private val initial = level()
    var held = 0L
        private set
    var charged = false
    fun charging(): Boolean = battery.isCharging.also { if (it) charged = true }
    suspend fun commit(work: suspend () -> Boolean): Boolean {
        val t = SystemClock.elapsedRealtime()
        lock.acquire(5_000L)
        try { return work() }
        finally {
            held += (SystemClock.elapsedRealtime() - t).coerceIn(0, 5000)
            if (lock.isHeld) lock.release()
        }
    }
    fun stats(plan: MotionPlan, grid: SleepEpochGrid, bed: Long?): Map<String,Double> = buildMap {
        val end = level()
        if (initial in 0..100 && end in 0..100) {
            put("batteryStart", initial.toDouble())
            put("batteryEnd", end.toDouble())
        }
        put("charged", if (charged) 1.0 else 0.0)
        put("lockMs", held.toDouble())
        // Legacy wire keys describe the requested rate and actual successful
        // registration's configured latency; neither claims a measured cadence.
        if (grid.motionSource == com.gw7.netbridge.health.ipc.SensorSource.WEAR) {
            put("motionHz", 25.0)
            put("batchMs", (plan.batchUs / 1000).toDouble())
        }
        put("preEpochs", grid.preCount.toDouble())
        put("lateIbi", grid.lateIbi.toDouble())
        put("ibiBatches", grid.ibiBatches.toDouble())
        if (bed != null && bed in grid.session until grid.next) put("bedMs", bed.toDouble())
    }
}

internal enum class AutomaticSleepMode { SCHEDULED_NIGHT, WHS_SLEEP, WHS_DAYTIME_NAP }

internal data class AutomaticSleepAdmission(
    val mode: AutomaticSleepMode, val asleepAt: Long?, val zone: ZoneId, val grantToken: String?
)

internal fun firstDaytimeSleepSlot(created: Long, earliest: Long) =
    maxOf(earliest, ((created + EPOCH_MS - 1) / EPOCH_MS) * EPOCH_MS)

internal class DaytimeWakeCutoff {
    @Volatile var at: Long? = null
        private set

    @Synchronized fun observe(candidate: Long, asleepAt: Long, now: Long): Long? {
        if (candidate > asleepAt && candidate <= now) at = minOf(at ?: candidate, candidate)
        return at
    }
}

internal class NightTail {
    private var since: Long? = null
    fun finished(now: Long, awake: Boolean): Boolean {
        if (!awake) { since = null; return false }
        if (since == null) since = now
        return now - requireNotNull(since) >= 20 * 60_000L
    }
}

// A bounded in-memory motion history. Never persist raw axes or a pre-sleep-only session.
internal class MotionHistory {
    private val recent = ArrayDeque<HealthRecord>()
    private val historyMs = 3_600_000L
    private var slot = -1L
    // PRE's largest sensor batch is 180 s. Two delivered batches may overlap
    // or arrive in reverse order. Keep just that raw tail; older rows are compact.
    private class Pending(val epoch: SleepEpoch) {
        var snapshot: HealthRecord? = null
        fun row() = snapshot ?: epoch.record(epoch.start).also { snapshot = it }
    }
    private val tail = java.util.TreeMap<Long, Pending>()
    private var source: SensorSource? = null
    private var quietReady = false
    private var captureOriginMs: Long? = null
    private var captureRevision: Long? = null

    // Transfer ownership of the in-memory partial epoch only once. The prefix
    // contains completed slots, never a serialized version of the partial slot.
    internal data class Handoff(val prefix: List<HealthRecord>, val active: SleepEpoch?, val source: SensorSource? = null) {
        fun daytimeActive(source: SensorSource, at: Long): SleepEpoch? =
            active?.takeIf { it.motionSource == source && it.canCoverMotion(at) }

        fun prefixThrough(session: Long, activeStart: Long): List<HealthRecord> {
            val completed = prefix.associateBy { it.startMs }
            return (session until activeStart step EPOCH_MS).map { start ->
                val id = stableId("sleepV2/$session/$start")
                completed[start]?.let { it.copy(id = id, values = it.values + ("sessionMs" to session.toDouble())) }
                    ?: HealthRecord(id, "sleepEpoch", start, start + EPOCH_MS,
                        mapOf("sessionMs" to session.toDouble(), "accSamples" to 0.0), "wear", "unknown")
            }
        }
    }

    @Synchronized fun clear() {
        recent.clear(); tail.clear(); slot = -1; source = null; quietReady = false
        captureOriginMs = null; captureRevision = null
    }

    @Synchronized fun add(sample: SensorSample, originMs: Long? = null, revision: Long? = null): Boolean {
        // A restarted preparation registration or changed consent cannot join
        // old motion to a new clock/session. Unprovenanced synthetic callers
        // are supported for tests; production supplies both values.
        if ((originMs == null) != (revision == null) || (originMs != null && originMs < 0)) {
            clear()
            return false
        }
        if (slot >= 0 && (captureOriginMs != originMs || captureRevision != revision)) clear()
        if (sample.timestampMs < 0) return false
        val start = sample.timestampMs / EPOCH_MS * EPOCH_MS
        if (start < slot - 180_000L || (source != null && sample.source != source)) return false
        val pending = tail[start] ?: Pending(SleepEpoch(start, sample.source))
        if (!pending.epoch.motion(sample)) return false // Bad data cannot advance the window.
        captureOriginMs = originMs
        captureRevision = revision
        source = sample.source
        pending.snapshot = null
        tail[start] = pending
        if (start < slot) {
            // A late batch can change the variance of an earlier slot. It cannot
            // trigger a new quiet admission by itself; reassess on the next edge.
            quietReady = false
            return false
        }
        if (start > slot) {
            slot = start
            while (tail.firstKey() < start - 180_000L) recent.addLast(tail.pollFirstEntry().value.row())
            while (recent.isNotEmpty() && recent.first().startMs < start - historyMs) recent.removeFirst()
            // Exact contiguous, measured, low-variance slots only. Lazy snapshots
            // keep 25-Hz sample ingestion cheap and avoid recomputing unchanged rows.
            val fromTail = tail.headMap(start, false).descendingMap().values.asSequence().map { it.row() }
            val previous = fromTail + recent.asReversed().asSequence()
            var edge = start
            var quiet = 0
            for (row in previous) {
                if (row.endMs != edge || (row.values["motionVariance"] ?: 1.0) >= 0.08) break
                edge = row.startMs
                if (++quiet == 24) break
            }
            quietReady = quiet == 24
        }
        return quietReady
    }

    @Synchronized fun takeForCapture(
        activeStart: Long, earliest: Long = 0L, originMs: Long? = null, revision: Long? = null
    ): Handoff {
        // The two registrations take separate wall/monotonic clock snapshots.
        // Allow only a bounded rounding/snapshot skew, not a wall-clock shift.
        val savedOrigin = captureOriginMs
        val matching = if (originMs == null || revision == null) {
            originMs == null && revision == null && savedOrigin == null && captureRevision == null
        } else {
            savedOrigin != null && originMs >= 0 && savedOrigin >= 0 &&
                revision == captureRevision && kotlin.math.abs(originMs - savedOrigin) <= 5L
        }
        if (!matching || activeStart < earliest || activeStart < 0 || activeStart % 30_000L != 0L) {
            clear()
            return Handoff(emptyList(), null)
        }

        val source = this.source
        val partial = tail[activeStart]?.epoch
        val range = maxOf(earliest, activeStart - historyMs) until activeStart
        val available = recent.filter { it.startMs in range } +
            tail.filterKeys { it in range }.values.map { it.row() }
        clear()
        val first = available.firstOrNull { it.values["motionVariance"] != null }?.startMs
            ?: return Handoff(emptyList(), partial, source)
        if (activeStart - available.last().endMs > 180_000) return Handoff(emptyList(), partial, source)
        val byTime = available.associateBy { it.startMs }
        val prefix = (first until activeStart step 30_000L).map { t ->
            val id = stableId("sleepV2/$first/$t")
            // An empty slot has no axes to process. Avoid allocating a full sample grid per gap.
            byTime[t]?.let { it.copy(id = id, values = it.values + ("sessionMs" to first.toDouble())) }
                ?: HealthRecord(id, "sleepEpoch", t, t + 30_000L,
                    mapOf("sessionMs" to first.toDouble(), "accSamples" to 0.0), "wear", "unknown")
        }
        return Handoff(prefix, partial, source)
    }

    @Synchronized fun take(activeStart: Long, earliest: Long = 0L): List<HealthRecord> =
        takeForCapture(activeStart, earliest).prefix
}

internal fun wakeHoldUntil(settings: HealthSettings, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    val current = Instant.ofEpochMilli(now).atZone(zone)
    val end = settings.scheduleEndHour
    if (end == null || !settings.insideSchedule(current.hour)) return now + 30 * 60_000L
    val date = if (current.hour >= end) current.toLocalDate().plusDays(1) else current.toLocalDate()
    return date.atTime(end, 0).atZone(zone).toInstant().toEpochMilli()
}

internal fun preSleepTime(settings: HealthSettings, now: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    if (!settings.enabled || !settings.overnight || !settings.sleepV2) return false
    val hour = Instant.ofEpochMilli(now).atZone(zone).hour
    val scheduled = settings.scheduleStartHour
    return if (scheduled != null) hour == (scheduled + 23) % 24 else hour >= 20 || hour < 12
}

/** Suppress only preparation after an observed wake until the next new local
 * preparation window. Keep the wake instant, not a precomputed local midnight
 * or a 24h elapsed duration; date, DST, timezone and schedule changes all
 * require a fresh boundary calculation. A repeated hour is one window. */
internal fun nextPreWindowAfterWake(settings: HealthSettings, wake: Long, zone: ZoneId): Long {
    val hour = settings.scheduleStartHour?.let { (it + 23) % 24 } ?: 20
    val date = Instant.ofEpochMilli(wake).atZone(zone).toLocalDate()
    return (0L..7L).asSequence().map { date.plusDays(it).atTime(hour, 0).atZone(zone) }
        // A skipped local hour has no scheduled PRE window on that day.
        .filter { it.hour == hour && it.minute == 0 }
        .map { it.toInstant().toEpochMilli() }.firstOrNull { it > wake } ?: Long.MAX_VALUE
}

internal enum class PreEligibility {
    READY, DISABLED, PERMISSION, POWER, MANUAL, PAUSED, WAKE_HOLD, POST_WAKE, OUTSIDE_WINDOW
}

internal fun preTimeEligibility(
    settings: HealthSettings, now: Long, wake: Long?, zone: ZoneId = ZoneId.systemDefault()
): PreEligibility {
    if (!settings.enabled || !settings.overnight || !settings.sleepV2) return PreEligibility.DISABLED
    if (wake != null && now < nextPreWindowAfterWake(settings, wake, zone)) return PreEligibility.POST_WAKE
    return if (preSleepTime(settings, now, zone)) PreEligibility.READY else PreEligibility.OUTSIDE_WINDOW
}

/** Time to recheck PRE independently of delivery, without an alarm or wake lock.
 * The exact start/end hour is re-evaluated after clock or zone changes. */
internal fun preCheckDelay(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    val local = Instant.ofEpochMilli(now).atZone(zone)
    val nextHour = local.plusHours(1).withMinute(0).withSecond(0).withNano(0)
    return (nextHour.toInstant().toEpochMilli() - now).coerceIn(1L, 30_000L)
}

/** A manual wake is a scheduling decision before SQLite finishes. The
 * process-local generation spans service restarts; only that token's committed
 * transaction (or a successful consent reset) may release it. */
internal object PendingPreWake {
    internal class Token(val at: Long, val id: String = java.util.UUID.randomUUID().toString(),
                         val recovered: Boolean = false, val sessionId: String? = null,
                         val sleepSince: Long? = null) {
        val provisional: Boolean get() = sessionId != null
    }
    internal class Generation(val token: Token?, val unreadable: Boolean = false)
    @Volatile private var active = Generation(null)
    private var journal: android.util.AtomicFile? = null

    /** A tiny private no-backup control journal, not sensor data. AtomicFile
     * synchronizes the new bytes before the button handler can return. */
    @Synchronized fun restore(context: Context) {
        val file = java.io.File(context.noBackupFilesDir, "loxis-pending-wake-v1")
        if (journal?.baseFile == file) return
        val disk = android.util.AtomicFile(file)
        journal = disk
        active = try {
            java.io.DataInputStream(disk.openRead()).use { input ->
                val version = input.readInt()
                check(version in 1..2)
                val at = input.readLong()
                val id = java.util.UUID.fromString(input.readUTF()).toString()
                // Version 1 did not distinguish a capture stop from a verified wake.
                val session = if (version == 1) id else if (input.readBoolean())
                    java.util.UUID.fromString(input.readUTF()).toString() else null
                val since = if (version == 2 && session != null) input.readLong().takeIf { it >= 0L } else null
                check(at >= 0L && input.read() == -1)
                Generation(Token(at, id, recovered = true, sessionId = session, sleepSince = since))
            }
        } catch (_: java.io.FileNotFoundException) {
            Generation(null)
        } catch (_: Exception) {
            // An unreadable existing control journal cannot prove automatic
            // scheduling is safe; a new explicit wake or reset can replace it.
            Generation(null, unreadable = true)
        }
    }

    @Synchronized fun arm(at: Long): Token =
        Token(at).also { active = Generation(it) }

    @Synchronized fun armForPersistence(context: Context, at: Long): Token {
        restore(context)
        return arm(at)
    }

    @Synchronized fun armProvisional(context: Context, at: Long, sessionId: String, sleepSince: Long?): Token {
        restore(context)
        val current = active.token
        if (current?.sessionId == sessionId) return current
        return Token(at, sessionId = sessionId, sleepSince = sleepSince).also {
            active = Generation(it)
            persist(it)
        }
    }

    @Synchronized fun persist(token: Token, beforeWrite: () -> Unit = {}): Boolean {
        if (active.token !== token) return false
        val disk = journal ?: return false
        var stream: java.io.FileOutputStream? = null
        return try {
            beforeWrite()
            val out = disk.startWrite()
            stream = out
            java.io.DataOutputStream(out).apply {
                writeInt(2)
                writeLong(token.at)
                writeUTF(token.id)
                writeBoolean(token.provisional)
                token.sessionId?.let { writeUTF(it); writeLong(token.sleepSince ?: -1L) }
                flush()
            }
            // Check fsync success rather than treating AtomicFile's internal
            // log-only sync failure as a durable write.
            out.fd.sync()
            disk.finishWrite(out)
            stream = null
            true
        } catch (_: Exception) {
            stream?.let { runCatching { disk.failWrite(it) } }
            // Keep the in-memory fence; the DB transaction still has a chance
            // to commit. A failed durable write is not a crash-survival claim.
            false
        }
    }

    @Synchronized fun armDurable(context: Context, at: Long): Token =
        armForPersistence(context, at).also { persist(it) }

    @Synchronized fun retryProvisionalRelease(token: Token) {
        if (token.provisional && active.token === token)
            active = Generation(Token(token.at, token.id, recovered = true,
                sessionId = token.sessionId, sleepSince = token.sleepSince))
    }

    fun generation(): Generation = active
    fun current(): Token? = active.token
    @Synchronized fun complete(token: Token) {
        if (active.token === token) {
            runCatching { journal?.delete() }
            active = Generation(null)
        }
    }

    @Synchronized fun revoke(generation: Generation) {
        if (active === generation) {
            runCatching { journal?.delete() }
            active = Generation(null)
        }
    }

    /** Test-only process recreation: never deletes the durable journal. */
    @Synchronized fun forgetProcessForTest() {
        journal = null
        active = Generation(null)
    }
}

/** A user command timestamp, not a physiological sleep transition. UTC
 * is retained exactly; the elapsed clock controls capture ordering/cutoff. */
internal data class ExplicitSleepBoundary(val elapsedNanos: Long, val utcMs: Long) {
    fun follows(earlier: ExplicitSleepBoundary, maxSkewMs: Long = 2_000L): Boolean =
        earlier.elapsedNanos >= 0L && earlier.utcMs >= 0L &&
            elapsedNanos >= earlier.elapsedNanos && utcMs >= 0L &&
            kotlin.math.abs((utcMs - earlier.utcMs) -
                (elapsedNanos - earlier.elapsedNanos) / 1_000_000L) <= maxSkewMs

    companion object {
        fun capture() = ExplicitSleepBoundary(SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
    }
}

/** Reject delayed/future or wall-clock-discontinuous explicit UI commands.
 * Receipt-only notification actions have a separately observed receipt stamp. */
internal fun acceptedExplicitBoundary(stamped: ExplicitSleepBoundary, receipt: ExplicitSleepBoundary): ExplicitSleepBoundary? =
    stamped.takeIf { receipt.follows(it) && receipt.elapsedNanos - it.elapsedNanos in 0L..2_000_000_000L }

/** One identity for one accepted active owner. Never replace the bed or first
 * wake on a running session. Cutoff remains available even if observation
 * evidence is not eligible (e.g. power, lost contact or missing explicit bed). */
internal class ManualNightBounds(
    bed: ExplicitSleepBoundary?,
    val accepted: ExplicitSleepBoundary? = bed,
    val consentRevision: Long = -1L,
    val nap: Boolean = false
) {
    val bed: ExplicitSleepBoundary? = bed?.takeIf { declared ->
        accepted?.let { acceptedExplicitBoundary(declared, it) } != null
    }
    val id = java.util.UUID.randomUUID().toString()
    @Volatile var observedSleepSince: Long? = null
    private val startZone = ZoneId.systemDefault()
    @Volatile private var zoneChanged = false

    fun observeTimeZone(broadcastZone: String? = null) {
        if (ZoneId.systemDefault() != startZone || broadcastZone != null && broadcastZone != startZone.id)
            zoneChanged = true
    }

    fun captureTimeZone(): String? {
        observeTimeZone()
        return startZone.id.takeIf { !zoneChanged }
    }

    private data class Wake(val cutoff: ExplicitSleepBoundary, val evidence: Boolean, val explicitAction: Boolean)
    @Volatile private var firstWake: Wake? = null
    val wake: ExplicitSleepBoundary? get() = firstWake?.takeIf { it.evidence }?.cutoff
    // Unlike the manual bed-to-wake proof, an explicit wake action on an
    // automatically started capture proves the action, not the bedtime.
    val observedWake: ExplicitSleepBoundary? get() = firstWake?.takeIf { it.explicitAction }?.cutoff
    val stopBoundary: ExplicitSleepBoundary? get() = firstWake?.cutoff

    @Synchronized fun latchWake(boundary: ExplicitSleepBoundary, evidenceAllowed: Boolean = true): ExplicitSleepBoundary {
        firstWake?.let { return it.cutoff }
        val eligible = evidenceAllowed && bed != null && accepted != null &&
            boundary.elapsedNanos > bed.elapsedNanos && boundary.utcMs > bed.utcMs &&
            boundary.follows(bed) && boundary.follows(accepted)
        firstWake = Wake(boundary, eligible, evidenceAllowed && accepted != null &&
            boundary.elapsedNanos > accepted.elapsedNanos && boundary.utcMs > accepted.utcMs && boundary.follows(accepted))
        return boundary
    }
}

/** Optional off-wrist sensor. Absence is unknown, and cannot auto-start a quiet night. */
internal class WristContact(private val context: Context, private val change: () -> Unit) : SensorEventListener {
    private val manager by lazy { context.getSystemService(SensorManager::class.java) }
    @Volatile var onBody: Boolean? = null
        private set
    @Volatile var offAt: Long? = null
        private set
    @Volatile private var registered = false
    private data class TemperatureContact(val epoch: Long, val onBody: Boolean?)
    @Volatile private var temperatureContact = TemperatureContact(0L, null)
    private val temperatureContactChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val temperatureContactEpoch: kotlinx.coroutines.flow.StateFlow<Long> get() = temperatureContactChanges
    fun validTemperatureContact(epoch: Long): Boolean {
        val snapshot = temperatureContact
        return registered && snapshot.onBody == true && snapshot.epoch == epoch
    }
    fun register() {
        if (registered) return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) ?: return
        registered = runCatching { manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL) }.getOrDefault(false)
    }
    fun unregister() {
        val wasRegistered = registered
        registered = false
        if (wasRegistered) manager.unregisterListener(this)
        onBody = null
        offAt = null
        temperatureContact = TemperatureContact(temperatureContact.epoch + 1L, null)
        temperatureContactChanges.value = temperatureContact.epoch
    }
    internal companion object {
        fun decodeContact(value: Float?): Boolean? = when (value) {
            0f -> false
            1f -> true
            else -> null
        }
    }
    override fun onSensorChanged(event: SensorEvent) {
        if (!registered) return
        val next = decodeContact(event.values.firstOrNull())
        if (onBody == next) return
        // Invalidate the previous contact lease before any batched data
        // can observe the newly changed contact state.
        temperatureContact = TemperatureContact(temperatureContact.epoch + 1L, next)
        onBody = next
        offAt = if (next == false) SystemClock.elapsedRealtime() else null
        temperatureContactChanges.value = temperatureContact.epoch
        change()
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
