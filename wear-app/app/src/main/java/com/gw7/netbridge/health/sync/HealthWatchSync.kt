package com.gw7.netbridge.health.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.bluetooth.BluetoothGatt
import android.content.Intent
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.R
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.sensors.WatchHealthCapabilities
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import com.gw7.netbridge.health.measure.MeasurementActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.ByteBuffer
import java.util.UUID

/** Only the existing bonded Feature session may nominate a peer. Health data is never
 * returned over that session: Android enforces encrypted reads on the health attribute. */
object HealthWatchSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var link: Any? = null
    private var peer: String? = null
    private var announce: (() -> Unit)? = null
    private var timer: Job? = null
    private var generation = 0L
    private const val CAPABILITY_APPROVAL = "capabilityReplayApproval"
    private data class CapabilityRequest(val approval: String, val requestId: String, val peer: String,
                                         val generation: Long, val activity: Long)
    private var capabilityProbe: Job? = null
    private var capabilityProbeRequest: CapabilityRequest? = null
    private var lastCapabilityProbeAt: Pair<String, Long>? = null
    private val announcements = HealthAnnouncementGate()
    private val passiveFlush = HealthFlushGate()
    private var healthActivityEpoch = 0L
    private var readRevision = 0L
    private val envelopeProgress = HealthEnvelopeProgress()
    private var envelopeProgressKey: String? = null
    private var activityObserver: Pair<Any, (Long) -> Unit>? = null
    private val localMutations = mutableSetOf<Any>()

    // Suspend export while a local clear/settings-revoke transaction waits for the writer.
    // Reset alone is not enough: a still pinned peer could otherwise start a fresh rewind.
    // Only a short token operation holds this monitor, never the SQLite transaction.
    @Synchronized internal fun beginLocalDataMutation(): Any = Any().also {
        localMutations.add(it)
        reset()
    }
    @Synchronized internal fun endLocalDataMutation(c: Context, ticket: Any) {
        if (!localMutations.remove(ticket)) return
        reset()
        if (localMutations.isEmpty()) recordsAvailable(c)
    }

    // The callback must only enqueue work on the GATT handler, never call back into this monitor.
    @Synchronized internal fun observeActivityInvalidation(owner: Any, enqueue: (Long) -> Unit) {
        activityObserver = owner to enqueue
    }
    @Synchronized internal fun removeActivityObserver(owner: Any) {
        if (activityObserver?.first === owner) activityObserver = null
    }
    private fun invalidateActivity() {
        healthActivityEpoch++
        runCatching { activityObserver?.second?.invoke(healthActivityEpoch) }
    }
    @Synchronized internal fun activityToken(c: Context, p: String): Long? =
        healthActivityEpoch.takeIf { allowed(c, p) }
    private fun allowedActivity(c: Context, p: String, expected: Long?): Boolean =
        (expected == null || expected == healthActivityEpoch) && allowed(c, p)
    internal val passiveRefreshRequests: Long
        @Synchronized get() = passiveFlush.requests

    // A successful operation may have raced revoke/reconnect after it released the monitor.
    @Synchronized internal fun withActivityToken(c: Context, p: String, token: Long, action: () -> Unit) {
        if (healthActivityEpoch == token && allowed(c, p)) action()
    }
    private var batch = listOf<HealthRecord>()
    private var bytes: ByteArray? = null
    private var started = false
    private var includeRaw = false
    // Unknown until this pinned central's first protected rewind. Announce once so it can negotiate.
    private var includeSleepV2: Boolean? = null
    private var nightStats = false
    // Capability 0x20 is deliberately independent of legacy V2 and night statistics.
    // No proof row is offered before a protected, compatible rewind has opted in.
    private var includeSleepObservation = false
    private var wakeEvidenceNegotiated = false
    private var wakeConsentRevision = -1L
    private fun wakeAllowed() = wakeEvidenceNegotiated && observationAllowed() && streamMtu != null &&
        wakeConsentRevision == HealthBackground.consentRevision.value
    private var temperatureNegotiated = false
    private var temperatureConsentRevision = -1L
    private fun temperatureAllowed() = temperatureNegotiated && includeSleepV2 == true && nightStats &&
        streamMtu != null && temperatureConsentRevision == HealthBackground.consentRevision.value
    private var energyNegotiated = false
    private var energyConsentRevision = -1L
    private fun energyAllowed() = energyNegotiated && includeSleepV2 == true && nightStats &&
        streamMtu != null && energyConsentRevision == HealthBackground.consentRevision.value
    private var negotiationRevision = 0L
    private fun observationAllowed() = includeSleepObservation && includeSleepV2 == true && nightStats
    @Synchronized internal fun observationNegotiated(c: Context): Boolean = allowed(c, peer) && observationAllowed()
    private var applying: String? = null
    // Extended rewind opts in to sequential reads and reports the central's
    // negotiated write capacity. Old clients still explicitly advance each frame.
    private var streamMtu: Int? = null
    // Opt-in flag (bit 2 of rewind flags): allows up to 500-byte payload chunks (505-byte ATT reads).
    private var largeFrames = false
    // Opt-in flag (bit 3 of rewind flags): packs up to 16 non-waveform records (<= 12 KB) per envelope.
    private var batchRecords = false
    private var currentEnvelopeIds = listOf<String>()
    private var currentEnvelopeCount = 0
    private val rejected = mutableSetOf<String>()
    private var lastLength = 0
    private var pos = 0
    private val requests = MutableStateFlow<HealthRemoteRequest?>(null)
    val pending: StateFlow<HealthRemoteRequest?> = requests.asStateFlow()
    private var deadline = 0L
    private var staged:Triple<HealthRemoteRequest,ByteArray,Long>?=null
    @Synchronized fun invalidateLocalData(context:Context) { reset() }
    private var partial = ByteArray(0)
    private fun prefs(c:Context)=c.getSharedPreferences("loxis_health_link_v1",Context.MODE_PRIVATE)
    // Both callers verify BOND_BONDED. Use the OS bond identity only if there is
    // exactly one bond. Never substitute a newly paired phone for the approved one.
    @android.annotation.SuppressLint("MissingPermission")
    private fun soleBond(c: Context) = runCatching {
        c.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter.bondedDevices.singleOrNull()?.address
    }.getOrNull()
    internal fun matches(pin: String?, active: String?, incoming: String?, sole: String?): Boolean =
        pin != null && active != null && incoming != null &&
            ((pin == active && active == incoming) || (pin == sole && (active == sole || active == incoming || incoming == sole)))

    private var lastSyncWrittenElapsed = 0L
    @Volatile private var lastSyncCached = 0L
    fun lastSync(c: Context) = maxOf(lastSyncCached, prefs(c).getLong("lastSync", 0))
    private fun synced(c: Context) {
        val now = System.currentTimeMillis()
        lastSyncCached = now
        val elapsed = SystemClock.elapsedRealtime()
        // Throttle async SharedPreferences writes so confirm()'s durable commit()
        // never stalls behind a backlog of queued apply() fsyncs during record pulls.
        if (lastSyncWrittenElapsed == 0L || elapsed - lastSyncWrittenElapsed >= 2_000L) {
            lastSyncWrittenElapsed = elapsed
            prefs(c).edit().putLong("lastSync", now).apply()
        }
    }
    fun isEnabled(c: Context) = prefs(c).contains("peer")
    fun isRawExportEnabled(c:Context) = prefs(c).getBoolean("raw",false)
    @Synchronized fun setRawExportEnabled(c:Context,enabled:Boolean) {
        prefs(c).edit().putBoolean("raw",enabled && isEnabled(c)).apply()
        if (!enabled) {
            if (batch.any { it.kind == "ppg" }) {
                clearBatch()
                announcements.endPull()
            }
            // An already prepared PPG frame may be waiting on the GATT handler.
            invalidateActivity()
        }
        recordsAvailable(c)
    }
    val candidatePeerId:String? get()=synchronized(this){peer}
    @Synchronized fun setEnabled(c:Context,enabled:Boolean,expectedPeerId:String?=null):Boolean {
        if(enabled) {
            val id=peer?.takeIf { it==expectedPeerId } ?: return false
            val edit=prefs(c).edit()
            val oldPin = prefs(c).getString("peer", null)
            val newPin = soleBond(c) ?: id
            if (oldPin != newPin) edit.remove("raw").remove("recent")
            if (oldPin != newPin || !prefs(c).contains(CAPABILITY_APPROVAL))
                edit.putString(CAPABILITY_APPROVAL, UUID.randomUUID().toString())
            if (!edit.putString("peer",newPin).commit()) return false
            if (oldPin != newPin) reset()
            recordsAvailable(c)
        } else {
            val saved=prefs(c).edit().clear().commit()
            reset();return saved
        }
        return true
    }
    /** This is intentionally not part of rewind/refill. A successful provider flush is not
     * proof of a new record; the actual SQLite commit is the source of recordsAvailable(). */
    private fun requestPassiveFlush(c: Context, p: String, epoch: Long) {
        val app = c.applicationContext
        val ticket = synchronized(this) {
            if (epoch != generation || !allowed(app, p)) return
            passiveFlush.begin(SystemClock.elapsedRealtime()) ?: return
        }
        scope.launch(Dispatchers.IO) {
            try {
                val authorized = synchronized(this@HealthWatchSync) { epoch == generation && allowed(app, p) }
                if (authorized) HealthBackground.flushPassive(app)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* actual store callbacks still announce any durable records */ }
            finally { synchronized(this@HealthWatchSync) { passiveFlush.finish(ticket) } }
        }
    }

    @Synchronized internal fun connected(c:Context, owner:Any,p:String,signal:()->Unit) {
        reset(); link=owner; peer=p; announce=signal; recordsAvailable(c)
        requestPassiveFlush(c, p, generation)
    }
    @Synchronized internal fun disconnected(owner:Any) {
        if(link !== owner) return
        reset();link=null;peer=null;announce=null
    }
    private fun reset() {
        generation++
        capabilityProbe?.cancel()
        capabilityProbe = null
        capabilityProbeRequest = null
        announcements.reset()
        envelopeProgress.clear()
        invalidateActivity()
        negotiationRevision++
        includeSleepObservation = false
        wakeEvidenceNegotiated = false
        wakeConsentRevision = -1L
        temperatureNegotiated = false
        energyNegotiated = false
        energyConsentRevision = -1L
        temperatureConsentRevision = -1L
        rejected.clear();streamMtu=null;largeFrames=false;batchRecords=false;includeSleepV2=null;nightStats=false;timer?.cancel();timer=null;clearBatch();applying=null;requests.value=null;partial=ByteArray(0);staged=null
    }
    private fun clearBatch(){batch=emptyList();bytes=null;envelopeProgressKey=null;currentEnvelopeIds=emptyList();currentEnvelopeCount=0;pos=0;lastLength=0;started=false;readRevision++}
    private fun allowed(c:Context,p:String?):Boolean {
        if (localMutations.isNotEmpty()) return false
        val pin = prefs(c).getString("peer", null) ?: return false
        if (pin == peer && peer == p) return true
        return matches(pin,peer,p,soleBond(c))
    }
    // Legacy local sharing consent predates the optional replay extension. Its
    // canonical pinned bond remains the identity, until a new local approval.
    private fun capabilityApproval(c: Context): String? {
        val pin = prefs(c).getString("peer", null) ?: return null
        return prefs(c).getString(CAPABILITY_APPROVAL, null) ?: "legacy/$pin"
    }

    private fun capabilityCurrent(c: Context, request: CapabilityRequest): Boolean = synchronized(this) {
        request.generation == generation && request.activity == healthActivityEpoch &&
            allowed(c, request.peer) && request.approval == capabilityApproval(c)
    }

    /** A replay is an optional authenticated metadata request; never a sensor
     * command, never a new bond, and never progress in record delivery.
     * If this installation has not observed capabilities yet, perform one
     * bounded capability discovery asynchronously. Normal queue commits announce
     * the result, so neither the GATT worker nor legacy rewind is blocked.
     */
    private fun replayWatchCapabilities(c: Context, p: String, id: UUID, expectedActivity: Long?): HealthControlOutcome {
        if (id.mostSignificantBits == 0L && id.leastSignificantBits == 0L) return HealthControlOutcome.REJECTED
        val app = c.applicationContext
        val request = synchronized(this) {
            if (!allowedActivity(app, p, expectedActivity)) return HealthControlOutcome.REJECTED
            val approval = capabilityApproval(app) ?: return HealthControlOutcome.REJECTED
            CapabilityRequest(approval, id.toString(), p, generation, healthActivityEpoch)
        }
        val store = HealthRecordStore(app)
        val valid = { capabilityCurrent(app, request) }
        return when (runBlocking { store.replayCapabilities(request.approval, request.requestId, valid) }) {
            HealthRecordStore.CapabilityReplay.ACCEPTED, HealthRecordStore.CapabilityReplay.QUEUED ->
                if (valid()) HealthControlOutcome.REPLAY else HealthControlOutcome.REJECTED
            HealthRecordStore.CapabilityReplay.REJECTED -> HealthControlOutcome.REJECTED
            HealthRecordStore.CapabilityReplay.NEED_SNAPSHOT -> synchronized(this) {
                if (!valid()) return HealthControlOutcome.REJECTED
                if (capabilityProbe?.isCompleted == false) {
                    return if (capabilityProbeRequest == request) HealthControlOutcome.REPLAY else HealthControlOutcome.REJECTED
                }
                val now = SystemClock.elapsedRealtime()
                if (lastCapabilityProbeAt?.let { it.first == request.approval && now - it.second in 0L until 15_000L } == true)
                    return HealthControlOutcome.REJECTED
                capabilityProbeRequest = request
                lastCapabilityProbeAt = request.approval to now
                capabilityProbe = scope.launch(Dispatchers.IO) {
                    try {
                        if (valid()) {
                            WatchHealthCapabilities.publishIfChanged(app, HealthPlatformClient(app), store, mayCommit = valid)
                            if (valid()) store.replayCapabilities(request.approval, request.requestId, valid)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* A later explicit sync can retry; no background polling. */ }
                }
                HealthControlOutcome.REPLAY
            }
        }
    }

    @Synchronized internal fun preflightDenied(c: Context, p: String) =
        !isEnabled(c) && peer != null && (peer == p || soleBond(c) == peer)

    // The watch's Sync now button passes the activity. Store commits use app context.
    fun recordsAvailable(context: android.app.Activity) = syncNow(context)

    @Synchronized fun recordsAvailable(context: Context) {
        if (!allowed(context, peer)) return
        announcements.changed()
        scheduleAnnouncement(context.applicationContext)
    }

    // One generation-scoped job coalesces commits during both a pull and the pending query.
    // A stalled pull eventually becomes quiet. EOF expedites a dirty queue without a sensor flush.
    private fun scheduleAnnouncement(c: Context) {
        if (timer?.isActive == true || !announcements.pending) return
        val epoch = generation
        timer = scope.launch {
            delay(600L)
            while (true) {
                val wait = synchronized(this@HealthWatchSync) {
                    if (generation != epoch || timer !== coroutineContext.job) return@launch
                    if (!allowed(c, peer)) { timer = null; announcements.clearPending(); return@launch }
                    val now = SystemClock.elapsedRealtime()
                    val remaining = announcements.waitMs(now)
                    if (remaining == null) { timer = null; return@launch }
                    if (remaining == 0L) announcements.takeReady(now)
                    remaining
                }
                if (wait > 0L) { delay(wait); continue }
                val query = synchronized(this@HealthWatchSync) {
                    QueueFilter(includeSleepV2 != false, observationAllowed(), temperatureAllowed(), energyAllowed(), wakeAllowed(), rejected.toSet(), negotiationRevision)
                }
                val pending: Result<List<HealthRecord>> = try {
                    Result.success(HealthRecordStore(c).pending(1, isRawExportEnabled(c), query.skip,
                        includeSleepV2 = query.sleep, includeSleepObservation = query.observation,
                        includeNightTemperature = query.temperature, includeEnergyContext = query.energy, includeWakeEvidence = query.wake))
                }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Result.failure(e) }
                val shouldSignal = synchronized(this@HealthWatchSync) {
                    if (generation != epoch || timer !== coroutineContext.job) return@launch
                    if (pending.isFailure) {
                        announcements.queryFailed(SystemClock.elapsedRealtime())
                    } else announcements.queried()
                    // A capability change during SQLite may turn the only result into a hidden
                    // row. Re-query against the current peer's flags, never announce that result.
                    if (query.revision != negotiationRevision || query.energy != energyAllowed() || query.wake != wakeAllowed()) {
                        announcements.changed()
                        return@synchronized false
                    }
                    val hasRecords = pending.getOrNull()?.isNotEmpty() == true
                    if (hasRecords && announcements.active(SystemClock.elapsedRealtime())) {
                        announcements.changed()
                        false
                    } else hasRecords
                }
                if (shouldSignal) signal(c, epoch, automatic = true, expectedNegotiation = query)
                synchronized(this@HealthWatchSync) {
                    if (generation != epoch || timer !== coroutineContext.job) return@launch
                    if (!announcements.pending) { timer = null; return@launch }
                }
                delay(600L)
            }
        }
    }

    // Valid progress is noted before leaving a page, not only on data-bearing reads. An EOF
    // following a late durable commit must trigger one new notification instead of losing it.
    private fun pullProgress() = announcements.progress(SystemClock.elapsedRealtime())
    private fun pullFinished(c: Context) {
        announcements.endPull()
        if (announcements.pending) {
            timer?.cancel()
            timer = null
            scheduleAnnouncement(c.applicationContext)
        }
    }

    fun syncNow(context: Context) {
        val epoch = synchronized(this) {
            timer?.cancel()
            timer = null
            announcements.clearPending()
            generation
        }
        val app = context.applicationContext
        scope.launch { signal(app, epoch) }
    }

    private fun signal(c: Context, epoch: Long, automatic: Boolean = false, expectedNegotiation: QueueFilter? = null) {
        val callback = synchronized(this) {
            if (epoch != generation || !allowed(c, peer)) return
            if (automatic && ((expectedNegotiation != null && (expectedNegotiation.revision != negotiationRevision || expectedNegotiation.energy != energyAllowed())) ||
                    announcements.active(SystemClock.elapsedRealtime()))) {
                announcements.changed()
                scheduleAnnouncement(c)
                return
            }
            announce
        }
        callback?.invoke()
    }

    private data class QueueFilter(val sleep: Boolean, val observation: Boolean, val temperature: Boolean, val energy: Boolean, val wake: Boolean, val skip: Set<String>, val revision: Long)
    // The GATT worker is serial. Never hold the session monitor while SQLite is busy.
    private fun rewind(c: Context, p: String, raw: Boolean, expected: Long? = null): Boolean {
        val (epoch, query) = synchronized(this) {
            if (!allowed(c, p) || (expected != null && generation != expected)) return false
            clearBatch()
            generation to QueueFilter(includeSleepV2 == true, observationAllowed(), temperatureAllowed(), energyAllowed(), wakeAllowed(), rejected.toSet(), negotiationRevision)
        }
        val export = raw && isRawExportEnabled(c)
        val rows = runBlocking { HealthRecordStore(c).pending(64, export, query.skip,
            includeSleepV2 = query.sleep, includeSleepObservation = query.observation,
            includeNightTemperature = query.temperature, includeEnergyContext = query.energy, includeWakeEvidence = query.wake) }
        synchronized(this) {
            if (epoch != generation || query.revision != negotiationRevision ||
                query.energy != energyAllowed() || query.wake != wakeAllowed() || !allowed(c, p)) return false
            includeRaw = export && isRawExportEnabled(c)
            val shareable = rows.filterNot { (!temperatureAllowed() && it.kind == HealthWire.OVERNIGHT_TEMPERATURE) ||
                (!observationAllowed() && it.kind == HealthWire.SLEEP_OBSERVATION_V1) ||
                (!wakeAllowed() && it.kind == HealthWire.SLEEP_END_OBSERVED_V1) ||
                (!energyAllowed() && it.kind in HealthWire.energyKinds) }
            val permitted = if (includeRaw) shareable else shareable.filterNot { it.kind == "ppg" }
            batch = if (nightStats) permitted else permitted.map(HealthWire::legacySleep)
            started = true
        }
        return true
    }

    internal data class PreparedRead internal constructor(
        val packet: ByteArray,
        val peer: String,
        val token: Long,
        val revision: Long,
        val offset: Int,
        val position: Int,
        val length: Int,
        val key: String?,
        val raw: Boolean,
        val observation: Boolean,
        val temperature: Boolean,
        val energy: Boolean = false,
        val wake: Boolean = false,
    )

    /** Prepare bytes without advancing the delivered cursor, and never send from outside the
     * authorization monitor. The GATT worker calls sendPreparedRead after this returns. */
    @Synchronized internal fun prepareRead(c:Context,p:String,mtu:Int?,offset:Int=0,expectedActivity:Long?=null):PreparedRead? {
        if(!allowedActivity(c,p,expectedActivity) || !started) return null
        val first = batch.firstOrNull() ?: return PreparedRead(byteArrayOf(0), p, healthActivityEpoch,
            ++readRevision, offset, 0, 0, null, false, false, false)
        val rawAllowed = isRawExportEnabled(c)
        val sleepAllowed = includeSleepV2 == true
        fun recordAllowed(r: HealthRecord) =
            (r.kind != HealthWire.OVERNIGHT_TEMPERATURE || temperatureAllowed()) &&
                (r.kind != "ppg" || rawAllowed) && (r.kind !in HealthWire.sleepKinds || sleepAllowed) &&
                (r.kind != HealthWire.SLEEP_OBSERVATION_V1 || observationAllowed()) &&
                (r.kind != HealthWire.SLEEP_END_OBSERVED_V1 || wakeAllowed()) &&
                (r.kind !in HealthWire.energyKinds || energyAllowed())
        if (!recordAllowed(first)) return null
        val b = bytes ?: run {
            val isWaveform = first.kind == "ecg" || first.kind == "ppg"
            val slice = if (!batchRecords || isWaveform) {
                listOf(first)
            } else {
                val packed = mutableListOf<HealthRecord>()
                var estimatedBytes = "{\"records\":[],\"type\":\"records\",\"v\":1}".length
                for (candidate in batch) {
                    if (packed.size >= HealthWire.MAX_BATCH_RECORDS) break
                    if (candidate.kind == "ecg" || candidate.kind == "ppg") break
                    if (!recordAllowed(candidate)) break
                    val encodedSize = HealthWire.encodeRecord(candidate).toByteArray().size
                    val overhead = if (packed.isEmpty()) 0 else 1
                    if (packed.isNotEmpty() && estimatedBytes + overhead + encodedSize > HealthWire.MAX_BATCH_BYTES) break
                    packed.add(candidate)
                    estimatedBytes += overhead + encodedSize
                }
                packed
            }
            currentEnvelopeIds = slice.map { it.id }
            currentEnvelopeCount = slice.size
            HealthWire.records(slice).also {
                require(it.size <= HealthWire.MAX_BYTES)
                bytes = it
                envelopeProgressKey = java.security.MessageDigest.getInstance("SHA-256").digest(it)
                    .joinToString("") { value -> "%02x".format(value) }
            }
        }
        val envelope = batch.take(currentEnvelopeCount)
        if (!envelope.all(::recordAllowed)) return null
        // Prepare the next offset but commit it only if sendResponse accepted the success.
        // Read Blob is a continuation of the same previously delivered frame.
        val reported = streamMtu
        val capacity = minOf(mtu ?: reported ?: 23, reported ?: 517).coerceIn(23,517)
        val position = if (reported != null && offset == 0 && pos + lastLength < b.size) pos + lastLength else pos
        val maxChunk = if (reported != null && largeFrames) 500 else 176
        val n = if (offset != 0) lastLength else minOf(capacity-7,maxChunk,b.size-position)
        if (n <= 0) return null
        val frame = byteArrayOf(1,(position and 255).toByte(),(position shr 8).toByte(),(b.size and 255).toByte(),(b.size shr 8).toByte()) + b.copyOfRange(position,position+n)
        return PreparedRead(frame, p, healthActivityEpoch, ++readRevision, offset, position, n,
            envelopeProgressKey, first.kind == "ppg",
            envelope.any { it.kind == HealthWire.SLEEP_OBSERVATION_V1 },
            envelope.any { it.kind == HealthWire.OVERNIGHT_TEMPERATURE },
            envelope.any { it.kind in HealthWire.energyKinds },
            envelope.any { it.kind == HealthWire.SLEEP_END_OBSERVED_V1 })
    }

    private fun preparedCurrent(c: Context, p: String, token: Long?, frame: PreparedRead?, offset: Int): Boolean =
        token != null && frame != null && frame.token == token && frame.peer == p && frame.offset == offset &&
            frame.revision == readRevision && allowedActivity(c, p, token) &&
            (!frame.raw || isRawExportEnabled(c)) && (!frame.observation || observationAllowed()) &&
            (!frame.temperature || temperatureAllowed()) && (!frame.energy || energyAllowed()) && (!frame.wake || wakeAllowed())

    private fun delivered(c: Context, frame: PreparedRead): Boolean {
        if (frame.key == null) {
            if (frame.offset == 0) pullFinished(c)
            return false
        }
        if (frame.offset !in 0 until frame.packet.size) return false
        pos = frame.position
        lastLength = frame.length
        val start = frame.position + maxOf(0, frame.offset - 5)
        val progressed = envelopeProgress.delivered(frame.key, start, frame.position + frame.length)
        if (progressed) pullProgress()
        return progressed
    }

    /** The actual ATT send is linearized with revoke, raw off and owner change; no SQL or
     * blocking wait may occur in either callback. Bond is freshly queried at this send point.
     * OS encryption/bond enforcement still applies to transmission after this Binder call. */
    @Synchronized internal fun sendPreparedRead(c: Context, p: String, token: Long?, frame: PreparedRead?, offset: Int,
                                                bonded: () -> Boolean, send: (Int, ByteArray?) -> Boolean,
                                                onProgress: () -> Unit, onEof: () -> Unit): Boolean {
        val isBonded = bonded()
        val valid = preparedCurrent(c, p, token, frame, offset)
        val status = when {
            !isBonded -> BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
            !valid || frame == null -> BluetoothGatt.GATT_FAILURE
            offset !in 0..frame.packet.size -> BluetoothGatt.GATT_INVALID_OFFSET
            else -> BluetoothGatt.GATT_SUCCESS
        }
        val data = if (status == BluetoothGatt.GATT_SUCCESS) frame?.packet?.let { it.copyOfRange(offset, it.size) } else null
        if (!send(status, data) || status != BluetoothGatt.GATT_SUCCESS || frame == null) return false
        if (delivered(c, frame)) onProgress()
        else if (frame.key == null && offset == 0) onEof()
        return true
    }

    // Synchronous test/legacy internal helper; real GATT must use prepareRead + sendPreparedRead.
    @Synchronized internal fun read(c:Context,p:String,mtu:Int?,offset:Int=0,expectedActivity:Long?=null):ByteArray? {
        val frame = prepareRead(c, p, mtu, offset, expectedActivity) ?: return null
        if (offset in 0..frame.packet.size) delivered(c, frame)
        return frame.packet
    }

    private data class Ack<T>(val payload: T, val generation: Long, val activity: Long, val complete: Boolean, val temperature: Boolean,
        val energy: Boolean, val negotiation: Long, val energyOptIn: Boolean, val wake: Boolean, val wakeOptIn: Boolean)
    @Synchronized private fun ackCurrent(c: Context, p: String, ack: Ack<*>): Boolean =
        ack.generation == generation && allowedActivity(c, p, ack.activity) &&
            (!ack.temperature || temperatureAllowed()) &&
            (!(ack.wake || ack.wakeOptIn && !ack.complete) || ack.negotiation == negotiationRevision && wakeAllowed()) &&
            (!(ack.energy || ack.energyOptIn && !ack.complete) ||
                ack.negotiation == negotiationRevision && energyAllowed())

    /** Status and genuine progress are deliberately separate. A replay can be successful without
     * granting a wake lease; the final send checks the original activity token once more. */
    @Synchronized internal fun sendControlResponse(c: Context, p: String, token: Long?, outcome: HealthControlOutcome,
                                                    preflight: Boolean, bonded: () -> Boolean,
                                                    send: (Int) -> Boolean, onProgress: () -> Unit): Boolean {
        val isBonded = bonded()
        val accepted = isBonded && token != null && outcome.accepted && allowedActivity(c, p, token)
        val status = when {
            accepted -> BluetoothGatt.GATT_SUCCESS
            preflight && isBonded && preflightDenied(c, p) -> 0x08
            else -> 0x0e
        }
        if (!send(status) || !accepted) return false
        if (outcome.progress) onProgress()
        return true
    }

    /** Protected ATT writes are <=17 bytes even on the default MTU. Runs on the dedicated GATT worker. */
    internal fun control(c:Context,p:String,b:ByteArray,expectedActivity:Long?=null):Boolean =
        controlForResponse(c, p, b, expectedActivity).accepted

    internal fun controlForResponse(c:Context,p:String,b:ByteArray,expectedActivity:Long?=null):HealthControlOutcome {
        val rejectedResult = HealthControlOutcome.REJECTED
        val replay = HealthControlOutcome.REPLAY
        val progress = HealthControlOutcome.PROGRESS
        // Optional v1 capability-replay extension. Existing rewinds and ACKs
        // are unchanged; old watches reject this opcode and old phones never send it.
        if (b.size == 17 && b[0] == 8.toByte()) {
            val request = ByteBuffer.wrap(b, 1, 16)
            return replayWatchCapabilities(c, p, UUID(request.long, request.long), expectedActivity)
        }
        if ((b.size == 2 || b.size == 4 || b.size == 5) && b[0] == 3.toByte()) {
            val flags = b[1].toInt() and 0xff
            if (b.size == 5 && (b[4] != 1.toByte() || (flags and 0x32) != 0x32)) return rejectedResult
            if (b.size == 2 && flags > 3) return rejectedResult
            if (flags and 16 != 0 && flags and 2 == 0) return rejectedResult
            if (flags and 0xe0 != 0 && (b.size < 4 || (flags and 0x12) != 0x12)) return rejectedResult
            val hint = if (b.size >= 4) (b[2].toInt() and 255) or ((b[3].toInt() and 255) shl 8) else null
            if (hint != null && hint !in 23..517) return rejectedResult
            val epoch = synchronized(this) {
                if (!allowedActivity(c,p,expectedActivity)) return rejectedResult
                val sleep = flags and 2 != 0
                val stats = flags and 16 != 0
                val observation = flags and 0x20 != 0
                val wake = b.size == 5
                val temperature = b.size >= 4 && flags and 0x12 == 0x12 && flags and 0x40 != 0
                val energy = flags and 0x80 != 0
                val consent = HealthBackground.consentRevision.value
                if (wakeEvidenceNegotiated != wake || wakeConsentRevision != consent || includeSleepV2 != sleep || nightStats != stats || includeSleepObservation != observation ||
                    temperatureNegotiated != temperature || temperatureConsentRevision != consent ||
                    energyNegotiated != energy || energyConsentRevision != consent)
                    negotiationRevision++
                wakeEvidenceNegotiated = wake
                wakeConsentRevision = consent
                energyNegotiated = energy
                energyConsentRevision = consent
                temperatureNegotiated = temperature
                temperatureConsentRevision = consent
                includeSleepV2 = sleep
                nightStats = stats
                includeSleepObservation = observation
                largeFrames = b.size >= 4 && (flags and 4 != 0)
                batchRecords = b.size >= 4 && (flags and 8 != 0)
                streamMtu = hint
                generation
            }
            val accepted = rewind(c, p, flags and 1 != 0, epoch)
            if (accepted) requestPassiveFlush(c, p, epoch) // only the external authenticated start
            // Cursor reset/rewind is not new bytes. The first genuinely delivered frame owns the lease.
            return if (accepted) replay else rejectedResult
        }
        // Batch ACK (opcode 0x07 + first 16 bytes of SHA-256 of envelope bytes) for multi-record envelopes.
        if (b.size == 17 && b[0] == 7.toByte()) {
            val proof = b.copyOfRange(1, 17)
            val proofHex = proof.joinToString("") { "%02x".format(it) }
            val batchCommit = synchronized(this) {
                if (!allowedActivity(c,p,expectedActivity)) return rejectedResult
                val data = bytes
                val expectedIds = currentEnvelopeIds
                val count = currentEnvelopeCount
                val completed = batchRecords && data != null && count > 1 && pos + lastLength == data.size &&
                    batch.size >= count && batch.take(count).map { it.id } == expectedIds &&
                    java.security.MessageDigest.isEqual(
                        java.security.MessageDigest.getInstance("SHA-256").digest(data).copyOf(16), proof)
                Ack(expectedIds, generation, healthActivityEpoch, completed,
                    batch.take(count).any { it.kind == HealthWire.OVERNIGHT_TEMPERATURE },
                    batch.take(count).any { it.kind in HealthWire.energyKinds }, negotiationRevision, energyAllowed(),
                    batch.take(count).any { it.kind == HealthWire.SLEEP_END_OBSERVED_V1 }, wakeAllowed())
            }
            val store = HealthRecordStore(c)
            if (!batchCommit.complete) return if (runBlocking { store.lastAcknowledgedBatch(p, batchCommit.energyOptIn, batchCommit.wakeOptIn) == proofHex } &&
                ackCurrent(c, p, batchCommit)) replay else rejectedResult
            if (!runBlocking { store.acknowledgePeerBatch(p, batchCommit.payload, proofHex, batchCommit.temperature, batchCommit.energy, batchCommit.wake) { ackCurrent(c, p, batchCommit) } })
                return rejectedResult
            val raw = synchronized(this) {
                if (!ackCurrent(c, p, batchCommit) || currentEnvelopeIds != batchCommit.payload) return rejectedResult
                synced(c)
                batch = batch.drop(batchCommit.payload.size)
                currentEnvelopeIds = emptyList()
                currentEnvelopeCount = 0
                lastLength = 0
                pos = 0
                bytes = null
                envelopeProgressKey = null
                envelopeProgress.clear()
                readRevision++
                pullProgress()
                if (batch.isNotEmpty()) return progress
                includeRaw
            }
            return if (rewind(c, p, raw, batchCommit.generation)) progress else rejectedResult
        }
        // Declining a fully delivered malformed/conflicting envelope never deletes or ACKs it.
        if (b.size == 17 && b[0] == 6.toByte()) {
            val (raw, epoch) = synchronized(this) {
                if (!allowedActivity(c,p,expectedActivity) || streamMtu == null || currentEnvelopeCount != 1) return rejectedResult
                val data = bytes ?: return rejectedResult
                if (pos + lastLength != data.size) return rejectedResult
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(data).copyOf(16)
                if (!java.security.MessageDigest.isEqual(digest,b.copyOfRange(1,17))) return rejectedResult
                if (!rejected.add(batch.first().id)) return rejectedResult
                envelopeProgress.clear()
                pullProgress()
                includeRaw to generation
            }
            return if (rewind(c,p,raw,epoch)) progress else rejectedResult
        }
        if (b.size == 17 && b[0] == 4.toByte())
            return confirm(c.applicationContext, p, b.copyOfRange(1, 17), expectedActivity)
        val commit=synchronized(this){
            if (!allowedActivity(c,p,expectedActivity)) return rejectedResult
            if (b.contentEquals(byteArrayOf(5))) return replay // non-sensitive preflight, not new data
            if (b.size==3 && b[0]==1.toByte()) {
                val next=(b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8)
                if (streamMtu != null || (next != 0 && (lastLength == 0 || next != pos+lastLength || next >= (bytes?.size ?: 0)))) return rejectedResult
                pos=next; lastLength=0; readRevision++; return replay // only the delivered bytes count
            }
            if (b.size!=17 || b[0]!=2.toByte()) return rejectedResult
            val u=ByteBuffer.wrap(b,1,16)
            val id=UUID(u.long,u.long).toString()
            val completed=currentEnvelopeCount==1 && batch.firstOrNull()?.id==id && bytes!=null && pos+lastLength==bytes!!.size
            Ack(id, generation, healthActivityEpoch, completed, batch.firstOrNull()?.kind == HealthWire.OVERNIGHT_TEMPERATURE,
                batch.firstOrNull()?.kind in HealthWire.energyKinds, negotiationRevision, energyAllowed(),
                batch.firstOrNull()?.kind == HealthWire.SLEEP_END_OBSERVED_V1, wakeAllowed())
        }
        val store=HealthRecordStore(c)
        if (!commit.complete) return if (runBlocking { store.lastAcknowledged(p, commit.energyOptIn, commit.wakeOptIn)==commit.payload } &&
            ackCurrent(c, p, commit)) replay else rejectedResult
        if (!runBlocking { store.acknowledgePeer(p,commit.payload,commit.temperature, commit.energy, commit.wake) { ackCurrent(c, p, commit) } }) return rejectedResult
        val raw = synchronized(this) {
            if (!ackCurrent(c, p, commit) || batch.firstOrNull()?.id != commit.payload) return rejectedResult
            synced(c)
            batch = batch.drop(1)
            currentEnvelopeIds = emptyList()
            currentEnvelopeCount = 0
            lastLength = 0
            pos = 0
            bytes = null
            envelopeProgressKey = null
            envelopeProgress.clear()
            readRevision++
            pullProgress()
            if (batch.isNotEmpty()) return progress
            includeRaw
        }
        // Continue across page boundaries and pick up records committed during the pull.
        return if (rewind(c, p, raw, commit.generation)) progress else rejectedResult
    }

    private fun confirm(c: Context, p: String, proof: ByteArray, expectedActivity: Long?): HealthControlOutcome {
        val (request, epoch) = synchronized(this) {
            if (!allowedActivity(c, p, expectedActivity)) return HealthControlOutcome.REJECTED
            val (r, digest, expiry) = staged ?: return HealthControlOutcome.REJECTED
            val now = SystemClock.elapsedRealtime()
            if (now >= expiry || !java.security.MessageDigest.isEqual(digest, proof)) return HealthControlOutcome.REJECTED
            val history = prefs(c).getString("recent", "").orEmpty().split(',').filter { it.isNotEmpty() }
            if (r.id in history) return if (requests.value?.id == r.id && deadline > now) HealthControlOutcome.REPLAY else HealthControlOutcome.REJECTED
            val pending = requests.value
            if (applying != null || (pending != null && deadline > now &&
                (pending.measurement == null || r.measurement == null))) return HealthControlOutcome.REJECTED
            if (!prefs(c).edit().putString("recent", (history.takeLast(63) + r.id).joinToString(",")).commit()) return HealthControlOutcome.REJECTED
            deadline = now + 60_000L
            staged = null
            synced(c)
            requests.value = r.takeIf { it.measurement != null }
            if (r.measurement == null) applying = r.id
            r to generation
        }
        // A successful write means the watch accepted the request, not that the
        // screen opened or a sensor started. Do not block the GATT response on UI.
        scope.launch(Dispatchers.Main.immediate) {
            val current = synchronized(this@HealthWatchSync) {
                generation == epoch && allowed(c, p) && SystemClock.elapsedRealtime() < deadline &&
                    (if (request.measurement != null) requests.value?.id == request.id else applying == request.id)
            }
            if (!current) return@launch
            runCatching { c.getSystemService(Vibrator::class.java)
                .vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE)) }
            val measure = request.measurement
            if (measure != null) {
                if (measure != "breathing") {
                    // Warm up Samsung service discovery concurrently while waking the screen.
                    scope.launch(Dispatchers.IO) {
                        runCatching { com.gw7.netbridge.health.ipc.HealthPlatformClient(c).capabilities() }
                    }
                }
                openMeasurement(c, measure)
            } else {
                applyRequest(c, p, request)
            }
            delay(60_000L)
            requests.compareAndSet(request, null)
        }
        return HealthControlOutcome.PROGRESS
    }

    // HealthBackground serializes configuration. Recheck consent *after* waiting
    // for that mutex so an older phone request cannot undo a local opt-out.
    internal class RemoteChange(val previous: HealthSettings, val valid: () -> Boolean) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<RemoteChange>
    }

    private suspend fun applyRequest(c: Context, p: String, r: HealthRemoteRequest) {
        val applied = runCatching {
            val store = HealthRecordStore(c)
            val current = store.settings()
            val change = RemoteChange(current) {
                synchronized(this) { applying == r.id && allowed(c, p) && SystemClock.elapsedRealtime() < deadline }
            }
            if (!current.enabled || !change.valid()) return@runCatching false
            withContext(change) {
                when {
                    r.profile != null -> store.saveProfile(r.profile)
                    r.settings != null -> {
                        HealthBackground.configure(c, r.settings.withWatchConsent(current))
                        true
                    }
                    else -> false
                }
            }
        }.getOrDefault(false)
        synchronized(this) {
            if (applying != r.id) return
            applying = null
            if (!applied && allowed(c, p) && SystemClock.elapsedRealtime() < deadline) requests.value = r
        }
    }

    private const val REMOTE_NOTIFICATION_ID = 0x4c48006
    private const val REMOTE_CHANNEL_ID = "loxis_health_remote"

    fun dismissRemoteNotification(c: Context) {
        runCatching { c.getSystemService(NotificationManager::class.java)?.cancel(REMOTE_NOTIFICATION_ID) }
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("MissingPermission", "WakelockTimeout")
    private fun openMeasurement(c: Context, kind: String) {
        // A short, bounded screen wake for the review UI, never a sensor wake.
        runCatching {
            val power = c.getSystemService(PowerManager::class.java)
            if (!power.isInteractive)
                power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "Loxis:HealthReview").acquire(5_000L)
        }
        val intent = Intent(c, MeasurementActivity::class.java)
            .putExtra(MeasurementActivity.EXTRA_REMOTE_MEASURE, kind)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        // Post the high-priority fullScreenIntent FIRST (matching FindDeviceController):
        // on Wear OS 5/6 (Android 14-16), CATEGORY_ALARM + bypassDnd allows immediate
        // full-screen launch even when background activity starts are throttled.
        runCatching {
            val manager = c.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(REMOTE_CHANNEL_ID, "Watch measurements", NotificationManager.IMPORTANCE_HIGH).apply {
                setBypassDnd(true)
                enableVibration(true)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
            val pending = PendingIntent.getActivity(c, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(REMOTE_NOTIFICATION_ID, Notification.Builder(c, REMOTE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Loxis Health")
                .setContentText(c.getString(R.string.health_feature_measurement_requested))
                .setCategory(Notification.CATEGORY_ALARM)
                .setPriority(Notification.PRIORITY_HIGH)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(pending)
                .setFullScreenIntent(pending, true)
                .setAutoCancel(true)
                .setTimeoutAfter(60_000L)
                .build())
        }.onFailure { android.util.Log.w("HealthWatchSync", "Failed to post remote measurement notification", it) }
        runCatching { c.startActivity(intent) }
            .onFailure { android.util.Log.w("HealthWatchSync", "startActivity suppressed for remote measurement", it) }
        // Even when the OS declines both presentation paths, leave the
        // confirmed request available for local review until its deadline.
    }
    @Synchronized internal fun remote(c:Context,owner:Any,p:String,b:ByteArray):Boolean = runCatching {
        require(link===owner && allowed(c,p) && b.size in 4..123)
        val flags=b[0].toInt() and 255;require(flags in 0..3)
        val at=(b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8)
        if(flags and 1!=0) { require(at==0);partial=ByteArray(0) }
        require(at==partial.size && at+b.size-3<=1024);partial+=b.copyOfRange(3,b.size)
        if(flags and 2!=0) {
            val r=HealthWire.remote(partial)
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(partial).copyOf(16)
            staged=Triple(r,digest,SystemClock.elapsedRealtime()+60000);partial=ByteArray(0)
        }
        true
    }.getOrElse { partial=ByteArray(0);false }
    @Synchronized fun take(id:String):HealthRemoteRequest? {
        val value=requests.value ?: return null
        if(value.id!=id) return null
        requests.value=null
        return value.takeIf { SystemClock.elapsedRealtime()<deadline }
    }
}
