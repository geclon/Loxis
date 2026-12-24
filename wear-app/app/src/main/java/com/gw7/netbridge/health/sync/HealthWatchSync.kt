package com.gw7.netbridge.health.sync

import android.content.Context
import android.os.SystemClock
import com.gw7.netbridge.health.background.HealthRecordStore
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
            val last=prefs(c).getLong("lastElapsed",-1)
            val saved=prefs(c).edit().clear().putLong("lastElapsed",last).commit()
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
    private fun reset() { generation++;timer?.cancel();timer=null;clearBatch();requests.value=null;partial=ByteArray(0);staged=null }
    private fun clearBatch(){batch=emptyList();bytes=null;pos=0;started=false}
    private fun allowed(c:Context,p:String?):Boolean {
        val pin = prefs(c).getString("peer", null) ?: return false
        if (pin == peer && peer == p) return true
        return matches(pin,peer,p,soleBond(c))
    }
    @Synchronized internal fun preflightDenied(c: Context, p: String) =
        !isEnabled(c) && peer != null && (peer == p || soleBond(c) == peer)

    @Synchronized fun recordsAvailable(context:Context) {
        val c=context.applicationContext
        if(timer?.isActive==true || !allowed(c,peer)) return
        val epoch=generation
        timer=scope.launch {
            // No faster announcements if wall time changes, the process restarts, or consent is toggled.
            val last=prefs(c).getLong("lastElapsed",-1);val now=SystemClock.elapsedRealtime()
            val elapsed=if(last<0) 120000L else (now-last).coerceIn(0,120000)
            delay(maxOf(1500,120000-elapsed))
            val rows=runCatching {
                val store=HealthRecordStore(c)
                val core=store.pending(16,false)
                if(!isRawExportEnabled(c)) core else (core.take(12)+store.pending(16,true).filter {it.kind=="ppg"}.take(4)+core.drop(12)).distinctBy {it.id}
            }.getOrDefault(emptyList())
            val signal=synchronized(this@HealthWatchSync) {
                if(epoch!=generation || !allowed(c,peer)) return@launch
                val selected=rows.filter { it.kind!="ppg" || isRawExportEnabled(c) }.take(16)
                if(selected.isEmpty()) { clearBatch();return@launch }
                if(batch.isEmpty()) { batch=selected;bytes=null;pos=0;started=false }
                if(!prefs(c).edit().putLong("lastElapsed",SystemClock.elapsedRealtime()).commit()) { clearBatch();return@launch }
                announce
            }
            signal?.invoke()
            synchronized(this@HealthWatchSync){ if(epoch==generation){ timer=null; recordsAvailable(c) } }
        }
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
        val commit=synchronized(this){
            if(!allowed(c,p)) return false
            if(b.contentEquals(byteArrayOf(5))) return true // Non-sensitive preflight; OS required encryption for this write.
            if(b.size==17 && b[0]==4.toByte()) {
                val (r,digest,expiry)=staged ?: return false
                val now=SystemClock.elapsedRealtime()
                if(now>=expiry || !java.security.MessageDigest.isEqual(digest,b.copyOfRange(1,17))) return false
                val history=prefs(c).getString("recent","").orEmpty().split(',').filter {it.isNotEmpty()}
                if(r.id in history) return requests.value?.id==r.id && deadline>now
                if(requests.value!=null && deadline>now) return false
                if(!prefs(c).edit().putString("recent",(history.takeLast(63)+r.id).joinToString(",")).commit()) return false
                deadline=now+60000;requests.value=r;staged=null; synced(c)
                scope.launch {delay(60000);synchronized(this@HealthWatchSync) { if(requests.value?.id==r.id) requests.value=null } }
                return true
            }
            if(b.size==2 && b[0]==3.toByte() && b[1] in 0..1) {
                if(b[1]==0.toByte()) batch=batch.filterNot {it.kind=="ppg"}
                bytes=null;pos=0;started=true;return true
            }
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
        synchronized(this){if(generation==commit.second && batch.firstOrNull()?.id==commit.first){synced(c);batch=batch.drop(1);pos=0;bytes=null}}
        return true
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
