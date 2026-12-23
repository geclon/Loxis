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
    val value: Double,val daily: Boolean=false,val day: String="")

/** No even spreading of a single long delta: we don't know at what times the steps occurred. */
internal fun passiveRecords(points: List<PassivePoint>): List<HealthRecord> {
    val unit=mapOf("steps" to "steps","distance" to "meters","floors" to "floors","calories" to "kcal","heartRate" to "bpm")
    return points.filter { it.value>0 && it.kind in unit && !it.daily }.groupBy {
        val bin=if (it.kind=="heartRate" || bucket(it.start)!=bucket((it.end-1).coerceAtLeast(it.start))) it.id else bucket(it.start).toString()
        it.kind to bin
    }.values.map { group ->
        val sorted=group.sortedBy { it.id }
        val kind=sorted.first().kind
        HealthRecord(stableId("batch/"+sorted.joinToString("/") { it.id }),kind,sorted.minOf { it.start },
            sorted.maxOf { it.end },mapOf(unit.getValue(kind) to sorted.sumOf { it.value }),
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
                val day=if(daily) Instant.ofEpochMilli(t).atZone(zone).toLocalDate().toString() else ""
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
        if(HealthBackground.sensorsGranted(this)) for(p in dataPoints.getData(DataType.HEART_RATE_BPM)) {
            val status=(p.accuracy as? HeartRateAccuracy)?.sensorStatus
            if(status!=null && status!=HeartRateAccuracy.SensorStatus.ACCURACY_HIGH && status!=HeartRateAccuracy.SensorStatus.ACCURACY_MEDIUM) continue
            val t=p.timeDurationFromBoot.toMillis()
            out.add(PassivePoint(stableId("$bootSeq/hr/$t"),"heartRate",boot+t,boot+t,p.value))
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
