package com.gw7.netbridge.health.background

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityState
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

object HealthBackground {
    private val changes=MutableStateFlow(0L)
    val consentRevision=changes.asStateFlow()
    private val registration=Mutex()
    private val configuration=Mutex()
    private val sensorOwner = Mutex()
    internal val manual = MutableStateFlow(false)
    internal suspend fun <T> manualSession(usesSensor: Boolean, block: suspend () -> T): T {
        if (!usesSensor) return block()
        check(manual.compareAndSet(false,true))
        try { return sensorOwner.withLock { block() } }
        finally { manual.value = false }
    }
    internal suspend fun backgroundSession(block: suspend () -> Unit) {
        sensorOwner.withLock { if (!manual.value) block() }
    }
    /** A foreground request wins immediately, even if the sensor emits no events. */
    internal suspend fun interruptibleStillWindow(canContinue: suspend () -> Boolean, sample: suspend () -> Unit) = coroutineScope {
        if (manual.value || !canContinue()) return@coroutineScope
        val manualRequest = async(start = CoroutineStart.UNDISPATCHED) { manual.first { it } }
        val revoked = async {
            while (true) { delay(1000); if (!canContinue()) break }
        }
        val sampling = launch { backgroundSession(sample) }
        try {
            select<Unit> {
                manualRequest.onAwait { }
                revoked.onAwait { }
                sampling.onJoin { }
            }
        } finally {
            sampling.cancel(); manualRequest.cancel(); revoked.cancel()
        }
    }

    private const val STILL_JOB=0x4c48004
    private const val STILL_NEXT=0x4c48005
    private const val BOOT_JOB=0x4c48001
    private const val SCHEDULE_JOB=0x4c48002
    private const val EXPIRY_JOB=0x4c48003
    private fun has(c:Context,name:String) = c.checkSelfPermission(name)==PackageManager.PERMISSION_GRANTED
    internal fun activityGranted(c:Context)=has(c,Manifest.permission.ACTIVITY_RECOGNITION)
    internal fun sensorsGranted(c:Context) = HealthPermissions.missingFor(c,HealthTrackers.HEART_RATE_CONTINUOUS).isEmpty() &&
        (Build.VERSION.SDK_INT<33 || has(c,HealthPermissions.background(Build.VERSION.SDK_INT,c.applicationInfo.targetSdkVersion)))

    /** Local settings screen only. Never requests or grants OS permissions. */
    suspend fun configure(context:Context, settings:HealthSettings):String=withContext(Dispatchers.IO) {
        configuration.withLock {
            val c=context.applicationContext; val store=HealthRecordStore(c)
            var rawDenied=false
            if(settings.enabled && settings.overnight && settings.rawPpg) {
                val caps=try { HealthPlatformClient(c).getSupportedHealthTrackerTypes() }
                    catch(e:CancellationException){ throw e } catch(_:Exception){ emptySet() }
                rawDenied="PPG_CONTINUOUS" !in caps
            }
            val previous=store.settings()
            val next=if(settings.enabled) settings.copy(rawPpg=settings.rawPpg && settings.overnight && !rawDenied) else HealthSettings()
            store.configure(next,System.currentTimeMillis())
            changes.value+=1
            if(previous!=next) c.stopService(Intent(c,OvernightService::class.java))
            if(!next.enabled) c.stopService(Intent(c,com.gw7.netbridge.health.measure.SweatLossService::class.java))
            configureSchedule(c,next)
            val report=if(!previous.background && !next.background)
                if(next.enabled) "Local collection enabled; background monitoring off." else "Local health data cleared. Collection off."
            else reconcile(c)
            if(rawDenied) "$report Raw PPG is unavailable." else report
        }
    }

