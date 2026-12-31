package com.gw7.netbridge.health.measure

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.*
import com.gw7.netbridge.R
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthRecord
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal data class SweatRunStatus(val text: String = "", val active: Boolean = false, val canFinish: Boolean = false, val fraction: Float? = null)

internal class SweatRunMetrics(private val context: Context? = null) {
    var meters: Double? = null
        private set
    private var lastEnd = -1L

    fun total(value: Double) {
        if (value.isFinite() && value >= 0.0) meters = value
    }
    // Interval and total streams are alternatives; never add the two or recount an overlap.
    fun interval(start: Long, end: Long, value: Double) {
        if (start < 0 || start < lastEnd || end <= start || !value.isFinite() || value < 0) return
        lastEnd = end
        meters = (meters ?: 0.0) + value
    }
    fun status(ms: Long, cadence: Int?): SweatRunStatus {
        val seconds = ms.coerceAtLeast(0) / 1000
        val clock = "%d:%02d".format(seconds / 60, seconds % 60)
        val distance = meters
        val text = if (context != null) {
            val distanceLabel = distance?.let { context.getString(R.string.wear_measure_run_meters, it.toInt()) }
                ?: context.getString(R.string.wear_measure_run_wait_distance)
            val cadenceLabel = cadence?.let { context.getString(R.string.wear_workout_cadence, it) }
                ?: context.getString(R.string.wear_measure_run_wait_cadence)
            context.getString(R.string.wear_measure_run_status, clock, distanceLabel, cadenceLabel)
        } else {
            val length = distance?.let { "${it.toInt()} m" } ?: "waiting for distance"
            val steps = cadence?.let { "$it steps/min" } ?: "waiting for cadence"
            "$clock / 5:00 · $length / 2000 m · $steps"
        }
        val fraction = minOf(ms / 300_000.0, (distance ?: 0.0) / 2_000.0).coerceIn(0.0, 1.0)
        return SweatRunStatus(text, active = true, canFinish = fraction >= 1.0, fraction = fraction.toFloat())
    }
}

