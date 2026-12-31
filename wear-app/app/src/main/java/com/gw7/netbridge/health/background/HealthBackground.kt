package com.gw7.netbridge.health.background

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
import com.gw7.netbridge.R
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.os.PersistableBundle
import android.provider.Settings
import android.net.Uri
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveMonitoringClient
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityState
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.PublicSensorClient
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

internal enum class PassiveFlushReason { MANUAL, SYNC, PERIODIC, WAKE }

object HealthBackground {
    private val changes=MutableStateFlow(0L)
    val consentRevision=changes.asStateFlow()
    internal val workoutAuthorization = com.gw7.netbridge.health.activity.WorkoutAuthorization()
    private val registration=Mutex()
    private val configuration=Mutex()
    // Once a background change needs provider reconciliation, a concurrent manual-only
    // configure must not silently drop it merely because both its own states are off.
    private data class RegistrationRepair(val grant: String, val revision: Long, val zone: String)
    private var unsupportedActivityRepair: RegistrationRepair? = null // guarded by registration
    private val pendingRegistrationRevision = java.util.concurrent.atomic.AtomicLong(-1L)
    internal val stillConfigFence = StillConfigFence()
    @Volatile private var stillOwner: StillOwner? = null
    private val sensorOwner = Mutex()
    internal val manual = MutableStateFlow(false)
    internal suspend fun <T> manualSession(usesSensor: Boolean, block: suspend () -> T): T {
        if (!usesSensor) return block()
        check(manual.compareAndSet(false,true))
        StillNapOwner.reset(SleepReason.MANUAL_BUSY)
        try { return sensorOwner.withLock { block() } }
        finally { manual.value = false }
    }
    internal suspend fun backgroundSession(block: suspend () -> Unit) {
        sensorOwner.withLock { if (!manual.value) block() }
    }
    /** A foreground request wins immediately, even if the sensor emits no events. */
    internal suspend fun interruptibleStillWindow(canContinue: suspend () -> Boolean,
        fastContinue: (() -> Boolean)? = null, sample: suspend () -> Unit) = coroutineScope {
        if (manual.value || fastContinue?.invoke() == false || !canContinue()) return@coroutineScope
        val manualRequest = async(start = CoroutineStart.UNDISPATCHED) { manual.first { it } }
        val revoked = async {
            while (true) { delay(1000); if (!canContinue()) break }
        }
        // SQL policy polling can block behind a writer. Observe local revoke,
        // permission and power independently so silent sensors still cancel.
        val fastRevoked = fastContinue?.let { gate -> async {
            while (true) { delay(1000); if (!gate()) break }
        } }
        val sampling = launch { backgroundSession(sample) }
        try {
            select<Unit> {
                manualRequest.onAwait { }
                revoked.onAwait { }
                if (fastRevoked != null) fastRevoked.onAwait { }
                sampling.onJoin { }
            }
        } finally {
            sampling.cancel(); manualRequest.cancel(); revoked.cancel(); fastRevoked?.cancel()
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
    private const val STILL_DEDUP_MS = 480_000L
    private const val STILL_PREFS = "loxis_health_sched_v1"
    private const val KEY_LAST_STILL_ATTEMPT = "lastStillAttemptMs"
    private const val KEY_REASON = "lastStillReason"
    private const val KEY_STILL_PLAN = "stillDueV2"
    private const val KEY_ACTIVE_STILL = "activeStillGeneration"
    private const val KEY_STILL_STARTED = "activeStillStarted"
    private const val KEY_STILL_ARMED = "stillArmedGeneration"
    private const val KEY_STILL_RETIRED = "stillRetiredAlarmGeneration"
    private const val KEY_STILL_FAILURE = "stillDeliveryFailure"
    private const val KEY_STILL_FAILURE_AT = "stillDeliveryFailureAt"
    internal const val EXTRA_STILL_GENERATION = "stillGeneration"
    // A JobService may be dispatching a just-claimed occurrence while ensure/retry
    // installs its successor. Never cancel that job from inside its own dispatch.
    private var dispatchingStillJob: Int? = null
    // PendingJob need not be visible while its callback is already dispatched.
    private val deliveringStillJobs = mutableMapOf<Int, String>()
    private const val KEY_LAST_PASSIVE_FLUSH_MS = "lastPassiveFlushMs"
    internal const val PASSIVE_FLUSH_INTERVAL_MS = 15L * 60_000L
    internal const val PERIODIC_SPOT_INTERVAL_MS = 4L * 60 * 60_000L
    internal const val PERIODIC_SPOT_RETRY_MS = 20L * 60_000L
    internal fun isPeriodicSpotDue(lastSuccessMs: Long, lastAttemptMs: Long, nowMs: Long): Boolean {
        val successDue = lastSuccessMs <= 0L || nowMs - lastSuccessMs !in 0L until PERIODIC_SPOT_INTERVAL_MS
        val retryDue = lastAttemptMs <= 0L || nowMs - lastAttemptMs !in 0L until PERIODIC_SPOT_RETRY_MS
        return successDue && retryDue
    }
    private val scheduleLock = Any()
    internal fun lastStillCheck(c: Context): Pair<Long, String>? {
        val p = schedPrefs(c)
        p.getString(KEY_STILL_FAILURE, null)?.let { issue ->
            val at = p.getLong(KEY_STILL_FAILURE_AT, 0L)
            if (at > 0L) {
                // Older versions stored the English message instead of a status code.
                val delayed = issue == "delayed" || issue == "Automatic check delayed; routine repair scheduled."
                return at to c.getString(if (delayed) R.string.hw_check_delayed else R.string.hw_check_retry)
            }
        }
        val time = p.getLong(KEY_LAST_STILL_ATTEMPT, 0L).takeIf { it > 0 } ?: return null
        val reason = StillResult.entries.find { it.name == p.getString(KEY_REASON, "") }
        val clock = stillClock(c)
        val plan = readStillPlan(c)
        val expired = plan == null || !plan.sameBoot(clock) || clock.elapsed - plan.createdElapsed > 115_000L
        val result = if (reason == StillResult.IN_PROGRESS && expired) StillResult.INTERRUPTED else reason
        return time to c.getString(result?.labelRes ?: R.string.health_feature_unavailable)
    }
    internal fun reportStill(c: Context, generation: String, reason: StillResult,
                             fault: ((StillDue) -> StillArmed)? = null,
                             owner: StillOwner? = null) {
        if (owner != null && reason != StillResult.SAVED) {
            val resetReason = when (reason) {
                StillResult.BUSY -> SleepReason.MANUAL_BUSY
                StillResult.PERMISSION -> SleepReason.NO_ACTIVITY_GRANT
                StillResult.PAUSED -> SleepReason.PAUSED
                StillResult.NIGHT -> SleepReason.ALREADY_RUNNING
                StillResult.POWER -> if (c.getSystemService(PowerManager::class.java).isPowerSaveMode)
                    SleepReason.POWER_SAVE else SleepReason.LOW_BATTERY
                else -> SleepReason.NO_CONTACT_HR
            }
            StillNapOwner.reject(StillNapOwner.generation(), resetReason) { stillOwnerCurrent(c, owner) }
        }
        synchronized(scheduleLock) {
            val p = schedPrefs(c)
            if (generation != p.getString(KEY_ACTIVE_STILL, null)) return@synchronized
            // A previously owned sampling task may finish after configure began. Its
            // completion cannot replace the fresh plan with an old NOT_STILL retry.
            val outcome = if (owner != null && !stillOwnerCurrent(c,owner)) StillResult.INTERRUPTED else reason
            if (stillOwner?.generation == generation) stillOwner = null
            val edit = p.edit().putString(KEY_REASON, outcome.name)
                .remove(KEY_ACTIVE_STILL).remove(KEY_STILL_STARTED)
            val previous = readStillPlan(c)
            val repair = if (outcome == StillResult.NOT_STILL && previous != null) ensureRoutineJob(c, true) else false
            val retry = if (outcome == StillResult.NOT_STILL && previous != null && repair) {
                val clock = stillClock(c)
                StillDue.create(clock, STILL_RETRY_NOT_STILL_MS, nextStillJob(previous.jobId))
                    .also {
                        rememberRetiredAlarm(c, edit, previous.generation)
                        edit.putString(KEY_STILL_PLAN, it.encode()).remove(KEY_STILL_ARMED)
                    }
            } else null
            if (edit.commit()) {
                StillAudit.count("outcome_" + outcome.name)
                if (retry != null) armStill(c, retry, repairAvailable = repair, fault = fault)
                else if (outcome == StillResult.NOT_STILL && previous != null && !repair)
                    recordDeliveryFailure(c, "retry")
            }
        }
    }
    internal fun nextStillDue(last: Long, now: Long): Long =
        if (last <= 0L || last > now || now-last >= STILL_INTERVAL_MS) now else last + STILL_INTERVAL_MS
    internal fun activityGranted(c:Context)=ActivityGrantFence.current(c)!=null
    internal fun sensorsGranted(c:Context) = HealthPermissions.nextHeartGrant(c) == null

    private fun schedPrefs(c: Context) = c.applicationContext.getSharedPreferences(STILL_PREFS, Context.MODE_PRIVATE)
    internal fun shouldRunStillAttempt(lastAttemptMs: Long, nowMs: Long, dedupMs: Long = STILL_DEDUP_MS): Boolean =
        lastAttemptMs <= 0L || nowMs - lastAttemptMs !in 0L until dedupMs

    private data class AppliedConfiguration(val next: HealthSettings, val rawDenied: Boolean)

    /** Local settings screen only. Never requests or grants OS permissions. */
    suspend fun configure(context:Context, settings:HealthSettings):String =
        configure(context,settings,afterPublication={},onReconcile={})

    internal suspend fun configure(context:Context, settings:HealthSettings,
        afterPublication: suspend () -> Unit, onReconcile: () -> Unit):String {
        val c = context.applicationContext
        stillConfigFence.begin()
        val applied = try {
            withContext(Dispatchers.IO) {
                configuration.withLock {
                    val store=HealthRecordStore(c)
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
                        sleepV2=settings.sleepV2 && settings.overnight,
                        nightTemperature=settings.nightTemperature && settings.overnight && settings.sleepV2,
                        shareNightTemperature=settings.nightTemperatureSharing) else HealthSettings()
                    if (next != previous) StillNapOwner.reset(SleepReason.CONSENT_CHANGED)
                    store.configure(next,System.currentTimeMillis())
                    workoutAuthorization.settingsCommitted(previous.enabled, next.enabled)
                    changes.value+=1
                    if (previous.background || next.background || pendingRegistrationRevision.get() >= 0L)
                        pendingRegistrationRevision.set(changes.value)
                    if(previous!=next) c.stopService(Intent(c,OvernightService::class.java))
                    if(!next.enabled) {
                        c.stopService(Intent(c,com.gw7.netbridge.health.measure.SweatLossService::class.java))
                        c.stopService(Intent(c,com.gw7.netbridge.health.activity.WorkoutService::class.java))
                        com.gw7.netbridge.health.activity.DailyActivityTracker.clear(c)
                        com.gw7.netbridge.health.sensors.DaylightTracker.clear(c)
                        com.gw7.netbridge.health.sensors.WatchHealthCapabilities.clearPublishedCache(c)
                    } else if (!next.passive) {
                        com.gw7.netbridge.health.activity.DailyActivityTracker.clear(c)
                    }
                    configureScheduleLocked(c,next)
                    AppliedConfiguration(next,rawDenied)
                }
            }
        } finally { stillConfigFence.end() }
        // Never hold configuration while acquiring registration or waiting for HS.
        // Reconcile reads current durable settings again, not the earlier applied object.
        afterPublication()
        val report=if(pendingRegistrationRevision.get() < 0L) when {
            applied.next.background -> "Health settings saved."
            applied.next.enabled -> "Local collection enabled; background monitoring off."
            else -> "Local health data cleared. Collection off."
        } else {
            onReconcile()
            reconcile(c)
        }
        return if(applied.rawDenied) "$report Raw PPG is unavailable." else report
    }

    internal suspend fun shouldRun(c:Context, s:HealthSettings, store:HealthRecordStore, now:Long):Boolean {
        val platform = HealthPlatformClient(c)
        val blocked = if (s.sleepV2) platform.sleepV2PolicyBlocked() else platform.policyBlocked()
        if(!s.enabled || !s.overnight || (if (s.sleepV2) sleepPowerPaused(c) else powerPaused(c)) || blocked) return false
        if (s.scheduleStartHour == null && !activityGranted(c)) return false
        return sensorsGranted(c) && store.scheduledNightAllowed(s, now, requireAuthorizedActivity = true)
    }
    /** Only the time/observed activity transition, never permission, power or consent. */
    internal suspend fun inNightWindow(s: HealthSettings, store: HealthRecordStore, now: Long): Boolean {
        if (s.scheduleStartHour != null) return s.insideSchedule(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).hour)
        val since = store.asleepSince() ?: return false
        return since >= now - SystemClock.elapsedRealtime() && now - since in 0 until 12L * 60 * 60_000
    }
    /** Shared gate for the scheduler, registration, and the callback-independent
     * PRE guard. It never grants permissions or affects a consented active night. */
    internal suspend fun preEligibility(c: Context, s: HealthSettings, store: HealthRecordStore,
                                         now: Long): PreEligibility {
        if (!s.enabled || !s.overnight || !s.sleepV2) return PreEligibility.DISABLED
        if (manual.value) return PreEligibility.MANUAL
        if (sleepPowerPaused(c) || c.getSystemService(android.os.BatteryManager::class.java).isCharging)
            return PreEligibility.POWER
        if (!sensorsGranted(c) || HealthPlatformClient(c).sleepV2PolicyBlocked() ||
            (s.scheduleStartHour == null && !activityGranted(c))) return PreEligibility.PERMISSION
        return store.preEligibility(s, now)
    }

