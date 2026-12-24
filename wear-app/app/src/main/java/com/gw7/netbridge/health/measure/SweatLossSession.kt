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

internal class SweatLossSession(private val context: Context) {
    suspend fun run(finish: CompletableDeferred<Unit>, progress: (String) -> Unit): HealthRecord = coroutineScope {
        val store = HealthRecordStore(context)
        val saved = store.profile() ?: throw SessionIssue("Save a confirmed profile first.")
        val profile = TrackerUserProfile(saved.heightCm.toFloat(), saved.weightKg.toFloat(), if (saved.sex == "female") 0 else 1, saved.age)
        val tracker = HealthTrackers.SWEAT_LOSS
        if (HealthPermissions.missingFor(context, tracker).isNotEmpty()) throw SessionIssue("Allow required health and activity permissions.")
        val platform = HealthPlatformClient(context)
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
        val started = System.currentTimeMillis()
        val startedElapsed = SystemClock.elapsedRealtime()
        val boot = started - startedElapsed
        val listener = launch { platform.samples(tracker, profile, "RUNNING").collect { sample ->
            if (finish.isCompleted) SamsungMeasurements.terminal(sample)?.let { terminal.complete(it) }
        } }
        var exerciseStarted = false
        var samsungStarted = false
        var distance = 0.0
        var lastCadence = 0L
        val derivedCadence = RunCadence()
        try {
            platform.awaitRegistration(tracker)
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
            if (DataType.DISTANCE_TOTAL !in supported) throw SessionIssue("Measured running distance is unavailable.")
            exercise.setUpdateCallback(callback)
            withTimeout(12_000) { registered.await() }
            if (!store.settings().enabled) throw SessionIssue("Health access was revoked.")
            withContext(NonCancellable + Dispatchers.IO) {
                exercise.startExerciseAsync(ExerciseConfig(ExerciseType.RUNNING, setOf(cadenceType, DataType.DISTANCE_TOTAL), false, false)).get(12, TimeUnit.SECONDS)
                exerciseStarted = true
            }
            ensureActive()
            withContext(NonCancellable) { platform.setExerciseState(tracker, "START"); samsungStarted = true }
            ensureActive()
            while (!finish.isCompleted) {
                if (!store.settings().enabled || HealthPermissions.missingFor(context, tracker).isNotEmpty()) throw SessionIssue("Health access was revoked.")
                val update = withTimeoutOrNull(1000) { updates.receive() }
                if (update != null) {
                    val metrics = update.latestMetrics
                    val points = metrics.getData(DataType.STEPS_PER_MINUTE).filter { it.value in 0L..300L }.sortedBy { it.timeDurationFromBoot }
                    val fresh = points.distinctBy { it.timeDurationFromBoot }.filter { boot + it.timeDurationFromBoot.toMillis() > lastCadence }
                    if (fresh.isNotEmpty()) {
                        val timestamps = fresh.map { boot + it.timeDurationFromBoot.toMillis() }.toLongArray()
                        platform.setExerciseData(tracker, fresh.map { it.value.toFloat() }.toFloatArray(), timestamps)
                        lastCadence = timestamps.last()
                    }
                    if (cadenceType == DataType.STEPS_TOTAL) metrics.getData(DataType.STEPS_TOTAL)?.let { steps ->
                        val timestamp = steps.end.toEpochMilli()
                        if (timestamp > lastCadence) derivedCadence.add(steps.total, timestamp)?.let { cadence ->
                            platform.setExerciseData(tracker,floatArrayOf(cadence.toFloat()),longArrayOf(timestamp))
                            lastCadence = timestamp
                        }
                    }
                    metrics.getData(DataType.DISTANCE_TOTAL)?.total?.takeIf { it.isFinite() && it >= 0 }?.let { distance = it }
                }
                progress("Running: ${(SystemClock.elapsedRealtime()-startedElapsed)/1000}s · ${distance.toInt()} m")
            }
            if (SystemClock.elapsedRealtime()-startedElapsed < 300_000 || distance < 2000) throw SessionIssue("Run at least five minutes and two kilometers.")
            platform.setExerciseState(tracker,"STOP"); samsungStarted = false
            withContext(Dispatchers.IO) { exercise.endExerciseAsync().get(12,TimeUnit.SECONDS) }; exerciseStarted = false
            val result = withTimeoutOrNull(30_000) { terminal.await() } ?: throw SessionIssue("Sweat loss result timed out.")
            HealthRecord(UUID.randomUUID().toString(), "sweatLoss", started, boot + SystemClock.elapsedRealtime(), result, "samsung", "estimated")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (samsungStarted) runCatching { platform.setExerciseState(tracker,"STOP") }
                if (exerciseStarted) runCatching { exercise.endExerciseAsync().get(12,TimeUnit.SECONDS) }
                runCatching { exercise.clearUpdateCallbackAsync(callback).get(12,TimeUnit.SECONDS) }
                listener.cancelAndJoin(); updates.close()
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
        if (intent?.action == "FINISH") { finish.complete(Unit); return START_NOT_STICKY }
        if (intent?.action == "CANCEL") { job?.cancel(); stopSelf(); return START_NOT_STICKY }
        if (job?.isActive == true) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("loxis_run", "Loxis running", NotificationManager.IMPORTANCE_LOW))
        fun notification(text: String): Notification {
            fun action(name: String) = PendingIntent.getService(this, name.hashCode(), Intent(this, SweatLossService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(this,"loxis_run").setContentTitle("Running sweat loss").setContentText(text).setSmallIcon(android.R.drawable.ic_menu_compass).setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(Notification.Action.Builder(null,"Finish",action("FINISH")).build()).addAction(Notification.Action.Builder(null,"Cancel",action("CANCEL")).build()).build()
        }
        startForeground(0x4c4801,notification("Starting run"))
        job = scope.launch {
            try {
                status.value = "Starting run"
                val record = SweatLossSession(this@SweatLossService).run(finish) { text -> status.value = text; manager.notify(0x4c4801,notification(text)) }
                if (HealthPlatformClient(this@SweatLossService).policyBlocked()) throw SessionIssue(SAMSUNG_POLICY_GUIDANCE)
                if (HealthPermissions.missingFor(this@SweatLossService,HealthTrackers.SWEAT_LOSS).isNotEmpty()) throw SessionIssue("Sensor permission was revoked.")
                status.value = if (HealthRecordStore(this@SweatLossService).append(record)) "Sweat loss saved" else "Result was not saved"
            } catch (e: CancellationException) { status.value = "Run cancelled"; throw e }
            catch (e: Exception) { status.value = e.message ?: "Run failed" }
            finally { stopSelf() }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.cancel(); stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy() }
    companion object { internal val status = MutableStateFlow<String?>(null) }
}