internal class SweatLossSession(private val context: Context) {
    suspend fun run(finish: CompletableDeferred<Unit>, progress: (SweatRunStatus) -> Unit): HealthRecord = coroutineScope {
        val store = HealthRecordStore(context)
        if (!store.settings().enabled) throw SessionIssue(context.getString(R.string.wear_workout_status_enable_health))
        val saved = store.profile() ?: throw SessionIssue(context.getString(R.string.wear_measure_issue_save_profile))
        val profile = TrackerUserProfile(saved.heightCm.toFloat(), saved.weightKg.toFloat(), if (saved.sex == "female") 0 else 1, saved.age)
        val tracker = HealthTrackers.SWEAT_LOSS
        if (HealthPermissions.missingFor(context, tracker).isNotEmpty()) throw SessionIssue(context.getString(R.string.wear_workout_status_allow_perms))
        val platform = HealthPlatformClient(context)
        if (platform.policyBlocked()) throw SessionIssue(context.getString(R.string.wear_measure_samsung_policy_guidance))
        val exercise = HealthServices.getClient(context).exerciseClient
        val terminal = CompletableDeferred<Map<String, Double>>()
        val registered = CompletableDeferred<Unit>()
        val updates = Channel<ExerciseUpdate>(32)
        val callback = object : ExerciseUpdateCallback {
            override fun onRegistered() { registered.complete(Unit) }
            override fun onRegistrationFailed(throwable: Throwable) { registered.completeExceptionally(throwable) }
            override fun onExerciseUpdateReceived(update: ExerciseUpdate) { if (updates.trySend(update).isFailure) updates.close(SessionIssue(context.getString(R.string.wear_measure_issue_too_many_updates))) }
            override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) = Unit
            override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) = Unit
        }
        val boot = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        var listener: Job? = null
        var callbackRequested = false
        var exerciseStarted = false
        var samsungStarted = false
        var awaitingEstimate = false
        val runMetrics = SweatRunMetrics(context)
        var cadenceValue: Int? = null
        var lastCadence = 0L
        val derivedCadence = RunCadence()
        try {
            val existing = withContext(Dispatchers.IO) { exercise.getCurrentExerciseInfoAsync().get(12,TimeUnit.SECONDS) }
            if (existing.exerciseTrackedStatus != ExerciseTrackedStatus.NO_EXERCISE_IN_PROGRESS) throw SessionIssue(context.getString(R.string.wear_measure_run_busy))
            val capabilities = withContext(Dispatchers.IO) { exercise.getCapabilitiesAsync().get(12,TimeUnit.SECONDS) }
            if (ExerciseType.RUNNING !in capabilities.supportedExerciseTypes) throw SessionIssue(context.getString(R.string.wear_measure_not_exposed))
            val supported = capabilities.getExerciseTypeCapabilities(ExerciseType.RUNNING).supportedDataTypes
            val cadenceType = when {
                DataType.STEPS_PER_MINUTE in supported -> DataType.STEPS_PER_MINUTE
                DataType.STEPS_TOTAL in supported -> DataType.STEPS_TOTAL
                else -> throw SessionIssue(context.getString(R.string.wear_measure_run_cadence))
            }
            val distanceType = when {
                DataType.DISTANCE_TOTAL in supported -> DataType.DISTANCE_TOTAL
                DataType.DISTANCE in supported -> DataType.DISTANCE
                else -> throw SessionIssue(context.getString(R.string.wear_measure_run_distance))
            }
            listener = launch { platform.samples(tracker, profile, "RUNNING").collect { sample ->
                if (awaitingEstimate) {
                    val issue = SamsungMeasurements.sweatIssue(sample, context)
                    val values = SamsungMeasurements.terminal(sample)
                    if (issue != null || values == null) terminal.completeExceptionally(SessionIssue(issue ?: context.getString(R.string.wear_measure_run_no_estimate)))
                    else terminal.complete(values)
                } else if (sample.values.getOrNull(1)?.intValue == -4) {
                    throw SessionIssue(context.getString(R.string.wear_measure_run_busy))
                }
            } }
            withTimeoutOrNull(12_000) { platform.awaitRegistration(tracker); true }
                ?: throw SessionIssue(context.getString(R.string.health_feature_check_sensor_battery))
            callbackRequested = true
            exercise.setUpdateCallback(callback)
            withTimeoutOrNull(12_000) { registered.await(); true }
                ?: throw SessionIssue(context.getString(R.string.wear_measure_run_busy))
            if (!store.settings().enabled) throw SessionIssue(context.getString(R.string.wear_workout_status_auth_changed))
            val startedElapsedForExercise = SystemClock.elapsedRealtime()
            withContext(NonCancellable + Dispatchers.IO) {
                exercise.startExerciseAsync(ExerciseConfig(ExerciseType.RUNNING, setOf(cadenceType, distanceType), false, false)).get(12, TimeUnit.SECONDS)
                exerciseStarted = true
            }
            ensureActive()
            withContext(NonCancellable) { platform.setExerciseState(tracker, "START"); samsungStarted = true }
            ensureActive()
            val startedElapsed = SystemClock.elapsedRealtime()
            val started = boot + startedElapsed
            while (!finish.isCompleted) {
                if (!store.settings().enabled || HealthPermissions.missingFor(context, tracker).isNotEmpty()) throw SessionIssue(context.getString(R.string.wear_workout_status_auth_changed))
                val update = withTimeoutOrNull(1000) { updates.receive() }
                if (update != null) {
                    val state = update.exerciseStateInfo.state
                    if (state.isEnded || state.isPaused) throw SessionIssue(context.getString(R.string.wear_measure_issue_too_many_updates))
                    val metrics = update.latestMetrics
                    val points = metrics.getData(DataType.STEPS_PER_MINUTE).filter { it.value in 0L..300L }.sortedBy { it.timeDurationFromBoot }
                    val fresh = points.distinctBy { it.timeDurationFromBoot }.filter { boot + it.timeDurationFromBoot.toMillis() > lastCadence }
                    if (fresh.isNotEmpty()) {
                        val timestamps = fresh.map { boot + it.timeDurationFromBoot.toMillis() }.toLongArray()
                        platform.setExerciseData(tracker, fresh.map { it.value.toFloat() }.toFloatArray(), timestamps)
                        lastCadence = timestamps.last()
                        cadenceValue = fresh.last().value.toInt()
                    }
                    if (cadenceType == DataType.STEPS_TOTAL) metrics.getData(DataType.STEPS_TOTAL)?.let { steps ->
                        val timestamp = steps.end.toEpochMilli()
                        if (timestamp > lastCadence) derivedCadence.add(steps.total, timestamp)?.let { cadence ->
                            platform.setExerciseData(tracker,floatArrayOf(cadence.toFloat()),longArrayOf(timestamp))
                            lastCadence = timestamp
                            cadenceValue = cadence.toInt()
                        }
                    }
                    if (distanceType == DataType.DISTANCE_TOTAL) {
                        metrics.getData(DataType.DISTANCE_TOTAL)?.let { runMetrics.total(it.total) }
                    } else {
                        metrics.getData(DataType.DISTANCE).sortedBy { it.endDurationFromBoot }.forEach {
                            val start = it.startDurationFromBoot.toMillis()
                            if (start >= startedElapsedForExercise) runMetrics.interval(start, it.endDurationFromBoot.toMillis(), it.value)
                        }
                    }
                }
                val elapsed = SystemClock.elapsedRealtime()
                progress(runMetrics.status(elapsed - startedElapsed, cadenceValue?.takeIf { boot + elapsed - lastCadence in 0..60_000L }))
            }
            if (!runMetrics.status(SystemClock.elapsedRealtime() - startedElapsed, null).canFinish)
                throw SessionIssue(context.getString(R.string.wear_measure_run_minimum))
            progress(SweatRunStatus(context.getString(R.string.wear_measure_run_finishing), true))
            val ended = boot + SystemClock.elapsedRealtime()
            awaitingEstimate = true
            platform.setExerciseState(tracker,"STOP"); samsungStarted = false
            withContext(Dispatchers.IO) { exercise.endExerciseAsync().get(12,TimeUnit.SECONDS) }; exerciseStarted = false
            val result = withTimeoutOrNull(30_000) { terminal.await() } ?: throw SessionIssue(context.getString(R.string.wear_measure_run_no_estimate))
            HealthRecord(UUID.randomUUID().toString(), "sweatLoss", started, ended, result, "samsung", "estimated")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (samsungStarted) runCatching { platform.setExerciseState(tracker,"STOP") }
                if (exerciseStarted) runCatching { exercise.endExerciseAsync().get(12,TimeUnit.SECONDS) }
                if (callbackRequested) runCatching { exercise.clearUpdateCallbackAsync(callback).get(12,TimeUnit.SECONDS) }
                listener?.cancelAndJoin(); updates.close()
            }
        }
    }
}

