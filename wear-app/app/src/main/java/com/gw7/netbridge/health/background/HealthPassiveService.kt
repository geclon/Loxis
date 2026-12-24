package com.gw7.netbridge.health.background

import android.os.SystemClock
import android.provider.Settings
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.*
import com.gw7.netbridge.health.sync.HealthRecord
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

internal data class PassivePoint(val id: String,val kind: String,val start: Long,val end: Long,
    val value: Double,val daily: Boolean=false,val day: String="",
    val dailyTotal: Double? = if (daily && kind == "steps") value else null)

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
        val bootSeq=Settings.Global.getInt(contentResolver,Settings.Global.BOOT_COUNT,0)
        val zone=ZoneId.systemDefault()
        val out=mutableListOf<PassivePoint>()
        fun <T:Number> add(type: DeltaDataType<T,IntervalDataPoint<T>>,kind:String,daily:Boolean) {
            for(p in dataPoints.getData(type)) {
                val a=p.startDurationFromBoot.toMillis(); val b=p.endDurationFromBoot.toMillis()
                if(b<0 || b<a) continue
                val t=boot+b
                val day=if(daily || kind == "steps") Instant.ofEpochMilli(t).atZone(zone).toLocalDate().toString() else ""
                out.add(PassivePoint(stableId("$bootSeq/$kind/$daily/$a/$b"),kind,
                    boot+a,t,p.value.toDouble(),daily,day))
            }
        }
        if(HealthBackground.activityGranted(this)) {
            add(DataType.STEPS,"steps",false); add(DataType.STEPS_DAILY,"steps",true)
            add(DataType.DISTANCE,"distance",false); add(DataType.DISTANCE_DAILY,"distance",true)
            add(DataType.FLOORS,"floors",false); add(DataType.FLOORS_DAILY,"floors",true)
            add(DataType.CALORIES,"calories",false); add(DataType.CALORIES_DAILY,"calories",true)
        }
        store.ingest(out,now)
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
    override fun onPermissionLost() { stopService(android.content.Intent(this,OvernightService::class.java)) }

    private fun callback(block:suspend ()->Unit) {
        try { runBlocking(Dispatchers.IO) { block() } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { /* unavailable storage or capacity: no logs and no partial commits */ }
    }
}