    internal suspend fun continuousAllowed(c: Context, s: HealthSettings, store: HealthRecordStore,
                                           now: Long): Boolean =
        s.continuous && !powerPaused(c) && sensorsGranted(c) &&
            !HealthPlatformClient(c).policyBlocked() && !store.paused(now)

    internal suspend fun overnightAllowed(c: Context, s: HealthSettings, store: HealthRecordStore,
                                          now: Long, mode: AutomaticSleepMode? = null): Boolean {
        val platform = HealthPlatformClient(c)
        val blocked = if (s.sleepV2) platform.sleepV2PolicyBlocked() else platform.policyBlocked()
        return s.enabled && s.overnight &&
            !(if (s.sleepV2) sleepPowerPaused(c) else powerPaused(c)) && sensorsGranted(c) &&
            !blocked && !store.paused(now) &&
            (s.scheduleStartHour != null && mode != AutomaticSleepMode.WHS_DAYTIME_NAP || activityGranted(c))
    }

    internal suspend fun updateOvernight(c: Context): Boolean =
        requestOvernight(c) != OvernightRequest.REJECTED

    internal suspend fun requestOvernight(c: Context, requiredMode: AutomaticSleepMode? = null,
        mayRequest: () -> Boolean = { true }): OvernightRequest {
        val store=HealthRecordStore(c)
        val s=store.settings()
        if (!mayRequest()) return OvernightRequest.REJECTED
        val now=System.currentTimeMillis()
        val chargingV2 = s.sleepV2 && c.getSystemService(android.os.BatteryManager::class.java).isCharging
        val mode = if (!chargingV2 && overnightAllowed(c, s, store, now))
            store.automaticSleepMode(s, now) else null
        if (requiredMode != null && mode != requiredMode) return OvernightRequest.REJECTED
        if (!mayRequest()) return OvernightRequest.REJECTED
        val night = mode != null
        val permitted = overnightAllowed(c, s, store, now, OvernightService.admittedMode)
        // Keep an active V2 session through short awake events; its own state
        // machine enforces the tail and immediately honours revocation.
        if (permitted && s.sleepV2 && OvernightService.sleeping) return OvernightRequest.ALREADY_ACTIVE
        val pre = !night && preEligibility(c, s, store, now) == PreEligibility.READY
        val run=night || pre || continuousAllowed(c, s, store, now)
        val intent=Intent(c,OvernightService::class.java)
        if (!run) {
            if (s.overnight) SleepDiagnostics.logSleepAdmission(null, when {
                chargingV2 -> SleepReason.CHARGING
                !s.sleepV2 && c.getSystemService(PowerManager::class.java).isPowerSaveMode -> SleepReason.POWER_SAVE
                if (s.sleepV2) sleepPowerPaused(c) else powerPaused(c) -> SleepReason.LOW_BATTERY
                store.paused(now) -> SleepReason.PAUSED
                PendingPreWake.current() != null || store.holdingWake(now) -> SleepReason.WAKE_FENCE
                s.whsActivityDesired && !activityGranted(c) -> SleepReason.NO_ACTIVITY_GRANT
                !sensorsGranted(c) -> SleepReason.NO_BODY_GRANT
                else -> SleepReason.NO_SLEEP_PROOF
            })
            if (!mayRequest()) return OvernightRequest.REJECTED
            if (OvernightService.running) {
                // An ordinary idle snapshot cannot stop a newly accepted bed
                // or ASLEEP session between this check and Android delivery.
                try { c.startService(intent.setAction(OvernightService.ACTION_CHECK_IDLE)) }
                catch (_: IllegalStateException) {} catch (_: SecurityException) {}
            }
            return OvernightRequest.REJECTED
        }
        if (!mayRequest()) return OvernightRequest.REJECTED
        return try {
            val started = c.startForegroundService(intent.putExtra("night",night).putExtra("pre",pre)) != null && night
            if (started) SleepDiagnostics.logSleepAdmission(mode, SleepReason.START_REQUESTED)
            else if (night) SleepDiagnostics.logSleepAdmission(mode, SleepReason.FGS_DENIED)
            if (started) OvernightRequest.START_REQUESTED else OvernightRequest.REJECTED
        } catch (_: IllegalStateException) {
            SleepDiagnostics.logSleepAdmission(mode, SleepReason.FGS_DENIED)
            OvernightRequest.REJECTED
        } catch (_: SecurityException) {
            SleepDiagnostics.logSleepAdmission(mode, SleepReason.FGS_DENIED)
            OvernightRequest.REJECTED
        }
    }