class SweatLossService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private val finish = CompletableDeferred<Unit>()
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            FINISH -> {
                if (job?.isActive == true && status.value.canFinish) {
                    status.value = SweatRunStatus(getString(R.string.wear_measure_run_finishing), true)
                    finish.complete(Unit)
                }
                if (job == null) stopSelf()
                return START_NOT_STICKY
            }
            CANCEL -> {
                if (job?.isActive == true) { status.value = SweatRunStatus(getString(R.string.wear_measure_run_canceling), true); job?.cancel() }
                else stopSelf()
                return START_NOT_STICKY
            }
            START -> if (job != null) return START_NOT_STICKY
            else -> { if (job == null) stopSelf(); return START_NOT_STICKY }
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("loxis_run", getString(R.string.wear_measure_sweat), NotificationManager.IMPORTANCE_LOW))
        fun notification(state: SweatRunStatus): Notification {
            fun action(name: String) = PendingIntent.getService(this, name.hashCode(), Intent(this, SweatLossService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(this,"loxis_run").setContentTitle(getString(R.string.wear_measure_sweat)).setContentText(state.text).setSmallIcon(android.R.drawable.ic_menu_compass).setOngoing(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                .apply { if (state.canFinish) addAction(Notification.Action.Builder(null,getString(R.string.wear_workout_finish),action(FINISH)).build()) }
                .addAction(Notification.Action.Builder(null,getString(R.string.wear_workout_cancel),action(CANCEL)).build()).build()
        }
        val starting = SweatRunStatus(getString(R.string.wear_workout_status_starting, getString(R.string.wear_workout_run)), true)
        try { startForeground(0x4c4801, notification(starting)) }
        catch (_: SecurityException) {
            status.value = SweatRunStatus(getString(R.string.wear_measure_allow_run_settings))
            stopSelf(); return START_NOT_STICKY
        }
        status.value = starting
        job = scope.launch {
            try {
                val record = SweatLossSession(this@SweatLossService).run(finish) { state ->
                    if (status.value != state) { status.value = state; manager.notify(0x4c4801, notification(state)) }
                }
                ensureActive()
                if (HealthPlatformClient(this@SweatLossService).policyBlocked()) throw SessionIssue(getString(R.string.wear_measure_samsung_policy_guidance))
                if (HealthPermissions.missingFor(this@SweatLossService,HealthTrackers.SWEAT_LOSS).isNotEmpty()) throw SessionIssue(getString(R.string.health_feature_permission_revoked))
                val store = HealthRecordStore(this@SweatLossService)
                status.value = SweatRunStatus(if (store.settings().enabled && store.append(record))
                    getString(R.string.wear_measure_run_saved) else getString(R.string.health_feature_not_saved_check_storage))
            } catch (e: CancellationException) { status.value = SweatRunStatus(getString(R.string.wear_workout_status_cancelled)); throw e }
            catch (e: SessionIssue) { status.value = SweatRunStatus(e.display) }
            catch (e: HealthClientException) { status.value = SweatRunStatus(getString(e.messageResource())) }
            catch (_: SecurityException) { status.value = SweatRunStatus(getString(R.string.wear_measure_allow_run_settings)) }
            catch (_: Exception) { status.value = SweatRunStatus(getString(R.string.health_feature_session_failed)) }
            finally { stopSelf() }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.cancel(); stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy() }
    companion object {
        internal const val START = "START"
        internal const val FINISH = "FINISH"
        internal const val CANCEL = "CANCEL"
        internal val status = MutableStateFlow(SweatRunStatus())
    }
}
