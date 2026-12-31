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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking

internal data class PassivePoint(val id: String,val kind: String,val start: Long,val end: Long,
    val value: Double,val daily: Boolean=false,val day: String="",
    val dailyTotal: Double? = if (daily && kind == "steps") value else null,
    val bootSeq: Int = -1,
    val captureZone: String = "", val elapsedEndMs: Long? = null)

internal data class HardwareSteps(val at: Long, val bootSeq: Int, val count: Long)

/** Local access and calibration identities. Never serialised onto the peer wire. */
internal data class StepAccessScope(
    val boot: Int, val day: String, val zone: String, val since: Long, val consent: String,
    val grantToken: String = "", val grantSinceElapsed: Long = 0L
)
internal data class StepIdentity(val access: StepAccessScope, val generation: String)
internal enum class StepWakeScale { HARDWARE, WHS_DAILY, WHS_DELTA }
internal data class StepWakeObservation(
    val identity: StepIdentity, val count: Int, val observedElapsedMs: Long,
    val scale: StepWakeScale, val scaleGeneration: String
) {
    fun isFreshAt(elapsed:Long):Boolean = observedElapsedMs >= 0L && elapsed-observedElapsedMs in 0L..10_000L
}
internal data class StepWakeEvidence(val identity: StepIdentity, val observations: List<StepWakeObservation>) {
    val observedElapsedMs: Long get() = observations.maxOf { it.observedElapsedMs }
    fun confirms(claim: StepWakeObservation): Boolean = identity == claim.identity &&
        observations.any { it.scale == claim.scale && it.scaleGeneration == claim.scaleGeneration &&
            it.observedElapsedMs >= claim.observedElapsedMs && it.count >= claim.count }
}

/** A cumulative hardware reading is never today's total; only a difference from a paired anchor is useful. */
internal object StepCounterSnapshot {
    private val reads = SharedHealthRead<StepIdentity, StepIdentity>(
        CoroutineScope(SupervisorJob() + Dispatchers.IO), SystemClock::elapsedRealtime,
        ttlMs = 7_500L, failureBackoffMs = 2_000L)
    private data class TimedShot(val point: HardwareSteps, val elapsedMs: Long)
    internal fun decode(value: Float, timestampNanos: Long, elapsedNanos: Long, wall: Long, boot: Int): HardwareSteps? {
        if (boot < 0 || !value.isFinite() || value < 0 || value >= 16_777_216f || value != value.toInt().toFloat()) return null
        if (timestampNanos <= 0 || timestampNanos > elapsedNanos || elapsedNanos - timestampNanos > 10_000_000_000L) return null
        return HardwareSteps(wall - (elapsedNanos - timestampNanos) / 1_000_000, boot, value.toLong())
    }

    suspend fun refresh(context: Context, allowed: () -> Boolean = { true }): StepIdentity? = withContext(Dispatchers.IO) {
        if (!allowed()) return@withContext null
        val app = context.applicationContext
        val store = HealthRecordStore(app)
        // No authoritative baseline/active consent => a boot-relative counter is useless.
        val identity = store.stepSnapshotIdentity(requireCurrentRegistration=true) ?: return@withContext null
        val result = reads.read(identity,allowed) { eligible ->
            if (!eligible() || store.stepSnapshotIdentity(requireCurrentRegistration=true) != identity || !eligible()) return@read null
            val manager = app.getSystemService(SensorManager::class.java) ?: return@read null
            val sensor = manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return@read null
            val result = CompletableDeferred<TimedShot>()
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                override fun onSensorChanged(event: SensorEvent) {
                    val count = event.values.firstOrNull() ?: return
                    decode(count, event.timestamp, SystemClock.elapsedRealtimeNanos(),
                        System.currentTimeMillis(), identity.access.boot)?.let {
                        result.complete(TimedShot(it, event.timestamp / 1_000_000))
                    }
                }
            }
            // Never rely on the main looper: a passive-service callback can be blocking it.
            val thread = HandlerThread("LoxisStepSnapshot").apply { start() }
            val shot = try {
                if (eligible() && manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(thread.looper)))
                    withTimeoutOrNull(1_500L) { result.await() } else null
            } finally {
                try { manager.unregisterListener(listener) } finally { thread.quitSafely() }
            } ?: return@read null
            currentCoroutineContext().ensureActive()
            if (!eligible() || store.stepSnapshotIdentity(requireCurrentRegistration=true) != identity ||
                !store.acceptHardwareStepSnapshot(shot.point, System.currentTimeMillis(), identity, shot.elapsedMs,eligible,requireCurrentRegistration=true))
                return@read null
            if (store.stepSnapshotIdentity(requireCurrentRegistration=true) != identity) return@read null
            SharedHealthRead.Reading(identity, shot.elapsedMs)
        }
        // Cached values never flow back through ingest or across revoked/changed identity.
        result?.takeIf { allowed() && store.stepSnapshotIdentity(requireCurrentRegistration=true) == it && allowed() }
    }
}