    private val passiveReads = PassiveFlushRequests<StepAccessScope>(
        CoroutineScope(SupervisorJob() + Dispatchers.IO), SystemClock::elapsedRealtime)
    internal fun passiveFlushInProgress(): Boolean = passiveReads.inProviderFlush()

    /** Explicit requests and wake checks may join the same bounded HS operation. Its success
     * means that the HS Future completed, not that a fresh datapoint was received. */
    suspend fun flushPassive(c: Context): Boolean = flushPassive(c, PassiveFlushReason.MANUAL)

    @Suppress("UNUSED_PARAMETER") // Reasons share the identical physical operation after any periodic claim.
    internal suspend fun flushPassive(c: Context, reason: PassiveFlushReason,
        allowed: () -> Boolean = { true }): Boolean =
        withContext(Dispatchers.IO) {
            if (!allowed()) return@withContext false
            val app = c.applicationContext
            val store = HealthRecordStore(app)
            val identity = store.passiveAccessScope() ?: return@withContext false
            passiveReads.request(identity, stillAllowed = { store.passiveAccessScope() == identity },
                flushProvider = { eligible ->
                    withTimeoutOrNull(5_000L) {
                        if (!eligible()) return@withTimeoutOrNull false
                        val future = HealthServices.getClient(app).passiveMonitoringClient.flushAsync()
                        try {
                            runInterruptible { future.get(4, TimeUnit.SECONDS) }
                            true
                        } finally {
                            if (!future.isDone) future.cancel(false)
                        }
                    } == true
                },
                refreshCounter = { eligible -> StepCounterSnapshot.refresh(app,eligible); Unit },
                allowed = allowed)
        }

    /** All periodic owners share one claim; manual/wake/sync callers retain their explicit
     * semantics. The persisted elapsed clock is scoped to boot and consent. */
    internal suspend fun flushPassiveIfDue(c: Context, nowMs: Long = System.currentTimeMillis(),
        allowed: () -> Boolean = { true }): Boolean {
        if (!allowed()) return false
        val app = c.applicationContext
        val identity = HealthRecordStore(app).passiveAccessScope() ?: return false
        val elapsed = SystemClock.elapsedRealtime()
        if (!allowed()) return false
        val due = synchronized(scheduleLock) {
            if (!allowed()) return@synchronized false
            val p = schedPrefs(app)
            val last = p.getLong("lastPassiveFlushElapsed", -1L)
            val same = p.getInt("lastPassiveFlushBoot", Int.MIN_VALUE) == identity.boot &&
                p.getString("lastPassiveFlushConsent",null) == identity.consent
            if (same && last >= 0 && elapsed - last in 0L until PASSIVE_FLUSH_INTERVAL_MS) false
            else {
                p.edit().putLong(KEY_LAST_PASSIVE_FLUSH_MS,nowMs)
                    .putLong("lastPassiveFlushElapsed",elapsed).putInt("lastPassiveFlushBoot",identity.boot)
                    .putString("lastPassiveFlushConsent",identity.consent).apply()
                true
            }
        }
        return if (due && allowed()) flushPassive(app, PassiveFlushReason.PERIODIC,allowed) else false
    }

    private enum class SchedulePublication { FULL, REPAIR, RECONCILE }
    private data class ScheduleSnapshot(val settings: HealthSettings, val token: Long, val revision: Long)

    /** Read may suspend behind SQLite. Only publish if this exact configuration
     * fence still owns the read after acquiring the same mutex as configure.
     * A configure that begins after this check publishes its new settings later;
     * one that began before the check invalidates the snapshot. No HS in this lock. */
    private suspend fun publishCurrentSchedule(c: Context, mode: SchedulePublication,
        afterRead: suspend (HealthSettings) -> Unit = {}): ScheduleSnapshot? {
        val token = stillConfigFence.snapshot() ?: return null
        val settings = HealthRecordStore(c).settings()
        afterRead(settings)
        return configuration.withLock {
            if (!stillConfigFence.valid(token)) return@withLock null
            when (mode) {
                SchedulePublication.FULL -> configureScheduleLocked(c, settings)
                SchedulePublication.REPAIR -> ensureStillScheduled(c,settings,repairOnly=true)
                SchedulePublication.RECONCILE -> ensureStillScheduled(c,settings)
            }
            ScheduleSnapshot(settings,token,consentRevision.value)
        }
    }

