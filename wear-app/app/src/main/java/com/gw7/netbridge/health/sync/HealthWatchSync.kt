package com.gw7.netbridge.health.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.VibrationEffect
import android.os.Vibrator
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
    private var applying: String? = null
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

    fun lastSync(c: Context) = prefs(c).getLong("lastSync",0)
    private fun synced(c:Context) { prefs(c).edit().putLong("lastSync",System.currentTimeMillis()).apply() }
    fun isEnabled(c: Context) = prefs(c).contains("peer")
    fun isRawExportEnabled(c:Context) = prefs(c).getBoolean("raw",false)
    @Synchronized fun setRawExportEnabled(c:Context,enabled:Boolean) {
        prefs(c).edit().putBoolean("raw",enabled && isEnabled(c)).apply()
        if(!enabled) { batch=batch.filterNot { it.kind=="ppg" }; bytes=null; pos=0 }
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
    @Synchronized internal fun connected(c:Context, owner:Any,p:String,signal:()->Unit) {
        reset(); link=owner; peer=p; announce=signal; recordsAvailable(c)
    }
    @Synchronized internal fun disconnected(owner:Any) {
        if(link !== owner) return
        reset();link=null;peer=null;announce=null
    }
    private fun reset() { generation++;timer?.cancel();timer=null;clearBatch();applying=null;requests.value=null;partial=ByteArray(0);staged=null }
    private fun clearBatch(){batch=emptyList();bytes=null;pos=0;started=false}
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
            delay(3_000L)
            // A new commit during the query must be able to schedule another announcement.
            synchronized(this@HealthWatchSync) {
                if (generation != epoch || timer !== coroutineContext.job) return@launch
                timer = null
            }
            val pending = runCatching { HealthRecordStore(c).pending(1, isRawExportEnabled(c)) }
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
        val export = raw && isRawExportEnabled(c)
        val rows = runBlocking {
            val store = HealthRecordStore(c)
            val rows = store.pending(16, export)
            // Large PPG payloads should not delay a new vital behind an overnight backlog.
            if (export && rows.any { it.kind == "ppg" }) {
                val core = store.pending(16, false)
                (core.take(12) + rows.filter { it.kind == "ppg" } + core.drop(12)).take(16)
            } else rows
        }
        synchronized(this) {
            if (epoch != generation || !allowed(c, p)) return false
            includeRaw = export && isRawExportEnabled(c)
            batch = if (includeRaw) rows else rows.filterNot { it.kind == "ppg" }
            started = true
        }
        return true
    }

    /** Called only by our encrypted health GATT read callback, never by the Feature channel. */
    @Synchronized internal fun read(c:Context,p:String,mtu:Int):ByteArray? {
        if(!allowed(c,p) || !started) return null
        val r=batch.firstOrNull() ?: return byteArrayOf(0)
        if(r.kind=="ppg" && !isRawExportEnabled(c)) return null
        val b=bytes ?: HealthWire.records(r).also { require(it.size<=HealthWire.MAX_BYTES);bytes=it }
        val n=minOf((mtu.coerceIn(23,517)-7).coerceAtMost(176),b.size-pos)
        lastLength=n
        if(n<=0) return null
        return byteArrayOf(1,(pos and 255).toByte(),(pos shr 8).toByte(),(b.size and 255).toByte(),(b.size shr 8).toByte()) + b.copyOfRange(pos,pos+n)
    }
    /** Protected ATT writes are <=17 bytes even on the default MTU. Runs on the dedicated GATT worker. */
    internal fun control(c:Context,p:String,b:ByteArray):Boolean {
        if (b.size == 2 && b[0] == 3.toByte() && b[1] in 0..1)
            return rewind(c, p, b[1] == 1.toByte())
        if (b.size == 17 && b[0] == 4.toByte())
            return confirm(c.applicationContext, p, b.copyOfRange(1, 17))
        val commit=synchronized(this){
            if(!allowed(c,p)) return false
            if(b.contentEquals(byteArrayOf(5))) return true // Non-sensitive preflight; OS required encryption for this write.
            if(b.size==3 && b[0]==1.toByte()) {
                val next=(b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8)
                if(next!=0 && (next!=pos+lastLength || next>=(bytes?.size ?: 0))) return false
                pos=next; return true
            }
            if(b.size!=17 || b[0]!=2.toByte()) return false
            val u=ByteBuffer.wrap(b,1,16)
            val id=UUID(u.long,u.long).toString()
            val completed=batch.firstOrNull()?.id==id && bytes!=null && pos+lastLength==bytes!!.size
            Triple(id,generation,completed)
        }
        val store=HealthRecordStore(c)
        if(!commit.third) return runBlocking {store.lastAcknowledged(p)==commit.first}
        runBlocking { store.acknowledgePeer(p,commit.first) }
        val raw = synchronized(this) {
            if (generation != commit.second || batch.firstOrNull()?.id != commit.first) return false
            synced(c)
            batch = batch.drop(1)
            pos = 0
            bytes = null
            if (batch.isNotEmpty()) return true
            includeRaw
        }
        // Continue across page boundaries and pick up records committed during the pull.
        return rewind(c, p, raw, commit.second)
    }

    private fun confirm(c: Context, p: String, proof: ByteArray): Boolean {
        val request = synchronized(this) {
            if (!allowed(c, p)) return false
            val (r, digest, expiry) = staged ?: return false
            val now = SystemClock.elapsedRealtime()
            if (now >= expiry || !java.security.MessageDigest.isEqual(digest, proof)) return false
            val history = prefs(c).getString("recent", "").orEmpty().split(',').filter { it.isNotEmpty() }
            if (r.id in history) return requests.value?.id == r.id && deadline > now
            if (applying != null || (requests.value != null && deadline > now)) return false
            if (!prefs(c).edit().putString("recent", (history.takeLast(63) + r.id).joinToString(",")).commit()) return false
            deadline = now + 60_000L
            staged = null
            synced(c)
            requests.value = r.takeIf { it.measurement != null }
            if (r.measurement == null) applying = r.id
            r
        }
        runCatching {
            c.getSystemService(Vibrator::class.java)
                .vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
        }
        if (request.measurement != null) openMeasurement(c, request.measurement)
        else scope.launch { applyRequest(c, p, request) }
        scope.launch {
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
                        HealthBackground.configure(c, r.settings.copy(
                            enabled = current.enabled, passive = current.passive,
                            rawPpg = current.rawPpg && r.settings.overnight
                        ))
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

    @android.annotation.SuppressLint("MissingPermission")
    private fun openMeasurement(c: Context, kind: String) {
        val intent = Intent(c, MeasurementActivity::class.java)
            .putExtra("loxis.extra.REMOTE_MEASURE", kind)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching { c.startActivity(intent) }
        // Background starts can be silently suppressed. Keep a tappable, private fallback.
        runCatching {
            val channel = "loxis_health_remote"
            val manager = c.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(channel, "Watch measurements", NotificationManager.IMPORTANCE_HIGH))
            val pending = PendingIntent.getActivity(c, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(0x4c48006, Notification.Builder(c, channel)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Loxis Health")
                .setContentText("Open the measurement requested on your iPhone")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(pending)
                .setFullScreenIntent(pending, true)
                .setAutoCancel(true)
                .setTimeoutAfter(60_000L)
                .build())
        }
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