/** No even spreading of a single long delta: we don't know at what times the steps occurred. */
internal fun passiveRecords(points: List<PassivePoint>): List<HealthRecord> {
    val unit=mapOf("steps" to "steps","distance" to "meters","floors" to "floors","calories" to "kcal","heartRate" to "bpm")
    // Never merge intervals across a snapshot's cutoff or lose the pairing of value / endpoint.
    val snapshotKinds = points.filter { !it.daily && it.dailyTotal != null }.mapTo(mutableSetOf()) { it.kind }
    return points.filter { (it.value > 0 || it.dailyTotal != null) && it.kind in unit && !it.daily }.groupBy {
        val separate = it.kind == "heartRate" || it.kind in snapshotKinds
        val bin=if (separate || bucket(it.start)!=bucket((it.end-1).coerceAtLeast(it.start))) it.id else bucket(it.start).toString()
        Triple(it.kind, it.day, bin)
    }.values.map { group ->
        val sorted=group.sortedBy { it.id }
        val kind=sorted.first().kind
        val values = buildMap {
            put(unit.getValue(kind), sorted.sumOf { it.value })
            sorted.mapNotNull { it.dailyTotal }.maxOrNull()?.let { put("dailyTotal", it) }
            // The public 1.1.0 CALORIES/CALORIES_DAILY counters include resting expenditure.
            if (kind == "calories") {
                put("includesBmr", 1.0)
                val snapshot = sorted.singleOrNull()?.takeIf { it.dailyTotal != null }
                if (snapshot != null) {
                    val offset = ZoneId.of(snapshot.captureZone).rules.getOffset(Instant.ofEpochMilli(snapshot.end))
                    put("dailyUtcOffsetMinutes", offset.totalSeconds / 60.0)
                }
            }
        }
        HealthRecord(stableId("batch/"+sorted.joinToString("/") { it.id }),kind,sorted.minOf { it.start },
            sorted.maxOf { it.end },values,
            "wear", if(kind=="calories" || kind=="distance") "estimated" else "measured")
    }
}

internal fun passiveRegistrationKinds(requested: Set<DataType<*,*>>): Set<String> = buildSet {
    val mapping = listOf(DataType.STEPS to "steps:delta", DataType.STEPS_DAILY to "steps:daily",
        DataType.DISTANCE to "distance:delta", DataType.DISTANCE_DAILY to "distance:daily",
        DataType.FLOORS to "floors:delta", DataType.FLOORS_DAILY to "floors:daily",
        DataType.CALORIES to "calories:delta", DataType.CALORIES_DAILY to "calories:daily",
        DataType.ELEVATION_GAIN to "elevationGain:delta", DataType.ELEVATION_GAIN_DAILY to "elevationGain:daily")
    mapping.forEach { (type,key) -> if (type in requested) add(key) }
}

/** Health Services calls these on its Binder pool; complete the durable transaction before returning,
 * rather than launching an orphan job which can die after the service is unbound. */
