package com.gw7.netbridge.health.background

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityState
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthPermissions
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
    internal const val ACTION_STILL_ALARM = "com.gw7.netbridge.health.ACTION_STILL_ALARM"
    private const val STILL_ALARM_REQUEST = 0x4c48006
    internal const val STILL_INTERVAL_MS = 600_000L
    internal const val STILL_RETRY_NOT_STILL_MS = 120_000L
    private const val STILL_RETRY_DEDUP_MS = 90_000L
    private const val STILL_DEDUP_MS = 480_000L
    private const val STILL_PREFS = "loxis_health_sched_v1"
    private const val KEY_LAST_STILL_ATTEMPT = "lastStillAttemptMs"
    private const val KEY_REASON = "lastStillReason"
    private const val KEY_LAST_SPO2_SUCCESS_MS = "lastPeriodicSpo2SuccessMs"
    private const val KEY_LAST_SPO2_ATTEMPT_MS = "lastPeriodicSpo2AttemptMs"
    private const val KEY_LAST_TEMP_SUCCESS_MS = "lastPeriodicTempSuccessMs"
    private const val KEY_LAST_TEMP_ATTEMPT_MS = "lastPeriodicTempAttemptMs"
    private const val KEY_LAST_PASSIVE_FLUSH_MS = "lastPassiveFlushMs"
    internal const val PASSIVE_FLUSH_INTERVAL_MS = 15L * 60_000L
    internal const val PERIODIC_SPOT_INTERVAL_MS = 4L * 60 * 60_000L
    internal const val PERIODIC_SPOT_RETRY_MS = 20L * 60_000L
    internal fun isPeriodicSpotDue(lastSuccessMs: Long, lastAttemptMs: Long, nowMs: Long): Boolean {
        val successDue = lastSuccessMs <= 0L || nowMs - lastSuccessMs !in 0L until PERIODIC_SPOT_INTERVAL_MS
        val retryDue = lastAttemptMs <= 0L || nowMs - lastAttemptMs !in 0L until PERIODIC_SPOT_RETRY_MS
        return successDue && retryDue
    }
    internal fun isPeriodicSpotDue(c: Context, isSpo2: Boolean, nowMs: Long): Boolean = synchronized(scheduleLock) {
        val p = schedPrefs(c)
        val successKey = if (isSpo2) KEY_LAST_SPO2_SUCCESS_MS else KEY_LAST_TEMP_SUCCESS_MS
        val attemptKey = if (isSpo2) KEY_LAST_SPO2_ATTEMPT_MS else KEY_LAST_TEMP_ATTEMPT_MS
        isPeriodicSpotDue(p.getLong(successKey, 0L), p.getLong(attemptKey, 0L), nowMs)
    }
    internal fun recordPeriodicSpotAttempt(c: Context, isSpo2: Boolean, nowMs: Long): Unit = synchronized(scheduleLock) {
        val attemptKey = if (isSpo2) KEY_LAST_SPO2_ATTEMPT_MS else KEY_LAST_TEMP_ATTEMPT_MS
        schedPrefs(c).edit().putLong(attemptKey, nowMs).apply()
    }
    internal fun recordPeriodicSpotSuccess(c: Context, isSpo2: Boolean, nowMs: Long): Unit = synchronized(scheduleLock) {
        val successKey = if (isSpo2) KEY_LAST_SPO2_SUCCESS_MS else KEY_LAST_TEMP_SUCCESS_MS
        schedPrefs(c).edit().putLong(successKey, nowMs).apply()
    }
    private val scheduleLock = Any()
    internal fun lastStillCheck(c: Context): Pair<Long, String>? {
        val p = schedPrefs(c)
        val time = p.getLong(KEY_LAST_STILL_ATTEMPT, 0L).takeIf { it > 0 } ?: return null
        val reason = StillResult.entries.find { it.name == p.getString(KEY_REASON, "") }
        return time to if (reason == StillResult.IN_PROGRESS && System.currentTimeMillis()-time > 115_000L)
            StillResult.INTERRUPTED.label else reason?.label ?: "Status unavailable"
    }
    internal fun reportStill(c: Context, at: Long, reason: StillResult): Unit = synchronized(scheduleLock) {
        val p = schedPrefs(c)
        if (at > 0L && p.getLong(KEY_LAST_STILL_ATTEMPT, 0L) == at)
            p.edit().putString(KEY_REASON, reason.name).apply()
    }
    internal fun nextStillDue(last: Long, now: Long): Long =
        if (last <= 0L || last > now || now-last >= STILL_INTERVAL_MS) now else last + STILL_INTERVAL_MS
    private fun has(c:Context,name:String) = c.checkSelfPermission(name)==PackageManager.PERMISSION_GRANTED
    internal fun activityGranted(c:Context)=has(c,Manifest.permission.ACTIVITY_RECOGNITION)
    internal fun sensorsGranted(c:Context) = HealthPermissions.nextHeartGrant(c) == null

    private fun schedPrefs(c: Context) = c.applicationContext.getSharedPreferences(STILL_PREFS, Context.MODE_PRIVATE)
    internal fun shouldRunStillAttempt(lastAttemptMs: Long, nowMs: Long, dedupMs: Long = STILL_DEDUP_MS): Boolean =
        lastAttemptMs <= 0L || nowMs - lastAttemptMs !in 0L until dedupMs

    /** Local settings screen only. Never requests or grants OS permissions. */
    suspend fun configure(context:Context, settings:HealthSettings):String=withContext(Dispatchers.IO) {
        configuration.withLock {
            val c=context.applicationContext; val store=HealthRecordStore(c)
            var rawDenied=false
            if(settings.enabled && settings.overnight && settings.rawPpg && !settings.sleepV2) {
                val caps=try { HealthPlatformClient(c).getSupportedHealthTrackerTypes() }
                    catch(e:CancellationException){ throw e } catch(_:Exception){ emptySet() }
                rawDenied="PPG_CONTINUOUS" !in caps
            }
            val previous=store.settings()
            val next=if(settings.enabled) settings.copy(
                // V2 pauses a previously selected raw mode; it cannot grant raw consent or erase it.
                rawPpg=settings.overnight && if (settings.sleepV2) previous.rawPpg else settings.rawPpg && !rawDenied,
                sleepV2=settings.sleepV2 && settings.overnight) else HealthSettings()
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
        if (s.scheduleStartHour == null && !activityGranted(c)) return false
        return sensorsGranted(c) && inNightWindow(s, store, now)
    }
    /** Only the time/observed activity transition, never permission, power or consent. */
    internal suspend fun inNightWindow(s: HealthSettings, store: HealthRecordStore, now: Long): Boolean {
        if (s.scheduleStartHour != null) return s.insideSchedule(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).hour)
        val since = store.asleepSince() ?: return false
        return since >= now - SystemClock.elapsedRealtime() && now - since in 0 until 12L * 60 * 60_000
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

    /** Flush buffered passive data from Health Services so steps stay fresh on demand and periodically. */
    suspend fun flushPassive(c: Context): Boolean = withContext(Dispatchers.IO) {
        val app = c.applicationContext
        val s = HealthRecordStore(app).settings()
        if (!s.enabled || !s.passive || !activityGranted(app)) return@withContext false
        try { StepCounterSnapshot.refresh(app) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* The independent Health Services flush may still succeed. */ }
        try {
            withTimeoutOrNull(5_000) {
                HealthServices.getClient(app).passiveMonitoringClient.flushAsync().get(4, TimeUnit.SECONDS)
                true
            } == true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    internal suspend fun flushPassiveIfDue(c: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val app = c.applicationContext
        val due = synchronized(scheduleLock) {
            val p = schedPrefs(app)
            val last = p.getLong(KEY_LAST_PASSIVE_FLUSH_MS, 0L)
            if (last > 0L && nowMs - last in 0L until PASSIVE_FLUSH_INTERVAL_MS) false
            else { p.edit().putLong(KEY_LAST_PASSIVE_FLUSH_MS, nowMs).apply(); true }
        }
        return if (due) flushPassive(app) else false
    }

    /** Only register supported delta types; daily cumulative values use a persistent delta baseline.
     * Never run an active polling loop to manufacture passive data on unsupported watches. */
    internal suspend fun reconcile(c:Context):String=withContext(Dispatchers.IO) {
        registration.withLock {
            val store=HealthRecordStore(c); val s=store.settings()
            val activity=activityGranted(c); val body=sensorsGranted(c)
            ensureStillScheduled(c, s)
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
    private fun stillAlarmIntent(c: Context): PendingIntent =
        PendingIntent.getBroadcast(
            c.applicationContext, STILL_ALARM_REQUEST,
            Intent(c.applicationContext, HealthBootReceiver::class.java).setAction(ACTION_STILL_ALARM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    // Periodic jobs have a 15-minute floor and Doze defers JobScheduler heavily on Wear OS.
    // Pair an allow-while-idle alarm (no exact-alarm permission needed) with a fallback job,
    // deduplicated by lastStillAttemptMs so the watch never double-samples.
    private fun scheduleStill(c: Context, id: Int, due: Long, now: Long) {
        val delay = (due - now).coerceIn(0L, STILL_INTERVAL_MS)
        runCatching {
            c.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, stillAlarmIntent(c))
        }
        c.getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(id, ComponentName(c, HealthRegistrationJob::class.java))
                .setMinimumLatency(delay + 60_000L).setOverrideDeadline(delay + 180_000L).build())
    }

    private fun cancelStill(c: Context) = synchronized(scheduleLock) {
        val jobs = c.getSystemService(JobScheduler::class.java)
        jobs.cancel(STILL_JOB)
        jobs.cancel(STILL_NEXT)
        val alarm = stillAlarmIntent(c)
        c.getSystemService(AlarmManager::class.java).cancel(alarm)
        alarm.cancel()
        schedPrefs(c).edit().clear().apply()
        c.stopService(Intent(c, StillHeartService::class.java))
        Unit
    }

    internal fun ensureStillScheduled(c: Context, s: HealthSettings) = synchronized(scheduleLock) {
        if (!s.checkStill) { cancelStill(c); return@synchronized }
        val now = System.currentTimeMillis()
        val p = schedPrefs(c)
        // Returning from system Settings after a grant must not wait out a denied attempt.
        if (p.getString(KEY_REASON, "") == StillResult.PERMISSION.name && sensorsGranted(c)) {
            p.edit().remove(KEY_LAST_STILL_ATTEMPT).remove(KEY_REASON).apply()
        }
        val last = p.getLong(KEY_LAST_STILL_ATTEMPT, 0L)
        // A PendingIntent token survives delivery: it is not proof of a pending alarm.
        // Replacing an alarm with the same deadline is idempotent, including for an
        // upgraded installation with no previous attempt or one delayed by Doze.
        scheduleStill(c, STILL_JOB, nextStillDue(last, now), now)
    }

    private fun configureSchedule(c:Context,s:HealthSettings) {
        val jobs=c.getSystemService(JobScheduler::class.java)
        if(s.enabled) jobs.schedule(JobInfo.Builder(EXPIRY_JOB,ComponentName(c,HealthRegistrationJob::class.java))
            .setPeriodic(DAY).build()) else jobs.cancel(EXPIRY_JOB)
        ensureStillScheduled(c,s)
        if(s.enabled && (s.overnight || s.continuous)) {
            jobs.schedule(JobInfo.Builder(SCHEDULE_JOB,ComponentName(c,HealthRegistrationJob::class.java))
                .setPeriodic(15*60_000L).build())
        } else jobs.cancel(SCHEDULE_JOB)
    }
    internal fun boot(c:Context) {
        c.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(BOOT_JOB,
            ComponentName(c,HealthRegistrationJob::class.java)).setMinimumLatency(15_000L).build())
    }
    private suspend fun blocked(c: Context, s: HealthSettings, store: HealthRecordStore, now: Long): StillResult? = when {
        manual.value -> StillResult.BUSY
        !sensorsGranted(c) -> StillResult.PERMISSION
        powerPaused(c) -> StillResult.POWER
        HealthPlatformClient(c).policyBlocked() -> StillResult.POLICY
        store.paused(now) -> StillResult.PAUSED
        OvernightService.running && shouldRun(c, s, store, now) -> StillResult.NIGHT
        else -> null
    }

    // Receiver / JobService only dispatch; Android suppresses continuous accelerometer
    // events in background UIDs. Capture runs in a bounded, visible health service.
    internal suspend fun runStillCheck(c: Context, nextJobId: Int = STILL_JOB): Unit = configuration.withLock {
        val app = c.applicationContext
        val store = HealthRecordStore(app)
        val s = store.settings()
        if (!s.checkStill) return@withLock
        val now = System.currentTimeMillis()
        val claimed = synchronized(scheduleLock) {
            val p = schedPrefs(app)
            val last = p.getLong(KEY_LAST_STILL_ATTEMPT, 0L)
            val dedup = if (p.getString(KEY_REASON, "") == StillResult.NOT_STILL.name) STILL_RETRY_DEDUP_MS else STILL_DEDUP_MS
            if (!shouldRunStillAttempt(last, now, dedup)) false else {
                p.edit().putLong(KEY_LAST_STILL_ATTEMPT, now).putString(KEY_REASON, StillResult.IN_PROGRESS.name).apply()
                scheduleStill(app, nextJobId, now + STILL_INTERVAL_MS, now)
                true
            }
        }
        if (!claimed) return@withLock
        val stop = blocked(app, s, store, now)
        if (stop != null) {
            reportStill(app, now, stop)
            if ((stop == StillResult.POWER || stop == StillResult.NIGHT) && s.passive && activityGranted(app)) {
                flushPassiveIfDue(app, now)
            }
            return@withLock
        }
        try {
            if (app.startForegroundService(Intent(app, StillHeartService::class.java).putExtra("attempt", now)) == null)
                reportStill(app, now, StillResult.SYSTEM)
        } catch (_: IllegalStateException) { reportStill(app, now, StillResult.SYSTEM) }
        catch (_: SecurityException) { reportStill(app, now, StillResult.PERMISSION) }
    }
    internal suspend fun runStillIfDue(c: Context) {
        val now = System.currentTimeMillis()
        if (nextStillDue(schedPrefs(c).getLong(KEY_LAST_STILL_ATTEMPT, 0L), now) == now) runStillCheck(c)
    }
    internal suspend fun captureStill(c: Context, at: Long) {
        val store = HealthRecordStore(c)
        val s = store.settings()
        if (!s.checkStill || schedPrefs(c).getLong(KEY_LAST_STILL_ATTEMPT, 0L) != at) return
        var result = StillResult.INTERRUPTED
        val completed = withTimeoutOrNull(105_000L) {
            interruptibleStillWindow({
                val stop = blocked(c,s,store,System.currentTimeMillis())
                if (stop != null) result = stop
                stop == null && store.settings() == s
            }) {
                result = HeartMonitor(c,store,s).stillWindow()
            }
            true
        }
        val outcome = if (completed == true) result else StillResult.NO_READING
        reportStill(c, at, outcome)
        if (outcome == StillResult.NOT_STILL) {
            val retryNow = System.currentTimeMillis()
            synchronized(scheduleLock) {
                if (schedPrefs(c).getLong(KEY_LAST_STILL_ATTEMPT, 0L) == at) {
                    scheduleStill(c, STILL_NEXT, retryNow + STILL_RETRY_NOT_STILL_MS, retryNow)
                }
            }
        } else if (outcome == StillResult.SAVED || outcome == StillResult.NO_READING) {
            // Wrist was already confirmed still; run throttled (4h success / 20m retry) SpO2 / Skin Temp spot checks
            // inside their own bounded timeout so HR never gets starved.
            withTimeoutOrNull(75_000L) {
                interruptibleStillWindow({
                    blocked(c, s, store, System.currentTimeMillis()) == null && store.settings() == s
                }) {
                    HeartMonitor(c, store, s).capturePeriodicSpots(checkStillForSpo2 = true)
                }
            }
        }
    }
    internal suspend fun runJob(c:Context,id:Int) {
        val store=HealthRecordStore(c); val s=store.settings()
        if(!s.enabled) return
        if(id==EXPIRY_JOB) { store.expire(); return }
        if(id == STILL_JOB || id == STILL_NEXT) {
            runStillCheck(c, if (id == STILL_JOB) STILL_NEXT else STILL_JOB)
            if (s.passive && activityGranted(c)) flushPassive(c)
            return
        }
        if(id==BOOT_JOB) { configureSchedule(c,s); store.expire(); if(s.background) reconcile(c) }
        else if(id==SCHEDULE_JOB) updateOvernight(c)
    }
}

class HealthBootReceiver : BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> HealthBackground.boot(context)
            HealthBackground.ACTION_STILL_ALARM -> {
                val pending = goAsync()
                val app = context.applicationContext
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try { withTimeoutOrNull(8_000L) { HealthBackground.runStillCheck(app) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* The scheduled fallback job is independent. */ }
                    finally { pending.finish() }
                }
            }
        }
    }
}
/** Never exports a sensor endpoint or remains alive between checks. */
class StillHeartService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runner: Job? = null
    override fun onBind(intent: Intent?): android.os.IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val at = intent?.getLongExtra("attempt", 0L) ?: 0L
        try {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = "loxis_health_still"
            manager.createNotificationChannel(NotificationChannel(channel, "Automatic Health checks", NotificationManager.IMPORTANCE_LOW))
            startForeground(0x4c4807, Notification.Builder(this, channel).setSmallIcon(android.R.drawable.ic_menu_recent_history)
                .setContentTitle("Loxis Health").setContentText("Checking while the watch is still")
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).setOngoing(true).build())
        } catch (_: RuntimeException) {
            HealthBackground.reportStill(this, at, StillResult.SYSTEM)
            stopSelf(startId); return START_NOT_STICKY
        }
        runner?.cancel()
        runner = scope.launch {
            try {
                coroutineScope {
                    launch { HealthBackground.flushPassive(this@StillHeartService) }
                    HealthBackground.captureStill(this@StillHeartService, at)
                }
            } catch (e: CancellationException) {
                HealthBackground.reportStill(this@StillHeartService, at, StillResult.INTERRUPTED)
                throw e
            }
            catch (_: Exception) { HealthBackground.reportStill(this@StillHeartService, at, StillResult.SYSTEM) }
            finally { stopSelf(startId) }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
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