    /** Only register supported delta types; daily cumulative values use a persistent delta baseline.
     * Keep configuration/schedule publication outside registration: no opposite lock order.
     * Open a passive-registration evidence epoch only for a real provider registration. */
    internal suspend fun reconcile(c: Context, forceRegistration: Boolean = false, repairOnly: Boolean = false,
        passiveClient: (Context) -> PassiveMonitoringClient = { HealthServices.getClient(it).passiveMonitoringClient }
    ): String = withContext(Dispatchers.IO) {
        val snapshot = publishCurrentSchedule(c, SchedulePublication.RECONCILE)
            ?: return@withContext "Health settings changed; registration will be reconciled."
        registration.withLock {
            val store=HealthRecordStore(c)
            val s=snapshot.settings
            fun current() = stillConfigFence.valid(snapshot.token)
            fun reconciled() {
                if (current()) pendingRegistrationRevision.compareAndSet(snapshot.revision,-1L)
            }
            val changed = "Health settings changed; registration will be reconciled."
            if (!current()) return@withLock changed
            val activity=activityGranted(c); val body=sensorsGranted(c)
            val repair = ActivityGrantFence.current(c)?.let {
                RegistrationRepair(it.token, snapshot.revision, ZoneId.systemDefault().id)
            }
            if (repairOnly && (repair == null || unsupportedActivityRepair == repair ||
                    store.hasCurrentActivityRegistration())) {
                updateOvernight(c)
                return@withLock changed
            }
            if (unsupportedActivityRepair == repair) unsupportedActivityRepair = null
            val night=updateOvernight(c)
            if (!current()) return@withLock changed
            var clearProvider: (() -> Unit)? = null
            var providerClearAttempted = false
            var asleepSupported = false
            var watchActivity = false
            var result = WhsRegistrationResult.FAILED
            try {
                val client = passiveClient(c)
                clearProvider = { client.clearPassiveListenerServiceAsync().get(12,TimeUnit.SECONDS); Unit }
                suspend fun clearRegistration() {
                    store.clearPassiveRegistration()
                    providerClearAttempted = true
                    clearProvider?.invoke()
                }
                if(!s.enabled || (!s.passive && !s.overnight)) {
                    clearRegistration()
                    result = WhsRegistrationResult.CLEARED
                    reconciled()
                    return@withLock if(s.enabled) when {
                        !s.background -> "Background monitoring off."
                        powerPaused(c) -> "Paused by Power saving mode"
                        !body -> "Allow background sensor access."
                        else -> "Measurement settings saved."
                    } else "Local health data cleared. Collection off."
                }
                val caps=client.getCapabilitiesAsync().get(12,TimeUnit.SECONDS)
                if (!current()) return@withLock changed
                val supported=caps.supportedDataTypesPassiveMonitoring
                val requested= mutableSetOf<DataType<*,*>>()
                if(activity && s.passive) {
                    // Prefer the cumulative snapshot to populate today on the first callback.
                    // Subscribe to one feed only. The store handles transitions and replay.
                    val pairs=listOf(DataType.STEPS_DAILY to DataType.STEPS,DataType.DISTANCE_DAILY to DataType.DISTANCE,
                        DataType.FLOORS_DAILY to DataType.FLOORS,DataType.CALORIES_DAILY to DataType.CALORIES,
                        DataType.ELEVATION_GAIN_DAILY to DataType.ELEVATION_GAIN)
                    pairs.forEach { (preferred,fallback) ->
                        if (preferred in supported) requested.add(preferred)
                        else if (fallback in supported) requested.add(fallback)
                    }
                }
                asleepSupported = UserActivityState.USER_ACTIVITY_ASLEEP in caps.supportedUserActivityStates
                watchActivity = activity && asleepSupported && s.whsActivityDesired
                val registered=requested.isNotEmpty() || watchActivity
            if (s.enabled && s.passive) {
                com.gw7.netbridge.health.activity.DailyActivityTracker.flushCompletedDays(c, store)
            }
            com.gw7.netbridge.health.sensors.DaylightTracker.startIfEnabled(c)
            runCatching { com.gw7.netbridge.health.sensors.WatchHealthCapabilities.publishIfChanged(c, HealthPlatformClient(c), store, passiveSnapshot = caps) }
                val routes = passiveRegistrationKinds(requested)
                if (registered && !forceRegistration && store.matchingCurrentPassiveRegistration(watchActivity, routes)) {
                    result = WhsRegistrationResult.REUSED
                } else if(registered) {
                    val config=PassiveListenerConfig.builder().setDataTypes(requested).setShouldUserActivityInfoBeRequested(watchActivity).build()
                    val token=store.beginPassiveRegistration()
                    if (token == null || !current()) {
                        clearRegistration()
                        return@withLock changed
                    }
                    val issuedElapsed = SystemClock.elapsedRealtime()
                    client.setPassiveListenerServiceAsync(HealthPassiveService::class.java,config).get(12,TimeUnit.SECONDS)
                    if (!current() || !store.commitPassiveRegistration(token, watchActivity, requested.isNotEmpty(),
                            routes, issuedElapsed) || !current()) {
                        clearRegistration()
                        return@withLock changed
                    }
                    result = WhsRegistrationResult.REGISTERED
                } else {
                    clearRegistration()
                    result = when {
                        !activity -> WhsRegistrationResult.NO_ACTIVITY_GRANT
                        !asleepSupported && s.whsActivityDesired -> WhsRegistrationResult.UNSUPPORTED_ASLEEP
                        else -> WhsRegistrationResult.CLEARED
                    }
                }
                if (current() && s.whsActivityDesired && !asleepSupported) unsupportedActivityRepair = repair
                reconciled()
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
            } catch(e:CancellationException){
                // Never leave an in-flight/uncertain registration authorized after cancellation.
                withContext(NonCancellable) { runCatching { store.clearPassiveRegistration() } }
                throw e
            } catch(_:Exception) {
                runCatching { store.clearPassiveRegistration() }
                if (!providerClearAttempted) runCatching { clearProvider?.invoke() }
                if(!s.enabled) "Collection off. Local health data cleared; passive listener cleanup unconfirmed."
                else "Passive registration unavailable. Check Health Services and permissions."
            } finally {
                SleepDiagnostics.logWhsReconcile(activity, body, asleepSupported, watchActivity, result)
            }
        }
    }
    internal fun stillClock(c: Context) = StillClock(SystemClock.elapsedRealtime(), System.currentTimeMillis(),
        runCatching { Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1))

    internal fun readStillPlan(c: Context): StillDue? =
        StillDue.decode(schedPrefs(c).getString(KEY_STILL_PLAN, null))
            ?.takeIf { it.jobId == STILL_JOB || it.jobId == STILL_NEXT }

    // Extras alone do not form a PendingIntent identity. An already queued delivery
    // must keep its original generation even when the next occurrence is armed.
    private fun stillAlarmIntent(c: Context, generation: String?, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(c.applicationContext, STILL_ALARM_REQUEST,
            Intent(c.applicationContext, HealthBootReceiver::class.java).setAction(ACTION_STILL_ALARM).apply {
                if (generation != null) {
                    data = Uri.parse("loxis-health://still/$generation")
                    putExtra(EXTRA_STILL_GENERATION, generation)
                }
            }, PendingIntent.FLAG_IMMUTABLE or flags)

    private fun cancelStillAlarm(c: Context, generation: String?) {
        runCatching {
            val old = stillAlarmIntent(c, generation, PendingIntent.FLAG_NO_CREATE) ?: return
            c.getSystemService(AlarmManager::class.java).cancel(old)
            old.cancel()
        }
    }

    private fun nextStillJob(previous: Int): Int {
        val other = if (previous == STILL_JOB) STILL_NEXT else STILL_JOB
        return if (other == dispatchingStillJob) previous else other
    }

    /** Independent, persisted, non-wakeup repair on the existing 15-minute routine job.
     * Install it before publishing a new due. Boot/UI also repair explicit failures.
     * No separate periodic WAKEUP is introduced. */
    private fun ensureRoutineJob(c: Context, required: Boolean): Boolean = runCatching {
        val jobs = c.getSystemService(JobScheduler::class.java)
        if (!required) { jobs.cancel(SCHEDULE_JOB); return@runCatching true }
        val existing = jobs.getPendingJob(SCHEDULE_JOB)
        if (existing?.isPeriodic == true && existing.isPersisted) return@runCatching true
        jobs.schedule(JobInfo.Builder(SCHEDULE_JOB, ComponentName(c, HealthRegistrationJob::class.java))
            .setPeriodic(15 * 60_000L).setPersisted(true).build()) == JobScheduler.RESULT_SUCCESS
    }.getOrDefault(false)

    private fun jobProven(c: Context, plan: StillDue) =
        deliveringStillJobs[plan.jobId] == plan.generation || runCatching {
            c.getSystemService(JobScheduler::class.java).getPendingJob(plan.jobId)
                ?.extras?.getString(EXTRA_STILL_GENERATION) == plan.generation
        }.getOrDefault(false)

    // Preserve the immediate predecessor in durable state across commit/arm/process death.
    // A predecessor older than that was already stale; cancelling it cannot consume a live due.
    private fun rememberRetiredAlarm(c: Context, edit: android.content.SharedPreferences.Editor, generation: String) {
        schedPrefs(c).getString(KEY_STILL_RETIRED, null)?.takeIf { it != generation }?.let {
            cancelStillAlarm(c, it)
        }
        edit.putString(KEY_STILL_RETIRED, generation)
    }

    private fun recordDeliveryFailure(c: Context, message: String) {
        schedPrefs(c).edit().putString(KEY_STILL_FAILURE, message)
            .putLong(KEY_STILL_FAILURE_AT, System.currentTimeMillis()).commit()
    }

    internal fun stillAlarmType(sleeping: Boolean): Int =
        if (sleeping) AlarmManager.ELAPSED_REALTIME else AlarmManager.ELAPSED_REALTIME_WAKEUP

    private fun armStillAlarm(c: Context, plan: StillDue, triggerElapsed: Long, sleeping: Boolean): Boolean {
        val alarm = checkNotNull(stillAlarmIntent(c, plan.generation, 0))
        c.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            stillAlarmType(sleeping), triggerElapsed, alarm)
        return true
    }

