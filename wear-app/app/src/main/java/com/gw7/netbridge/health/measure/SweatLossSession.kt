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
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthRecord
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal data class SweatRunStatus(val text: String = "", val active: Boolean = false, val canFinish: Boolean = false)

internal class SweatRunMetrics {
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
        val distance = meters?.let { "${it.toInt()} m" } ?: "waiting for distance"
        val steps = cadence?.let { "$it steps/min" } ?: "waiting for cadence"
        return SweatRunStatus("$clock / 5:00 · $distance / 2000 m · $steps", true,
            ms >= 300_000 && (meters ?: 0.0) >= 2_000)
    }
}

internal class SweatLossSession(private val context: Context) {
    suspend fun run(finish: CompletableDeferred<Unit>, progress: (SweatRunStatus) -> Unit): HealthRecord = coroutineScope {
        val store = HealthRecordStore(context)
        if (!store.settings().enabled) throw SessionIssue("Enable local Health before starting a run.")
        val saved = store.profile() ?: throw SessionIssue("Save a confirmed profile first.")
        val profile = TrackerUserProfile(saved.heightCm.toFloat(), saved.weightKg.toFloat(), if (saved.sex == "female") 0 else 1, saved.age)
        val tracker = HealthTrackers.SWEAT_LOSS
        if (HealthPermissions.missingFor(context, tracker).isNotEmpty()) throw SessionIssue("Allow required health and activity permissions.")
        val platform = HealthPlatformClient(context)
        if (platform.policyBlocked()) throw SessionIssue(SAMSUNG_POLICY_GUIDANCE)
        val exercise = HealthServices.getClient(context).exerciseClient
        val terminal = CompletableDeferred<Map<String, Double>>()
        val registered = CompletableDeferred<Unit>()
        val updates = Channel<ExerciseUpdate>(32)
        val callback = object : ExerciseUpdateCallback {
            override fun onRegistered() { registered.complete(Unit) }
            override fun onRegistrationFailed(throwable: Throwable) { registered.completeExceptionally(throwable) }
            override fun onExerciseUpdateReceived(update: ExerciseUpdate) { if (updates.trySend(update).isFailure) updates.close(SessionIssue("Exercise data overflow")) }
            override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) = Unit
            override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) = Unit
        }
        val boot = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        var listener: Job? = null
        var callbackRequested = false
        var exerciseStarted = false
        var samsungStarted = false
        var awaitingEstimate = false
        val runMetrics = SweatRunMetrics()
        var cadenceValue: Int? = null
        var lastCadence = 0L
        val derivedCadence = RunCadence()
        try {
            val existing = withContext(Dispatchers.IO) { exercise.getCurrentExerciseInfoAsync().get(12,TimeUnit.SECONDS) }
            if (existing.exerciseTrackedStatus != ExerciseTrackedStatus.NO_EXERCISE_IN_PROGRESS) throw SessionIssue("Finish the active exercise before starting a new run.")
            val capabilities = withContext(Dispatchers.IO) { exercise.getCapabilitiesAsync().get(12,TimeUnit.SECONDS) }
            if (ExerciseType.RUNNING !in capabilities.supportedExerciseTypes) throw SessionIssue("Running exercise is unavailable.")
            val supported = capabilities.getExerciseTypeCapabilities(ExerciseType.RUNNING).supportedDataTypes
            val cadenceType = when {
                DataType.STEPS_PER_MINUTE in supported -> DataType.STEPS_PER_MINUTE
                DataType.STEPS_TOTAL in supported -> DataType.STEPS_TOTAL
                else -> throw SessionIssue("Measured running cadence is unavailable.")
            }
            val distanceType = when {
                DataType.DISTANCE_TOTAL in supported -> DataType.DISTANCE_TOTAL
                DataType.DISTANCE in supported -> DataType.DISTANCE
                else -> throw SessionIssue("Health Services does not offer running distance on this watch.")
            }
            listener = launch { platform.samples(tracker, profile, "RUNNING").collect { sample ->
                if (awaitingEstimate) {
                    val issue = SamsungMeasurements.sweatIssue(sample)
                    val values = SamsungMeasurements.terminal(sample)
                    if (issue != null || values == null) terminal.completeExceptionally(SessionIssue(issue ?: "The watch did not return a valid estimate. Nothing was saved."))
                    else terminal.complete(values)
                } else if (sample.values.getOrNull(1)?.intValue == -4) {
                    throw SessionIssue("Another app took over the sweat tracker. End its workout before retrying.")
                }
            } }
            withTimeoutOrNull(12_000) { platform.awaitRegistration(tracker); true }
                ?: throw SessionIssue("The sweat tracker did not connect. Check watch health permissions and try again.")
            callbackRequested = true
            exercise.setUpdateCallback(callback)
            withTimeoutOrNull(12_000) { registered.await(); true }
                ?: throw SessionIssue("Health Services did not register the run. Close other exercise apps and try again.")
            if (!store.settings().enabled) throw SessionIssue("Health access was revoked.")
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
                if (!store.settings().enabled || HealthPermissions.missingFor(context, tracker).isNotEmpty()) throw SessionIssue("Health access was revoked.")
                val update = withTimeoutOrNull(1000) { updates.receive() }
                if (update != null) {
                    val state = update.exerciseStateInfo.state
                    if (state.isEnded || state.isPaused) throw SessionIssue("Health Services interrupted the run. Nothing was saved; start a new run when ready.")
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
                throw SessionIssue("Run at least five minutes and two kilometers.")
            progress(SweatRunStatus("Finishing run. Waiting for the watch estimate.", true))
            val ended = boot + SystemClock.elapsedRealtime()
            awaitingEstimate = true
            platform.setExerciseState(tracker,"STOP"); samsungStarted = false
            withContext(Dispatchers.IO) { exercise.endExerciseAsync().get(12,TimeUnit.SECONDS) }; exerciseStarted = false
            val result = withTimeoutOrNull(30_000) { terminal.await() } ?: throw SessionIssue("Sweat loss result timed out.")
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
                    status.value = SweatRunStatus("Finishing run", true)
                    finish.complete(Unit)
                }
                if (job == null) stopSelf()
                return START_NOT_STICKY
            }
            CANCEL -> {
                if (job?.isActive == true) { status.value = SweatRunStatus("Cancelling run", true); job?.cancel() }
                else stopSelf()
                return START_NOT_STICKY
            }
            START -> if (job != null) return START_NOT_STICKY
            else -> { if (job == null) stopSelf(); return START_NOT_STICKY }
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("loxis_run", "Loxis running", NotificationManager.IMPORTANCE_LOW))
        fun notification(state: SweatRunStatus): Notification {
            fun action(name: String) = PendingIntent.getService(this, name.hashCode(), Intent(this, SweatLossService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(this,"loxis_run").setContentTitle("Running sweat loss").setContentText(state.text).setSmallIcon(android.R.drawable.ic_menu_compass).setOngoing(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                .apply { if (state.canFinish) addAction(Notification.Action.Builder(null,"Finish",action(FINISH)).build()) }
                .addAction(Notification.Action.Builder(null,"Cancel",action(CANCEL)).build()).build()
        }
        val starting = SweatRunStatus("Preparing run", true)
        try { startForeground(0x4c4801, notification(starting)) }
        catch (_: SecurityException) {
            status.value = SweatRunStatus("Allow sensor and physical activity access in watch Settings, then retry.")
            stopSelf(); return START_NOT_STICKY
        }
        status.value = starting
        job = scope.launch {
            try {
                val record = SweatLossSession(this@SweatLossService).run(finish) { state ->
                    if (status.value != state) { status.value = state; manager.notify(0x4c4801, notification(state)) }
                }
                ensureActive()
                if (HealthPlatformClient(this@SweatLossService).policyBlocked()) throw SessionIssue(SAMSUNG_POLICY_GUIDANCE)
                if (HealthPermissions.missingFor(this@SweatLossService,HealthTrackers.SWEAT_LOSS).isNotEmpty()) throw SessionIssue("Sensor permission was revoked.")
                val store = HealthRecordStore(this@SweatLossService)
                status.value = SweatRunStatus(if (store.settings().enabled && store.append(record))
                    "Sweat loss estimate saved on watch" else "Result was not saved")
            } catch (e: CancellationException) { status.value = SweatRunStatus("Run cancelled. Nothing was saved."); throw e }
            catch (e: SessionIssue) { status.value = SweatRunStatus(e.display) }
            catch (e: HealthClientException) { status.value = SweatRunStatus(e.message ?: "The watch sensor is unavailable.") }
            catch (_: SecurityException) { status.value = SweatRunStatus("Allow sensor and physical activity access in watch Settings.") }
            catch (_: Exception) { status.value = SweatRunStatus("Health Services could not complete the run. Check permissions and close any other workout, then retry.") }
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