class HealthPassiveService : PassiveListenerService() {
    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
        val grant=ActivityGrantFence.current(this) ?: return
        val revision=HealthBackground.consentRevision.value
        val elapsed=SystemClock.elapsedRealtime()
        val now=System.currentTimeMillis(); val boot=now-elapsed
        val bootSeq=Settings.Global.getInt(contentResolver,Settings.Global.BOOT_COUNT,-1)
        val zone=ZoneId.systemDefault()
        callback {
        val store=HealthRecordStore(this)
        val expected=store.capturePassiveAuthorization(now,elapsed,bootSeq,zone.id,grant,revision)
            ?: return@callback
        val out=mutableListOf<PassivePoint>()
        fun <T:Number> add(type: DeltaDataType<T,IntervalDataPoint<T>>,kind:String,daily:Boolean) {
            for(p in dataPoints.getData(type)) {
                val a=p.startDurationFromBoot.toMillis(); val b=p.endDurationFromBoot.toMillis()
                if(b<0 || b<a) continue
                val t=boot+b
                val day=if(daily || kind == "steps") Instant.ofEpochMilli(t).atZone(zone).toLocalDate().toString() else ""
                val idKey = if (daily) {
                    val fingerprint = if(kind == "elevationGain" || kind == "calories") p.value.toDouble().toBits() else p.value.toLong()
                    "$bootSeq/$kind/true/$a/$b/$fingerprint"
                } else "$bootSeq/$kind/false/$a/$b"
                out.add(PassivePoint(stableId(idKey),kind,
                    boot+a,t,p.value.toDouble(),daily,day,bootSeq=bootSeq,
                    captureZone=zone.id, elapsedEndMs=b))
            }
        }
        if(HealthBackground.activityGranted(this)) {
            add(DataType.STEPS,"steps",false); add(DataType.STEPS_DAILY,"steps",true)
            add(DataType.DISTANCE,"distance",false); add(DataType.DISTANCE_DAILY,"distance",true)
            add(DataType.FLOORS,"floors",false); add(DataType.FLOORS_DAILY,"floors",true)
            add(DataType.CALORIES,"calories",false); add(DataType.CALORIES_DAILY,"calories",true)
            // Consume precisely the stream authorized by the committed registration.
            val routes = expected.registration?.routes.orEmpty()
            if ("elevationGain:daily" in routes) add(DataType.ELEVATION_GAIN_DAILY,"elevationGain",true)
            else if ("elevationGain:delta" in routes) add(DataType.ELEVATION_GAIN,"elevationGain",false)
        }
        val result = store.ingestPassive(out,now,expectedCallback=expected)
        // Only when the owner opts in via the ADB log tag. Never log samples, dates, or identifiers.
        if (android.util.Log.isLoggable("LoxisCalorieSync", android.util.Log.DEBUG)) {
            val input = out.count { it.kind == "calories" }
            val routes = expected.registration?.routes.orEmpty()
            val feed = when {
                "calories:daily" in routes -> "daily"
                "calories:delta" in routes -> "delta"
                else -> "none"
            }
            android.util.Log.d("LoxisCalorieSync", "feed=$feed received=$input " +
                "enqueued=${result.calorieRecords} rejectedByProvenance=${result.rejectedCalories}")
        }
        if (out.any { it.kind != "elevationGain" }) {
            val activeIntervals = out.filter { !it.daily && it.kind in setOf("steps", "distance", "floors") && it.value > 0.0 && it.end > it.start }
                .map { it.start to it.end }
            com.gw7.netbridge.health.activity.DailyActivityTracker.recordPassiveAndFlush(
                this, store, activeIntervals, zone.id, now
            )
        }
        // A callback participating in an explicit Health Services flush never awaits that flush.
        // Its post-flush owner will attempt the sensor shot once; an independent callback
        // requests only genuinely new calibration work (not a repeated daily batch).
        if (result.needsStepCalibration && !HealthBackground.passiveFlushInProgress())
            StepCounterSnapshot.refresh(this)
        }
    }
    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        // Capture authorization and clocks at Binder entry, before a coroutine or
        // SQLite writer can be delayed by a concurrent revoke/regrant.
        val kind = when (info.userActivityState) {
            UserActivityState.USER_ACTIVITY_ASLEEP -> ActivityTransitionKind.ASLEEP
            UserActivityState.USER_ACTIVITY_PASSIVE, UserActivityState.USER_ACTIVITY_EXERCISE -> ActivityTransitionKind.AWAKE
            else -> ActivityTransitionKind.UNKNOWN
        }
        val at = info.stateChangeTime.toEpochMilli()
        val receiptElapsed=SystemClock.elapsedRealtime()
        val receiptWall=System.currentTimeMillis()
        val age = receiptWall - at
        val grant = ActivityGrantFence.current(this)
        if (grant == null) {
            SleepDiagnostics.logWhsActivity(kind, age, false, false, OvernightRequest.REJECTED, SleepReason.NO_ACTIVITY_GRANT)
            return
        }
        val revision=HealthBackground.consentRevision.value
        val boot=Settings.Global.getInt(contentResolver,Settings.Global.BOOT_COUNT,-1)
        val zone=ZoneId.systemDefault().id
        callback {
            var reason = SleepReason.PROVIDER_FAILED
            var authorized = false
            var changed = false
            var request = OvernightRequest.REJECTED
            try {
                val store = HealthRecordStore(this)
                val authorization = store.captureActivityAuthorization(at, receiptWall, receiptElapsed, boot,
                    zone, grant, revision, kind) { reason = it } ?: return@callback
                authorized = true
                changed = store.applyActivityState(at, kind.asleep, receiptWall, authorization,
                    rejected = { reason = it })
                if (changed) {
                    reason = SleepReason.ACCEPTED
                    OvernightService.notifyActivityChanged()
                }
                // Sleep scheduling and optional history are separate, including overnight-only.
                try { if (changed) request = HealthBackground.requestOvernight(this) }
                finally { store.enqueueActivityEvent(at, kind.asleep, receiptWall, authorization) }
            } finally {
                SleepDiagnostics.logWhsActivity(kind, age, authorized, changed, request, reason)
            }
        }
    }
    override fun onPermissionLost() {
        ActivityGrantFence.invalidate()
        StillNapOwner.reset(SleepReason.NO_ACTIVITY_GRANT)
        OvernightService.notifyActivityChanged()
        callback {
            val store = HealthRecordStore(this)
            store.stepPermissionLost(System.currentTimeMillis())
            val settings = store.settings()
            if (OvernightService.admittedMode == AutomaticSleepMode.WHS_DAYTIME_NAP ||
                OvernightService.sleeping && settings.overnight && settings.scheduleStartHour == null) {
                stopService(android.content.Intent(this, OvernightService::class.java))
            }
        }
    }

    private fun callback(block:suspend ()->Unit) {
        try { runBlocking(Dispatchers.IO) { block() } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { /* unavailable storage or capacity: no logs and no partial commits */ }
    }
}
