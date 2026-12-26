package com.gw7.netbridge.health.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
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
    private var batch = listOf<HealthRecord>()
    private var bytes: ByteArray? = null
    private var started = false
    private var includeRaw = false
    // Unknown until this pinned central's first protected rewind. Announce once so it can negotiate.
    private var includeSleepV2: Boolean? = null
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
        if(!enabled && batch.any { it.kind=="ppg" }) clearBatch()
        recordsAvailable(c)
    }
    val candidatePeerId:String? get()=synchronized(this){peer}
    @Synchronized fun setEnabled(c:Context,enabled:Boolean,expectedPeerId:String?=null):Boolean {
        if(enabled) {
            val id=peer?.takeIf { it==expectedPeerId } ?: return false
            val edit=prefs(c).edit()
            if(prefs(c).getString("peer",null)!=id) edit.remove("raw").remove("recent")
            if(!edit.putString("peer",soleBond(c) ?: id).commit()) return false
            recordsAvailable(c)
        } else {
            val saved=prefs(c).edit().clear().commit()
            reset();return saved
        }
        return true
    }
    private const val PASSIVE_FLUSH_THROTTLE_MS = 15_000L
    private var lastPassiveFlushElapsed = 0L

    private fun requestPassiveFlush(c: Context) {
        val app = c.applicationContext
        val now = SystemClock.elapsedRealtime()
        val shouldFlush = synchronized(this) {
            if (!isEnabled(app) || (lastPassiveFlushElapsed != 0L && now - lastPassiveFlushElapsed in 0L until PASSIVE_FLUSH_THROTTLE_MS)) false
            else { lastPassiveFlushElapsed = now; true }
        }
        if (!shouldFlush) return
        scope.launch(Dispatchers.IO) {
            val flushed = runCatching { HealthBackground.flushPassive(app) }.getOrDefault(false)
            if (flushed) recordsAvailable(app)
        }
    }

    @Synchronized internal fun connected(c:Context, owner:Any,p:String,signal:()->Unit) {
        reset(); link=owner; peer=p; announce=signal; recordsAvailable(c); requestPassiveFlush(c)
    }
    @Synchronized internal fun disconnected(owner:Any) {
        if(link !== owner) return
        reset();link=null;peer=null;announce=null
    }
    private fun reset() { generation++;rejected.clear();streamMtu=null;largeFrames=false;batchRecords=false;includeSleepV2=null;timer?.cancel();timer=null;clearBatch();applying=null;requests.value=null;partial=ByteArray(0);staged=null }
    private fun clearBatch(){batch=emptyList();bytes=null;currentEnvelopeIds=emptyList();currentEnvelopeCount=0;pos=0;lastLength=0;started=false}
    private fun allowed(c:Context,p:String?):Boolean {
        val pin = prefs(c).getString("peer", null) ?: return false
        if (pin == peer && peer == p) return true
        return matches(pin,peer,p,soleBond(c))
    }
    @Synchronized internal fun preflightDenied(c: Context, p: String) =
        !isEnabled(c) && peer != null && (peer == p || soleBond(c) == peer)

    // The watch's Sync now button passes the activity. Store commits use app context.
    fun recordsAvailable(context: android.app.Activity) = syncNow(context)

    @Synchronized fun recordsAvailable(context: Context) {
        if (timer?.isActive == true || peer == null || !isEnabled(context)) return
        val c = context.applicationContext
        val epoch = generation
        timer = scope.launch {
            delay(600L)
            // A new commit during the query must be able to schedule another announcement.
            synchronized(this@HealthWatchSync) {
                if (generation != epoch || timer !== coroutineContext.job) return@launch
                timer = null
            }
            val mayRequestSleep = synchronized(this@HealthWatchSync) { includeSleepV2 != false }
            val pending = runCatching { HealthRecordStore(c).pending(1, isRawExportEnabled(c), includeSleepV2 = mayRequestSleep) }
            if (pending.getOrNull()?.isNotEmpty() == true) signal(c, epoch)
        }
    }

    fun syncNow(context: Context) {
        val epoch = synchronized(this) {
            timer?.cancel()
            timer = null
            generation
        }
        val app = context.applicationContext
        scope.launch { signal(app, epoch) }
    }

    private fun signal(c: Context, epoch: Long) {
        val callback = synchronized(this) {
            if (epoch != generation || !allowed(c, peer)) return
            announce
        }
        callback?.invoke()
    }

    // The GATT worker is serial. Never hold the session monitor while SQLite is busy.
    private fun rewind(c: Context, p: String, raw: Boolean, expected: Long? = null): Boolean {
        val epoch = synchronized(this) {
            if (!allowed(c, p) || (expected != null && generation != expected)) return false
            clearBatch()
            generation
        }
        requestPassiveFlush(c)
        val export = raw && isRawExportEnabled(c)
        val skip = synchronized(this) { rejected.toSet() }
        val sleepV2 = synchronized(this) { includeSleepV2 == true }
        val rows = runBlocking { HealthRecordStore(c).pending(64, export, skip, includeSleepV2 = sleepV2) }
        synchronized(this) {
            if (epoch != generation || !allowed(c, p)) return false
            includeRaw = export && isRawExportEnabled(c)
            batch = if (includeRaw) rows else rows.filterNot { it.kind == "ppg" }
            started = true
        }
        return true
    }

    /** Called only by our encrypted health GATT read callback, never by the Feature channel. */
    @Synchronized internal fun read(c:Context,p:String,mtu:Int?,offset:Int=0):ByteArray? {
        if(!allowed(c,p) || !started) return null
        val first=batch.firstOrNull() ?: return byteArrayOf(0)
        val rawAllowed = isRawExportEnabled(c)
        val sleepAllowed = includeSleepV2 == true
        fun recordAllowed(r: HealthRecord) =
            (r.kind != "ppg" || rawAllowed) && (r.kind !in HealthWire.sleepKinds || sleepAllowed)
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
            HealthWire.records(slice).also { require(it.size <= HealthWire.MAX_BYTES); bytes = it }
        }
        // Only a fresh ATT read advances. A Read Blob continuation must see
        // the same frame. Stay below MTU-1 so iOS need not probe for more.
        val reported = streamMtu
        val capacity = minOf(mtu ?: reported ?: 23, reported ?: 517).coerceIn(23,517)
        if (reported != null && offset == 0 && pos + lastLength < b.size) pos += lastLength
        val maxChunk = if (reported != null && largeFrames) 500 else 176
        val n = if (offset != 0) lastLength else minOf(capacity-7,maxChunk,b.size-pos)
        if (n <= 0) return null
        lastLength = n
        return byteArrayOf(1,(pos and 255).toByte(),(pos shr 8).toByte(),(b.size and 255).toByte(),(b.size shr 8).toByte()) + b.copyOfRange(pos,pos+n)
    }
    /** Protected ATT writes are <=17 bytes even on the default MTU. Runs on the dedicated GATT worker. */
    internal fun control(c:Context,p:String,b:ByteArray):Boolean {
        if ((b.size == 2 || b.size == 4) && b[0] == 3.toByte() && b[1].toInt() in 0..(if (b.size == 4) 15 else 3)) {
            val hint = if (b.size == 4) (b[2].toInt() and 255) or ((b[3].toInt() and 255) shl 8) else null
            if (hint != null && hint !in 23..517) return false
            val epoch = synchronized(this) {
                if (!allowed(c,p)) return false
                includeSleepV2 = b[1].toInt() and 2 != 0
                largeFrames = b.size == 4 && (b[1].toInt() and 4 != 0)
                batchRecords = b.size == 4 && (b[1].toInt() and 8 != 0)
                streamMtu = hint
                generation
            }
            return rewind(c, p, b[1].toInt() and 1 != 0, epoch)
        }
        // Batch ACK (opcode 0x07 + first 16 bytes of SHA-256 of envelope bytes) for multi-record envelopes.
        if (b.size == 17 && b[0] == 7.toByte()) {
            val proof = b.copyOfRange(1, 17)
            val proofHex = proof.joinToString("") { "%02x".format(it) }
            val batchCommit = synchronized(this) {
                if (!allowed(c, p) || !batchRecords) return false
                val data = bytes
                val expectedIds = currentEnvelopeIds
                val count = currentEnvelopeCount
                val completed = data != null && count > 1 && pos + lastLength == data.size &&
                    batch.size >= count && batch.take(count).map { it.id } == expectedIds &&
                    java.security.MessageDigest.isEqual(
                        java.security.MessageDigest.getInstance("SHA-256").digest(data).copyOf(16),
                        proof
                    )
                Triple(expectedIds, generation, completed)
            }
            val store = HealthRecordStore(c)
            if (!batchCommit.third) return runBlocking { store.lastAcknowledgedBatch(p) == proofHex }
            runBlocking { store.acknowledgePeerBatch(p, batchCommit.first, proofHex) }
            val raw = synchronized(this) {
                if (generation != batchCommit.second || currentEnvelopeIds != batchCommit.first) return false
                synced(c)
                batch = batch.drop(batchCommit.first.size)
                currentEnvelopeIds = emptyList()
                currentEnvelopeCount = 0
                lastLength = 0
                pos = 0
                bytes = null
                if (batch.isNotEmpty()) return true
                includeRaw
            }
            return rewind(c, p, raw, batchCommit.second)
        }
        // Declining a fully delivered malformed/conflicting envelope never
        // deletes or ACKs it. Defer it until the next authenticated session.
        if (b.size == 17 && b[0] == 6.toByte()) {
            val (raw, epoch) = synchronized(this) {
                if (!allowed(c,p) || streamMtu == null || currentEnvelopeCount != 1) return false
                val data = bytes ?: return false
                if (pos + lastLength != data.size) return false
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(data).copyOf(16)
                if (!java.security.MessageDigest.isEqual(digest,b.copyOfRange(1,17))) return false
                if (!rejected.add(batch.first().id)) return false
                includeRaw to generation
            }
            return rewind(c,p,raw,epoch)
        }
        if (b.size == 17 && b[0] == 4.toByte())
            return confirm(c.applicationContext, p, b.copyOfRange(1, 17))
        val commit=synchronized(this){
            if(!allowed(c,p)) return false
            if(b.contentEquals(byteArrayOf(5))) return true // Non-sensitive preflight; OS required encryption for this write.
            if(b.size==3 && b[0]==1.toByte()) {
                val next=(b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8)
                if (streamMtu != null || (next != 0 && (lastLength == 0 || next != pos+lastLength || next >= (bytes?.size ?: 0)))) return false
                pos=next; lastLength=0; return true
            }
            if(b.size!=17 || b[0]!=2.toByte()) return false
            val u=ByteBuffer.wrap(b,1,16)
            val id=UUID(u.long,u.long).toString()
            val completed=currentEnvelopeCount==1 && batch.firstOrNull()?.id==id && bytes!=null && pos+lastLength==bytes!!.size
            Triple(id,generation,completed)
        }
        val store=HealthRecordStore(c)
        if(!commit.third) return runBlocking {store.lastAcknowledged(p)==commit.first}
        runBlocking { store.acknowledgePeer(p,commit.first) }
        val raw = synchronized(this) {
            if (generation != commit.second || batch.firstOrNull()?.id != commit.first) return false
            synced(c)
            batch = batch.drop(1)
            currentEnvelopeIds = emptyList()
            currentEnvelopeCount = 0
            lastLength = 0
            pos = 0
            bytes = null
            if (batch.isNotEmpty()) return true
            includeRaw
        }
        // Continue across page boundaries and pick up records committed during the pull.
        return rewind(c, p, raw, commit.second)
    }

    private fun confirm(c: Context, p: String, proof: ByteArray): Boolean {
        val (request, epoch) = synchronized(this) {
            if (!allowed(c, p)) return false
            val (r, digest, expiry) = staged ?: return false
            val now = SystemClock.elapsedRealtime()
            if (now >= expiry || !java.security.MessageDigest.isEqual(digest, proof)) return false
            val history = prefs(c).getString("recent", "").orEmpty().split(',').filter { it.isNotEmpty() }
            if (r.id in history) return requests.value?.id == r.id && deadline > now
            val pending = requests.value
            if (applying != null || (pending != null && deadline > now &&
                (pending.measurement == null || r.measurement == null))) return false
            if (!prefs(c).edit().putString("recent", (history.takeLast(63) + r.id).joinToString(",")).commit()) return false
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
        return true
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
                .setContentText("Open the measurement requested on your iPhone")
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