    // Alarm type only takes effect at submission. On an actual sleep/wake transition,
    // replace the current occurrence's alarm using the SAME PendingIntent and due.
    // Do not consume a generation, change the independent job, or invalidate an owner.
    internal fun rearmStillAlarmForSleepState(c: Context,
                                            currentSleeping: () -> Boolean = { OvernightService.sleeping }): Unit =
        synchronized(scheduleLock) {
            val plan = readStillPlan(c) ?: return@synchronized
            val clock = stillClock(c)
            if (!plan.sameBoot(clock)) return@synchronized
            try {
                armStillAlarm(c, plan, clock.elapsed + plan.delay(clock), currentSleeping())
            } catch (_: Exception) {
                // Keep the persisted occurrence and recovery job. Periodic repair will
                // retry the submission under the then-current sleep state.
                recordDeliveryFailure(c, "retry")
            }
        }

    // A single persisted occurrence uses the inexact alarm and independent backup.
    // Persist proof only after at least one channel accepts; the routine job repairs
    // a missing proof/trigger after process death or OS submission failure.
    private fun armStill(c: Context, plan: StillDue, repairAvailable: Boolean,
                         fault: ((StillDue) -> StillArmed)? = null): StillArmed {
        val clock = stillClock(c)
        val delay = plan.delay(clock)
        StillAudit.count("armCalls")
        val jobs = c.getSystemService(JobScheduler::class.java)
        val armed = fault?.invoke(plan) ?: armStillChannels(
            alarm = { armStillAlarm(c, plan, clock.elapsed + delay, OvernightService.sleeping) },
            job = {
                jobProven(c, plan) || jobs.schedule(
                    JobInfo.Builder(plan.jobId, ComponentName(c, HealthRegistrationJob::class.java))
                        .setExtras(PersistableBundle().apply { putString(EXTRA_STILL_GENERATION, plan.generation) })
                        .setMinimumLatency(delay + 60_000L).setOverrideDeadline(delay + 180_000L).build()
                ) == JobScheduler.RESULT_SUCCESS
            }
        )
        StillAudit.count(if (armed.alarm) "alarmArmed" else "alarmArmFailure")
        StillAudit.count(if (armed.job) "jobArmed" else "jobArmFailure")
        val p = schedPrefs(c)
        if (!armed.accepted) {
            p.edit().remove(KEY_STILL_ARMED).commit()
            recordDeliveryFailure(c, if (repairAvailable)
                "delayed"
            else "retry")
            return armed
        }
        val proof = p.edit().putString(KEY_STILL_ARMED, plan.generation)
        if (repairAvailable) proof.remove(KEY_STILL_FAILURE).remove(KEY_STILL_FAILURE_AT)
        else proof.putString(KEY_STILL_FAILURE, "retry")
            .putLong(KEY_STILL_FAILURE_AT, System.currentTimeMillis())
        proof.commit()
        // Keep an old trigger until its successor is accepted; old callbacks remain
        // generation-checked and cannot measure. A pending receipt survives a kill.
        p.getString(KEY_STILL_RETIRED, null)?.let { old ->
            if (old != plan.generation) cancelStillAlarm(c, old)
            p.edit().remove(KEY_STILL_RETIRED).commit()
        }
        val other = if (plan.jobId == STILL_JOB) STILL_NEXT else STILL_JOB
        if (other != dispatchingStillJob) runCatching { jobs.cancel(other) }
        return armed
    }

    private fun cancelStill(c: Context) = synchronized(scheduleLock) {
        val jobs = c.getSystemService(JobScheduler::class.java)
        val plan = readStillPlan(c)
        val retired = schedPrefs(c).getString(KEY_STILL_RETIRED, null)
        stillOwner = null
        // Commit invalidation before cancelling OS deliveries; an already queued
        // callback must see no current generation. Preserve unrelated passive state.
        if (!schedPrefs(c).edit().remove(KEY_STILL_PLAN).remove(KEY_LAST_STILL_ATTEMPT)
                .remove(KEY_REASON).remove(KEY_ACTIVE_STILL).remove(KEY_STILL_STARTED)
                .remove(KEY_STILL_ARMED).remove(KEY_STILL_RETIRED).remove(KEY_STILL_FAILURE).remove(KEY_STILL_FAILURE_AT).commit())
            StillAudit.count("cancelPersistFailure")
        // Even if persistent storage fails, stop the running sensor service on revoke.
        jobs.cancel(STILL_JOB)
        jobs.cancel(STILL_NEXT)
        plan?.let { cancelStillAlarm(c, it.generation) }
        retired?.let { cancelStillAlarm(c, it) }
        cancelStillAlarm(c, null) // legacy PendingIntent, if present
        c.stopService(Intent(c, StillHeartService::class.java))
        Unit
    }

    internal fun ensureStillScheduled(c: Context, s: HealthSettings, repairOnly: Boolean = false,
                                      fault: ((StillDue) -> StillArmed)? = null) = synchronized(scheduleLock) {
        // When called from SCHEDULE_JOB, that persisted periodic job is already alive.
        val required = s.enabled && (s.checkStill || s.overnight || s.continuous)
        val repair = if (repairOnly && required) true else ensureRoutineJob(c, required)
        if (!s.checkStill) { cancelStill(c); return@synchronized }
        val clock = stillClock(c)
        val p = schedPrefs(c)
        val old = readStillPlan(c)
        val permissionRestored = p.getString(KEY_REASON, "") == StillResult.PERMISSION.name && sensorsGranted(c)
        if (old != null && old.sameBoot(clock) && !permissionRestored) {
            if (repairOnly && p.getString(KEY_STILL_ARMED, null) == old.generation &&
                jobProven(c, old) && p.getString(KEY_STILL_FAILURE, null) == null &&
                p.getString(KEY_STILL_RETIRED, null) == null) return@synchronized
            armStill(c, old, repair, fault)
            return@synchronized
        }
        if (!repair) {
            recordDeliveryFailure(c, "retry")
            return@synchronized
        }
        val last = p.getLong(KEY_LAST_STILL_ATTEMPT, 0L)
        val delay = when {
            permissionRestored -> 0L
            old != null -> old.delay(clock) // reboot: recover bounded remaining wall delay
            last <= 0L || last > clock.wall -> 0L
            p.getString(KEY_REASON, "") == StillResult.NOT_STILL.name ->
                (last + STILL_RETRY_NOT_STILL_MS - clock.wall).coerceIn(0L, STILL_RETRY_NOT_STILL_MS)
            else -> nextStillDue(last, clock.wall) - clock.wall
        }
        val plan = StillDue.create(clock, delay, old?.let { nextStillJob(it.jobId) } ?: STILL_JOB)
        val edit = p.edit().putString(KEY_STILL_PLAN, plan.encode()).remove(KEY_STILL_ARMED)
            .remove(KEY_ACTIVE_STILL).remove(KEY_STILL_STARTED)
        old?.let { rememberRetiredAlarm(c, edit, it.generation) }
        if (permissionRestored) edit.remove(KEY_LAST_STILL_ATTEMPT).remove(KEY_REASON)
        else if (p.getString(KEY_REASON, "") == StillResult.IN_PROGRESS.name)
            edit.putString(KEY_REASON, StillResult.INTERRUPTED.name)
        if (!edit.commit()) {
            recordDeliveryFailure(c, "retry")
            return@synchronized
        }
        stillOwner = null
        cancelStillAlarm(c, null)
        armStill(c, plan, repair, fault)
        Unit
    }

