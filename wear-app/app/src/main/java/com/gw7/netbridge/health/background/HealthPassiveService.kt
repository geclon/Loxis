package com.gw7.netbridge.health.background

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.*
import com.gw7.netbridge.health.sync.HealthRecord
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking

internal data class PassivePoint(val id: String,val kind: String,val start: Long,val end: Long,
    val value: Double,val daily: Boolean=false,val day: String="",
    val dailyTotal: Double? = if (daily && kind == "steps") value else null,
    val bootSeq: Int = -1)

internal data class HardwareSteps(val at: Long, val bootSeq: Int, val count: Long)

/** A cumulative hardware reading is never today's total; only a difference from a paired anchor is useful. */
internal object StepCounterSnapshot {
    private val gate = Mutex()
    internal fun decode(value: Float, timestampNanos: Long, elapsedNanos: Long, wall: Long, boot: Int): HardwareSteps? {
        if (boot < 0 || !value.isFinite() || value < 0 || value >= 16_777_216f || value != value.toInt().toFloat()) return null
        if (timestampNanos <= 0 || timestampNanos > elapsedNanos || elapsedNanos - timestampNanos > 10_000_000_000L) return null
        return HardwareSteps(wall - (elapsedNanos - timestampNanos) / 1_000_000, boot, value.toLong())
    }

    suspend fun refresh(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!HealthBackground.activityGranted(app) || !gate.tryLock()) return@withContext
        try {
            val store = HealthRecordStore(app)
            if (!store.settings().let { it.enabled && it.passive }) return@withContext
            val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (boot < 0) return@withContext
            val manager = app.getSystemService(SensorManager::class.java) ?: return@withContext
            val sensor = manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return@withContext
            val result = CompletableDeferred<HardwareSteps>()
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                override fun onSensorChanged(event: SensorEvent) {
                    val count = event.values.firstOrNull() ?: return
                    decode(count, event.timestamp, SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis(), boot)?.let(result::complete)
                }
            }
            // Never rely on delivery on the main looper: a passive service callback can be blocking it.
            val thread = HandlerThread("LoxisStepSnapshot").apply { start() }
            val shot = try {
                if (manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(thread.looper)))
                    withTimeoutOrNull(1_500L) { result.await() } else null
            } finally {
                try { manager.unregisterListener(listener) } finally { thread.quitSafely() }
            }
            if (shot != null && HealthBackground.activityGranted(app)) store.ingestHardwareSteps(shot, System.currentTimeMillis())
            Unit
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Permission, hardware or storage unavailable: keep the passive baseline. */ }
        finally { gate.unlock() }
    }
}

/** No even spreading of a single long delta: we don't know at what times the steps occurred. */
internal fun passiveRecords(points: List<PassivePoint>): List<HealthRecord> {
    val unit=mapOf("steps" to "steps","distance" to "meters","floors" to "floors","calories" to "kcal","heartRate" to "bpm")
    // A step interval on either side of a snapshot must never be merged across its cutoff.
    val hasStepSnapshot = points.any { it.kind == "steps" && !it.daily && it.dailyTotal != null }
    return points.filter { (it.value > 0 || it.dailyTotal != null) && it.kind in unit && !it.daily }.groupBy {
        val separate = it.kind == "heartRate" || (it.kind == "steps" && hasStepSnapshot)
        val bin=if (separate || bucket(it.start)!=bucket((it.end-1).coerceAtLeast(it.start))) it.id else bucket(it.start).toString()
        Triple(it.kind, it.day, bin)
    }.values.map { group ->
        val sorted=group.sortedBy { it.id }
        val kind=sorted.first().kind
        val values = buildMap {
            put(unit.getValue(kind), sorted.sumOf { it.value })
            sorted.mapNotNull { it.dailyTotal }.maxOrNull()?.let { put("dailyTotal", it) }
            // The public 1.1.0 CALORIES/CALORIES_DAILY counters include resting expenditure.
            if (kind == "calories") put("includesBmr", 1.0)
        }
        HealthRecord(stableId("batch/"+sorted.joinToString("/") { it.id }),kind,sorted.minOf { it.start },
            sorted.maxOf { it.end },values,
            "wear", if(kind=="calories" || kind=="distance") "estimated" else "measured")
    }
}

/** Health Services calls these on its Binder pool; complete the durable transaction before returning,
 * rather than launching an orphan job which can die after the service is unbound. */
class HealthPassiveService : PassiveListenerService() {
    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) = callback {
        val store=HealthRecordStore(this); val s=store.settings()
        if(!s.enabled || !s.passive) return@callback
        val now=System.currentTimeMillis(); val boot=now-SystemClock.elapsedRealtime()
        val bootSeq=Settings.Global.getInt(contentResolver,Settings.Global.BOOT_COUNT,-1)
        val zone=ZoneId.systemDefault()
        val out=mutableListOf<PassivePoint>()
        fun <T:Number> add(type: DeltaDataType<T,IntervalDataPoint<T>>,kind:String,daily:Boolean) {
            for(p in dataPoints.getData(type)) {
                val a=p.startDurationFromBoot.toMillis(); val b=p.endDurationFromBoot.toMillis()
                if(b<0 || b<a) continue
                val t=boot+b
                val day=if(daily || kind == "steps") Instant.ofEpochMilli(t).atZone(zone).toLocalDate().toString() else ""
                val idKey = if (daily) "$bootSeq/$kind/true/$a/$b/${p.value.toLong()}" else "$bootSeq/$kind/false/$a/$b"
                out.add(PassivePoint(stableId(idKey),kind,
                    boot+a,t,p.value.toDouble(),daily,day,bootSeq=bootSeq))
            }
        }
        if(HealthBackground.activityGranted(this)) {
            add(DataType.STEPS,"steps",false); add(DataType.STEPS_DAILY,"steps",true)
            add(DataType.DISTANCE,"distance",false); add(DataType.DISTANCE_DAILY,"distance",true)
            add(DataType.FLOORS,"floors",false); add(DataType.FLOORS_DAILY,"floors",true)
            add(DataType.CALORIES,"calories",false); add(DataType.CALORIES_DAILY,"calories",true)
        }
        store.ingest(out,now)
        if (out.any { it.daily && it.kind == "steps" }) StepCounterSnapshot.refresh(this)
    }
    override fun onUserActivityInfoReceived(info: UserActivityInfo) = callback {
        if(!HealthBackground.activityGranted(this)) return@callback
        val store=HealthRecordStore(this)
        val state=when(info.userActivityState) {
            UserActivityState.USER_ACTIVITY_ASLEEP -> true
            UserActivityState.USER_ACTIVITY_PASSIVE,UserActivityState.USER_ACTIVITY_EXERCISE -> false
            else -> null
        }
        store.activity(info.stateChangeTime.toEpochMilli(),state,System.currentTimeMillis())
        HealthBackground.updateOvernight(this)
    }
    override fun onPermissionLost() {
        stopService(android.content.Intent(this,OvernightService::class.java))
        callback { HealthRecordStore(this).stepPermissionLost(System.currentTimeMillis()) }
    }

    private fun callback(block:suspend ()->Unit) {
        try { runBlocking(Dispatchers.IO) { block() } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { /* unavailable storage or capacity: no logs and no partial commits */ }
    }
}
