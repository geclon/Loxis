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
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private const val BOOT_JOB=0x4c48001
    private const val SCHEDULE_JOB=0x4c48002
    private const val EXPIRY_JOB=0x4c48003
    private fun has(c:Context,name:String) = c.checkSelfPermission(name)==PackageManager.PERMISSION_GRANTED
    internal fun activityGranted(c:Context)=has(c,Manifest.permission.ACTIVITY_RECOGNITION)
    internal fun sensorsGranted(c:Context) = has(c,Manifest.permission.BODY_SENSORS) &&
        (Build.VERSION.SDK_INT<33 || has(c,"android.permission.BODY_SENSORS_BACKGROUND"))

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
            configureSchedule(c,next)
            val report=if(!previous.passive && !previous.overnight && !next.passive && !next.overnight)
                if(next.enabled) "Local collection enabled; background monitoring off." else "Local health data cleared. Collection off."
            else reconcile(c)
            if(rawDenied) "$report Raw PPG is unavailable." else report
        }
    }

    internal suspend fun shouldRun(c:Context, s:HealthSettings, store:HealthRecordStore, now:Long):Boolean {
        if(!s.enabled || !s.overnight || !sensorsGranted(c) || store.paused(now)) return false
        val hour=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).hour
        if(s.scheduleStartHour!=null) return s.insideSchedule(hour)
        if(!activityGranted(c)) return false
        val since=store.asleepSince() ?: return false
        // A reboot invalidates the previous system sleep state. Await a fresh event instead
        // of silently rearming while the wearer may already be awake.
        return since >= now-android.os.SystemClock.elapsedRealtime() && now-since in 0 until 12L*60*60_000
    }
    internal suspend fun updateOvernight(c:Context):Boolean {
        val store=HealthRecordStore(c); val intent=Intent(c,OvernightService::class.java)
        val s=store.settings(); val now=System.currentTimeMillis()
        return if(shouldRun(c,s,store,now)) {
            if(s.scheduleStartHour==null && !OvernightService.running &&
                now-(store.asleepSince() ?: return false) !in 0..10*60_000L) return false
            try { c.startForegroundService(intent)!=null } catch(_:IllegalStateException){false} catch(_:SecurityException){false}
        } else { c.stopService(intent); false }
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
                    return@withLock if(s.enabled) "Background monitoring off." else "Local health data cleared. Collection off."
                }
                val caps=client.getCapabilitiesAsync().get(12,TimeUnit.SECONDS)
                val supported=caps.supportedDataTypesPassiveMonitoring
                val requested= mutableSetOf<DataType<*,*>>()
                if(activity && s.passive) {
                    val pairs=listOf(DataType.STEPS to DataType.STEPS_DAILY,DataType.DISTANCE to DataType.DISTANCE_DAILY,
                        DataType.FLOORS to DataType.FLOORS_DAILY,DataType.CALORIES to DataType.CALORIES_DAILY)
                    pairs.forEach { (delta,day) -> if(delta in supported) requested.add(delta) else if(day in supported) requested.add(day) }
                }
                if(body && s.passive && DataType.HEART_RATE_BPM in supported) requested.add(DataType.HEART_RATE_BPM)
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
    private fun configureSchedule(c:Context,s:HealthSettings) {
        val jobs=c.getSystemService(JobScheduler::class.java)
        if(s.enabled) jobs.schedule(JobInfo.Builder(EXPIRY_JOB,ComponentName(c,HealthRegistrationJob::class.java))
            .setPeriodic(DAY).build()) else jobs.cancel(EXPIRY_JOB)
        if(s.enabled && s.overnight && s.scheduleStartHour!=null) {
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
        if(id==BOOT_JOB) { configureSchedule(c,s); store.expire(); if(s.passive || s.overnight) reconcile(c) }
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