    /** Exactly one successful durable claim can dispatch a generation. The independent
     * periodic repair is installed before publishing a successor; no measurement is
     * started if neither successor delivery channel can be accepted. */
    internal fun claimStill(c: Context, generation: String?, deliveringJob: Int? = null,
                            fault: ((StillDue) -> StillArmed)? = null): String? = synchronized(scheduleLock) {
        val old = readStillPlan(c) ?: return@synchronized null
        val clock = stillClock(c)
        if (generation != old.generation || (deliveringJob != null && deliveringJob != old.jobId) || !old.sameBoot(clock)) {
            StillAudit.count("staleClaims")
            return@synchronized null
        }
        val repair = ensureRoutineJob(c, true)
        if (!repair) {
            recordDeliveryFailure(c, "retry")
            return@synchronized null
        }
        if (!old.canClaim(generation, clock)) {
            StillAudit.count("earlyClaims")
            armStill(c, old, repair, fault)
            return@synchronized null
        }
        val next = StillDue.create(clock, STILL_INTERVAL_MS, nextStillJob(old.jobId))
        val p = schedPrefs(c)
        val edit = p.edit().putString(KEY_STILL_PLAN, next.encode()).remove(KEY_STILL_ARMED)
            .putLong(KEY_LAST_STILL_ATTEMPT, clock.wall).putString(KEY_REASON, StillResult.IN_PROGRESS.name)
            .putString(KEY_ACTIVE_STILL, old.generation).remove(KEY_STILL_STARTED)
        rememberRetiredAlarm(c, edit, old.generation)
        if (!edit.commit()) {
            recordDeliveryFailure(c, "retry")
            return@synchronized null
        }
        stillOwner = null
        StillAudit.count(if (deliveringJob == null) "claimedAlarmOrUi" else "claimedJob")
        dispatchingStillJob = deliveringJob
        if (!armStill(c, next, repair, fault).accepted) {
            // The successor remains durable; routine repair restores it instead of
            // allowing the old generation to sample twice.
            reportStill(c, old.generation, StillResult.SYSTEM)
            dispatchingStillJob = null
            return@synchronized null
        }
        old.generation
    }

    internal fun finishStillDispatch(jobId: Int?) = synchronized(scheduleLock) {
        if (jobId == dispatchingStillJob) dispatchingStillJob = null
    }

    // A duplicate/delayed start intent cannot restart an owned sensor session.
    internal fun claimStillCapture(c: Context, generation: String): Boolean = synchronized(scheduleLock) {
        val p = schedPrefs(c)
        isStillCaptureCurrent(c, generation) &&
            !p.getBoolean(KEY_STILL_STARTED, false) && p.edit().putBoolean(KEY_STILL_STARTED, true).commit()
    }

    internal fun isStillCaptureCurrent(c: Context, generation: String): Boolean = synchronized(scheduleLock) {
        val plan = readStillPlan(c) ?: return@synchronized false
        val clock = stillClock(c)
        schedPrefs(c).getString(KEY_ACTIVE_STILL, null) == generation && plan.sameBoot(clock) && clock.elapsed < plan.dueElapsed
    }

    internal fun shouldRetryJob(c: Context, jobId: Int, generation: String?): Boolean = synchronized(scheduleLock) {
        if (jobId != STILL_JOB && jobId != STILL_NEXT) return@synchronized true
        val plan = readStillPlan(c) ?: return@synchronized false
        plan.generation == generation && plan.jobId == jobId && plan.sameBoot(stillClock(c))
    }

    internal fun beginJobDelivery(c: Context, jobId: Int, generation: String?): Boolean = synchronized(scheduleLock) {
        if (!shouldRetryJob(c, jobId, generation)) {
            StillAudit.count("staleJobDeliveries")
            return@synchronized false
        }
        if (jobId != STILL_JOB && jobId != STILL_NEXT) return@synchronized true
        StillAudit.count("stillJobDeliveries")
        if (generation == null || deliveringStillJobs[jobId] == generation) return@synchronized false
        deliveringStillJobs[jobId] = generation
        true
    }

    internal fun endJobDelivery(jobId: Int, generation: String?) = synchronized(scheduleLock) {
        if (generation != null && deliveringStillJobs[jobId] == generation)
            deliveringStillJobs.remove(jobId)
        Unit
    }