    internal suspend fun shouldRun(c:Context, s:HealthSettings, store:HealthRecordStore, now:Long):Boolean {
        if(!s.enabled || !s.overnight || powerPaused(c) || HealthPlatformClient(c).policyBlocked() || store.paused(now)) return false
        val hour=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).hour
        if (s.scheduleStartHour != null) {
            if (!s.insideSchedule(hour)) return false
        } else {
            if (!activityGranted(c)) return false
            val since = store.asleepSince() ?: return false
            if (since < now-android.os.SystemClock.elapsedRealtime() || now-since !in 0 until 12L*60*60_000) return false
        }
        return sensorsGranted(c)
    }
    internal suspend fun updateOvernight(c:Context):Boolean {
        val store=HealthRecordStore(c)
        val s=store.settings()
        val now=System.currentTimeMillis()
        val night=shouldRun(c,s,store,now)
        val run=night || (s.continuous && !powerPaused(c) && sensorsGranted(c) &&
            !HealthPlatformClient(c).policyBlocked() && !store.paused(now))
        val intent=Intent(c,OvernightService::class.java)
        if (!run) { c.stopService(intent); return false }
        return try {
            c.startForegroundService(intent.putExtra("night",night)) != null && night
        } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }
    }

    /** Only register supported delta types; daily cumulative values use a persistent delta baseline.
     * Never run an active polling loop to manufacture passive data on unsupported watches. */
    internal suspend fun reconcile(c:Context):String=withContext(Dispatchers.IO) {
        registration.withLock {
            val store=HealthRecordStore(c); val s=store.settings()
            val activity=activityGranted(c); val body=sensorsGranted(c)
            val night=updateOvernight(c)
            try {
                val client=HealthServices.getClient(c).passiveMonitoringClient
                if(!s.enabled || (!s.passive && !s.overnight)) {
                    client.clearPassiveListenerServiceAsync().get(12,TimeUnit.SECONDS)
                    return@withLock if(s.enabled) when {
                        !s.background -> "Background monitoring off."
                        powerPaused(c) -> "Paused by Power saving mode"
                        !body -> "Allow background sensor access."
                        else -> "Measurement settings saved."
                    } else "Local health data cleared. Collection off."
                }
                val caps=client.getCapabilitiesAsync().get(12,TimeUnit.SECONDS)
                val supported=caps.supportedDataTypesPassiveMonitoring
                val requested= mutableSetOf<DataType<*,*>>()
                if(activity && s.passive) {
                    // Prefer the cumulative snapshot to populate today on the first callback.
                    // Subscribe to one feed only. The store handles transitions and replay.
                    val pairs=listOf(DataType.STEPS_DAILY to DataType.STEPS,DataType.DISTANCE_DAILY to DataType.DISTANCE,
                        DataType.FLOORS_DAILY to DataType.FLOORS,DataType.CALORIES_DAILY to DataType.CALORIES)
                    pairs.forEach { (preferred,fallback) ->
                        if (preferred in supported) requested.add(preferred)
                        else if (fallback in supported) requested.add(fallback)
                    }
                }
                val sleep=activity && UserActivityState.USER_ACTIVITY_ASLEEP in caps.supportedUserActivityStates
                val watchActivity=sleep && (s.passive || (s.overnight && s.scheduleStartHour==null))
                val registered=requested.isNotEmpty() || watchActivity
                if(registered) {
                    val config=PassiveListenerConfig.builder().setDataTypes(requested).setShouldUserActivityInfoBeRequested(watchActivity).build()
                    client.setPassiveListenerServiceAsync(HealthPassiveService::class.java,config).get(12,TimeUnit.SECONDS)
                } else client.clearPassiveListenerServiceAsync().get(12,TimeUnit.SECONDS)
                buildList {
                    if(s.passive) add(if(registered) "Passive listener registered." else "No permitted passive data types.")
                    if(s.passive && !activity) add("Activity permission is off.")
                    if(!body) add("Background body sensor access is unavailable.")
                    if(s.overnight) add(when {
                        !body -> "Overnight sensors will not run."
                        night -> "Overnight capture requested."
                        store.paused(System.currentTimeMillis()) -> "Overnight monitoring paused from the watch notification."
                        s.scheduleStartHour!=null -> "Overnight schedule armed; system timing is approximate."
                        !watchActivity -> "No supported sleep trigger; choose a schedule."
                        else -> "Waiting for a watch-reported sleep event."
                    })
                }.joinToString(" ")
            } catch(e:CancellationException){throw e}
            catch(_:Exception) {
                if(!s.enabled) "Collection off. Local health data cleared; passive listener cleanup unconfirmed."
                else "Passive registration unavailable. Check Health Services and permissions."
            }
        }
    }
    // Periodic jobs have a 15-minute floor. Alternate one-shot jobs so the running job
    // can finish normally. Doze can defer either opportunity. Never catch up missed checks.
    private fun scheduleStill(c: Context, id: Int) {
        c.getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(id,ComponentName(c,HealthRegistrationJob::class.java))
                .setMinimumLatency(600_000L).setOverrideDeadline(660_000L).build())
    }
    private fun configureSchedule(c:Context,s:HealthSettings) {
        val jobs=c.getSystemService(JobScheduler::class.java)
        if(s.enabled) jobs.schedule(JobInfo.Builder(EXPIRY_JOB,ComponentName(c,HealthRegistrationJob::class.java))
            .setPeriodic(DAY).build()) else jobs.cancel(EXPIRY_JOB)
        jobs.cancel(STILL_JOB)
        jobs.cancel(STILL_NEXT)
        if(s.checkStill) scheduleStill(c, STILL_JOB)
        if(s.enabled && (s.overnight || s.continuous)) {
            jobs.schedule(JobInfo.Builder(SCHEDULE_JOB,ComponentName(c,HealthRegistrationJob::class.java))
                .setPeriodic(15*60_000L).build())
        } else jobs.cancel(SCHEDULE_JOB)
    }
    internal fun boot(c:Context) {
        c.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(BOOT_JOB,
            ComponentName(c,HealthRegistrationJob::class.java)).setMinimumLatency(15_000L).build())
    }
    internal suspend fun runJob(c:Context,id:Int) {
        val store=HealthRecordStore(c); val s=store.settings()
        if(!s.enabled) return
        if(id==EXPIRY_JOB) { store.expire(); return }
        if(id == STILL_JOB || id == STILL_NEXT) {
            if (!s.checkStill) return
            scheduleStill(c, if (id == STILL_JOB) STILL_NEXT else STILL_JOB)
            if (manual.value || powerPaused(c) || !sensorsGranted(c) || HealthPlatformClient(c).policyBlocked() ||
                store.paused(System.currentTimeMillis()) || shouldRun(c,s,store,System.currentTimeMillis())) return
            withTimeoutOrNull(85_000) {
                interruptibleStillWindow({ !powerPaused(c) && store.settings() == s }) {
                    if (store.settings() == s) HeartMonitor(c,store,s).stillWindow()
                }
            }
            return
        }
        if(id==BOOT_JOB) { configureSchedule(c,s); store.expire(); if(s.background) reconcile(c) }
        else if(id==SCHEDULE_JOB) updateOvernight(c)
    }
}

class HealthBootReceiver : BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        if(intent.action==Intent.ACTION_BOOT_COMPLETED || intent.action==Intent.ACTION_MY_PACKAGE_REPLACED)
            HealthBackground.boot(context)
    }
}
class HealthRegistrationJob : JobService() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val jobs=mutableMapOf<Int,Job>()
    override fun onStartJob(params:JobParameters):Boolean {
        jobs[params.jobId]=scope.launch {
            try { withContext(Dispatchers.IO) { HealthBackground.runJob(this@HealthRegistrationJob,params.jobId) } }
            catch(e:CancellationException) { throw e } catch(_:Exception) { /* no health data logs */ }
            if(isActive) { jobs.remove(params.jobId); jobFinished(params,false) }
        }
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean { jobs.remove(params.jobId)?.cancel(); return true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