    private fun configureScheduleLocked(c:Context,s:HealthSettings) {
        val jobs=c.getSystemService(JobScheduler::class.java)
        if(s.enabled) jobs.schedule(JobInfo.Builder(EXPIRY_JOB,ComponentName(c,HealthRegistrationJob::class.java))
            .setPeriodic(DAY).build()) else jobs.cancel(EXPIRY_JOB)
        ensureStillScheduled(c,s)
    }
    internal fun boot(c:Context, reboot:Boolean=false) {
        if (reboot) synchronized(scheduleLock) {
            val p = schedPrefs(c)
            // A reboot also invalidates a persisted occurrence on devices that
            // cannot expose BOOT_COUNT. The registration job restores its due.
            val plan = readStillPlan(c)
            stillOwner = null
            val edit = p.edit().remove(KEY_ACTIVE_STILL).remove(KEY_STILL_STARTED).remove(KEY_STILL_ARMED)
            plan?.let { edit.putString(KEY_STILL_PLAN, it.copy(boot = Int.MIN_VALUE).encode()) }
            if (p.getString(KEY_REASON, "") == StillResult.IN_PROGRESS.name)
                edit.putString(KEY_REASON, StillResult.INTERRUPTED.name)
            edit.commit()
        }
        c.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(BOOT_JOB,
            ComponentName(c,HealthRegistrationJob::class.java)).setMinimumLatency(15_000L).build())
    }
    private suspend fun blocked(c: Context, s: HealthSettings, store: HealthRecordStore, now: Long): StillResult? = when {
        manual.value -> StillResult.BUSY
        !requestedStillTrackers(s).any {
            HealthPermissions.backgroundAllowedFor(c, it, SensorSource.WEAR)
        } -> StillResult.PERMISSION
        powerPaused(c) -> StillResult.POWER
        HealthPlatformClient(c).policyBlocked() -> StillResult.POLICY
        store.paused(now) -> StillResult.PAUSED
        OvernightService.sleeping || (OvernightService.running && shouldRun(c, s, store, now)) -> StillResult.NIGHT
        else -> null
    }

    internal fun stillOwnerCurrent(c: Context, owner: StillOwner): Boolean =
        stillOwner == owner && consentRevision.value == owner.revision &&
            stillConfigFence.valid(owner.configToken) && isStillCaptureCurrent(c, owner.generation)

    internal fun currentStillOwner(c: Context, generation: String): StillOwner? =
        stillOwner?.takeIf { it.generation == generation && stillOwnerCurrent(c,it) }

    // Receiver / JobService only dispatch. Keep the configuration mutex around the
    // short durable claim, never a Health Services flush, sensor shot or SQL read.
    internal suspend fun runStillCheck(c: Context, generation: String?, deliveringJob: Int? = null,
        periodicFlush: suspend (Context, Long, () -> Boolean) -> Boolean =
            { context, now, allowed -> flushPassiveIfDue(context, now, allowed = allowed) }) {
        val app = c.applicationContext
        if (readStillPlan(app)?.generation != generation || generation == null) {
            StillAudit.count("staleDispatches")
            return
        }
        val configToken = stillConfigFence.snapshot() ?: return
        val revision = consentRevision.value
        val caller = currentCoroutineContext().job
        val store = HealthRecordStore(app)
        val s = store.settings()
        if (!s.checkStill || !caller.isActive) return
        val owner = configuration.withLock {
            if (!stillConfigFence.valid(configToken) || revision != consentRevision.value || !caller.isActive)
                return@withLock null
            val claimed = claimStill(app, generation, deliveringJob) ?: return@withLock null
            StillOwner(claimed, revision, configToken).also { stillOwner = it }
        } ?: return
        val claimed = owner.generation
        val allowed = { caller.isActive && stillOwnerCurrent(app, owner) }
        try {
            if (!allowed()) { reportStill(app, claimed, StillResult.INTERRUPTED,owner=owner); return }
            val now = System.currentTimeMillis()
            val stop = blocked(app, s, store, now)
            if (!allowed()) { reportStill(app, claimed, StillResult.INTERRUPTED,owner=owner); return }
            if (stop != null) {
                if ((stop == StillResult.POWER || stop == StillResult.NIGHT) && s.passive && activityGranted(app))
                    periodicFlush(app, now, allowed)
                reportStill(app, claimed, if (allowed()) stop else StillResult.INTERRUPTED,owner=owner)
                return
            }
            val routes = stillRoutes(s, PublicSensorClient(app).getSupportedHealthTrackerTypes()) {
                HealthPermissions.backgroundAllowedFor(app, it, SensorSource.WEAR)
            }
            if (!allowed()) { reportStill(app, claimed, StillResult.INTERRUPTED,owner=owner); return }
            if (routes.failure != null) {
                if (s.passive && activityGranted(app)) periodicFlush(app, now, allowed)
                reportStill(app, claimed, if (allowed()) routes.failure else StillResult.INTERRUPTED,owner=owner)
                return
            }
            if (app.startForegroundService(Intent(app, StillHeartService::class.java)
                    .putExtra(EXTRA_STILL_GENERATION, claimed)) == null)
                reportStill(app, claimed, StillResult.SYSTEM,owner=owner)
            else StillAudit.count("foregroundDispatchAccepted")
        } catch (e: CancellationException) {
            reportStill(app, claimed, StillResult.INTERRUPTED,owner=owner)
            throw e
        } catch (_: IllegalStateException) { reportStill(app, claimed, StillResult.SYSTEM,owner=owner) }
        catch (_: SecurityException) { reportStill(app, claimed, StillResult.PERMISSION,owner=owner) }
        catch (_: Exception) { reportStill(app, claimed, StillResult.SYSTEM,owner=owner) }
        finally { finishStillDispatch(deliveringJob) }
    }

    internal suspend fun runStillIfDue(c: Context) {
        val configToken = stillConfigFence.snapshot() ?: return
        val s = HealthRecordStore(c).settings()
        val plan = configuration.withLock {
            if (!s.checkStill || !stillConfigFence.valid(configToken)) return@withLock null
            ensureStillScheduled(c, s)
            readStillPlan(c)
        } ?: return
        if (plan.canClaim(plan.generation, stillClock(c))) runStillCheck(c, plan.generation)
    }

    internal suspend fun captureStill(c: Context, owner: StillOwner) {
        val generation = owner.generation
        val caller = currentCoroutineContext().job
        val current = { caller.isActive && stillOwnerCurrent(c, owner) }
        val store = HealthRecordStore(c)
        val s = store.settings()
        if (!s.checkStill || !current()) { reportStill(c, generation, StillResult.INTERRUPTED,owner=owner); return }
        val napGeneration = StillNapOwner.beginSample(c, current)
        try {
            captureStillSample(c, owner, store, s, current, napGeneration)
        } finally {
            napGeneration?.let(StillNapOwner::endSample)
        }
    }

    private suspend fun captureStillSample(c: Context, owner: StillOwner, store: HealthRecordStore,
        s: HealthSettings, current: () -> Boolean, napGeneration: Long?) {
        val generation = owner.generation
        val power = c.getSystemService(PowerManager::class.java)
        val stayedScreenOff = java.util.concurrent.atomic.AtomicBoolean(!power.isInteractive)
        val hrSaved = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = java.util.concurrent.atomic.AtomicReference(StillResult.INTERRUPTED)
        val monitor = HeartMonitor(c,store,s)
        val platform = HealthPlatformClient(c)
        fun fastAllowed(): Boolean {
            if (power.isInteractive) stayedScreenOff.set(false)
            val why = when {
                !current() -> StillResult.INTERRUPTED
                manual.value -> StillResult.BUSY
                powerPaused(c) -> StillResult.POWER
                platform.policyBlocked() -> StillResult.POLICY
                OvernightService.sleeping -> StillResult.NIGHT
                !monitor.activeStillRouteGranted() || requestedStillTrackers(s).none {
                    HealthPermissions.backgroundAllowedFor(c, it, SensorSource.WEAR)
                } -> StillResult.PERMISSION
                else -> null
            }
            if (why != null) result.set(why)
            return why == null
        }
        val completed = withTimeoutOrNull(105_000L) {
            interruptibleStillWindow({
                if (!current()) { result.set(StillResult.INTERRUPTED); false }
                else {
                    val stop = blocked(c,s,store,System.currentTimeMillis())
                    if (stop != null) result.set(stop)
                    if (!monitor.activeStillRouteGranted()) result.set(StillResult.PERMISSION)
                    stop == null && monitor.activeStillRouteGranted() && current() && store.settings() == s && current()
                }
            }, fastContinue = ::fastAllowed) {
                result.set(monitor.stillWindow(owner.revision, current) { hrSaved.set(true) })
            }
            true
        }
        val outcome = if (!current()) StillResult.INTERRUPTED
            else if (completed == true) result.get() else StillResult.NO_READING
        try {
            if (napGeneration != null && outcome == StillResult.SAVED && current())
                evaluateStillNap(c, store, s, owner, napGeneration, stayedScreenOff.get(), hrSaved.get(), current)
        } finally {
            reportStill(c, generation, outcome, owner = owner)
        }
    }

    private suspend fun evaluateStillNap(c: Context, store: HealthRecordStore, s: HealthSettings,
        owner: StillOwner, generation: Long, screenOff: Boolean, hrSaved: Boolean, current: () -> Boolean) {
        fun live() = current() && StillNapOwner.isCurrent(generation)
        fun blocked(): SleepReason? {
            val power = c.getSystemService(PowerManager::class.java)
            return when {
                !s.daytimeNapAllowed(java.time.ZonedDateTime.now().hour) ||
                    s.heartRateMode != HeartRateMode.EVERY_10_MIN_STILL || !s.passive -> SleepReason.INELIGIBLE
                !activityGranted(c) -> SleepReason.NO_ACTIVITY_GRANT
                !screenOff || power.isInteractive -> SleepReason.SCREEN_ON
                !hrSaved -> SleepReason.NO_CONTACT_HR
                power.isPowerSaveMode -> SleepReason.POWER_SAVE
                powerPaused(c) || sleepPowerPaused(c) -> SleepReason.LOW_BATTERY
                c.getSystemService(android.os.BatteryManager::class.java).isCharging -> SleepReason.CHARGING
                manual.value -> SleepReason.MANUAL_BUSY
                OvernightService.running || OvernightService.sleeping -> SleepReason.ALREADY_RUNNING
                else -> null
            }
        }
        if (!live()) return
        val reason = blocked()
        if (reason != null) {
            StillNapOwner.reject(generation, reason, current)
            return
        }
        val storeAllowed = store.stillNapStoreAllowed(s, System.currentTimeMillis())
        if (!live()) return
        if (!storeAllowed) {
            StillNapOwner.reject(generation, SleepReason.WAKE_FENCE, current)
            return
        }
        val steps = store.observedStepEvidence(requireCurrentRegistration = true)
        if (!live()) return
        blocked()?.let {
            StillNapOwner.reject(generation, it, current)
            return
        }
        val currentSteps = steps?.takeIf { it.identity.access.grantToken == ActivityGrantFence.current(c)?.token }
        if (!StillNapOwner.observe(c, generation, owner.revision, screenOff, hrSaved, currentSteps, current)) return
        val mode = store.automaticSleepMode(s, System.currentTimeMillis())
        if (!live()) return
        val retryBlock = blocked()
        if (retryBlock != null) {
            StillNapOwner.finish(generation, current, retryBlock, false)
        } else if (mode == AutomaticSleepMode.WHS_DAYTIME_NAP) {
            val started = requestOvernight(c, requiredMode = mode, mayRequest = { live() && blocked() == null })
            StillNapOwner.finish(generation, current, SleepReason.QUALIFIED, started == OvernightRequest.START_REQUESTED)
        } else {
            StillNapOwner.finish(generation, current, SleepReason.QUALIFIED_NO_SLEEP_PROOF, false)
        }
    }

    internal suspend fun runJob(c:Context,id:Int,generation:String?=null,
        afterScheduleRead: suspend (HealthSettings) -> Unit = {}) {
        if(id == STILL_JOB || id == STILL_NEXT) {
            if (shouldRetryJob(c, id, generation)) runStillCheck(c, generation, id)
            return
        }
        when(id) {
            EXPIRY_JOB -> {
                val store=HealthRecordStore(c)
                if(store.settings().enabled) store.expire()
            }
            BOOT_JOB -> {
                val snapshot=publishCurrentSchedule(c, SchedulePublication.FULL, afterScheduleRead) ?: return
                if (snapshot.settings.enabled) {
                    HealthRecordStore(c).expire()
                    if (snapshot.settings.background && stillConfigFence.valid(snapshot.token)) reconcile(c, forceRegistration = true)
                }
            }
            SCHEDULE_JOB -> {
                val snapshot=publishCurrentSchedule(c, SchedulePublication.REPAIR, afterScheduleRead) ?: return
                val registrationStore = HealthRecordStore(c)
                if (snapshot.settings.whsActivityDesired && activityGranted(c) &&
                    !registrationStore.hasCurrentActivityRegistration() && stillConfigFence.valid(snapshot.token)) {
                    reconcile(c, repairOnly = true)
                    return
                }
                if ((snapshot.settings.overnight || snapshot.settings.continuous) &&
                    stillConfigFence.valid(snapshot.token)) {
                    val store = HealthRecordStore(c)
                    val revision = consentRevision.value
                    val settings = snapshot.settings
                    val sameOwner = OvernightService.hasActiveV2Owner(settings, revision) && !manual.value &&
                        !c.getSystemService(android.os.BatteryManager::class.java).isCharging &&
                        overnightAllowed(c, settings, store, System.currentTimeMillis(), OvernightService.admittedMode) &&
                        OvernightService.hasActiveV2Owner(settings, revision)
                    if (!sameOwner && stillConfigFence.valid(snapshot.token)) updateOvernight(c)
                }
            }
        }
    }

}

class HealthBootReceiver : BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> HealthBackground.boot(context, reboot = true)
            Intent.ACTION_MY_PACKAGE_REPLACED -> HealthBackground.boot(context)
            HealthBackground.ACTION_STILL_ALARM -> {
                val generation = intent.getStringExtra(HealthBackground.EXTRA_STILL_GENERATION) ?: return
                if (intent.data?.toString() != "loxis-health://still/$generation") return
                val pending = goAsync()
                val app = context.applicationContext
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try { withTimeoutOrNull(8_000L) { HealthBackground.runStillCheck(app, generation) } }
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
    @Volatile private var latestStartId = 0
    @Volatile private var runningGeneration: String? = null
    override fun onBind(intent: Intent?): android.os.IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val generation = intent?.getStringExtra(HealthBackground.EXTRA_STILL_GENERATION)
        val owner = generation?.let { HealthBackground.currentStillOwner(this, it) }
        if (generation == null || owner == null || !HealthBackground.claimStillCapture(this, generation)) {
            if (runner?.isActive != true) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = "loxis_health_still"
            manager.createNotificationChannel(NotificationChannel(channel, getString(R.string.hw_checks_channel), NotificationManager.IMPORTANCE_LOW))
            startForeground(0x4c4807, Notification.Builder(this, channel).setSmallIcon(android.R.drawable.ic_menu_recent_history)
                .setContentTitle(getString(R.string.health_app_label)).setContentText(getString(R.string.hw_checks_active))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).setOngoing(true).build())
        } catch (_: RuntimeException) {
            HealthBackground.reportStill(this, generation, StillResult.SYSTEM,owner=owner)
            stopSelf(startId); return START_NOT_STICKY
        }
        runningGeneration = generation
        runner?.cancel()
        runner = scope.launch {
            try {
                coroutineScope {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        val caller = currentCoroutineContext().job
                        val allowed = { caller.isActive && HealthBackground.stillOwnerCurrent(this@StillHeartService, owner) }
                        if (allowed()) HealthBackground.flushPassiveIfDue(this@StillHeartService, allowed = allowed)
                    }
                    HealthBackground.captureStill(this@StillHeartService, owner)
                }
            } catch (e: CancellationException) {
                HealthBackground.reportStill(this@StillHeartService, generation, StillResult.INTERRUPTED,owner=owner)
                throw e
            }
            catch (_: Exception) { HealthBackground.reportStill(this@StillHeartService, generation, StillResult.SYSTEM,owner=owner) }
            finally {
                // onStartCommand and shutdown must agree on the latest startId on Main.
                // If a stale duplicate arrives while the IO runner is finishing, it
                // must not leave an otherwise-completed foreground service alive.
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (runningGeneration == generation) {
                        runningGeneration = null
                        runner = null
                        stopSelf(latestStartId)
                    }
                }
            }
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
    private data class Run(val generation: String?, val job: Job)
    private val jobs=mutableMapOf<Int,Run>()
    override fun onStartJob(params:JobParameters):Boolean {
        val id = params.jobId
        val generation = params.extras.getString(HealthBackground.EXTRA_STILL_GENERATION)
        if (!HealthBackground.beginJobDelivery(this, id, generation)) return false
        val work = scope.launch(start=CoroutineStart.LAZY) {
            try { withContext(Dispatchers.IO) { HealthBackground.runJob(this@HealthRegistrationJob,id,generation) } }
            catch(e:CancellationException) { throw e } catch(_:Exception) { /* no health data logs */ }
            finally { HealthBackground.endJobDelivery(id, generation) }
            if(isActive && jobs[id]?.job === coroutineContext.job) {
                jobs.remove(id)
                jobFinished(params,false)
            }
        }
        jobs.put(id, Run(generation, work))?.job?.cancel()
        work.start()
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean {
        val generation = params.extras.getString(HealthBackground.EXTRA_STILL_GENERATION)
        if (jobs[params.jobId]?.generation == generation) jobs.remove(params.jobId)?.job?.cancel()
        HealthBackground.endJobDelivery(params.jobId, generation)
        return HealthBackground.shouldRetryJob(this, params.jobId, generation)
    }
    override fun onDestroy() {
        jobs.forEach { (id, run) -> HealthBackground.endJobDelivery(id, run.generation) }
        scope.cancel()
        super.onDestroy()
    }
}
