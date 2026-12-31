package com.gw7.netbridge.health.activity

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.gw7.netbridge.R
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.sensors.OffBodySensor
import com.gw7.netbridge.health.sensors.StepCadenceSensor
import java.io.Closeable
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataTypeAvailability
import androidx.health.services.client.data.HeartRateAccuracy
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.ExerciseConfig
import androidx.health.services.client.data.ExerciseLapSummary
import androidx.health.services.client.data.ExerciseTrackedStatus
import androidx.health.services.client.data.ExerciseState
import androidx.health.services.client.data.ExerciseUpdate
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.PublicSensorClient
import com.gw7.netbridge.health.sensors.BarometerSensor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Foreground workout tracking service (`foregroundServiceType="health"`).
 * Uses Health Services `ExerciseClient` when available, with clean fallback to
 * `PublicSensorClient` HR + `LocationManager` GPS + `Sensor.TYPE_PRESSURE` barometer.
 */
class WorkoutService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var workoutJob: Job? = null
    private var engine: WorkoutMetricsEngine? = null
    private var gpsEnabled: Boolean = true
    private var finishSignal = CompletableDeferred<Unit>()
    private enum class Control { PAUSE, RESUME }
    private var pendingControl: Control? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (workoutJob?.isActive == true) return START_NOT_STICKY
                val mode = WorkoutMode.fromCode(intent.getIntExtra(EXTRA_MODE, WorkoutMode.WALK.code))
                    ?: run { stopSelf(); return START_NOT_STICKY }
                gpsEnabled = mode.allowsRoute && intent.getBooleanExtra(EXTRA_GPS, false)
                startWorkout(mode, gpsEnabled, intent.getBooleanExtra(EXTRA_AUTO_PAUSE, false), intent.getBooleanExtra(EXTRA_FIELD_TEST, false))
            }
            ACTION_PAUSE -> if (_state.value.phase == WorkoutPhase.ACTIVE) pendingControl = Control.PAUSE
            ACTION_RESUME -> if (_state.value.phase == WorkoutPhase.PAUSED) pendingControl = Control.RESUME
            ACTION_FINISH -> {
                if (workoutJob?.isActive == true) {
                    updateLive(_state.value.phase, getString(R.string.wear_workout_status_saving))
                    finishSignal.complete(Unit)
                } else {
                    stopSelf()
                }
            }
            ACTION_CANCEL -> {
                workoutJob?.cancel()
                _state.value = WorkoutLiveState(phase = WorkoutPhase.IDLE, statusMessage = getString(R.string.wear_workout_status_cancelled))
                stopSelf()
            }
            else -> if (workoutJob == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startWorkout(mode: WorkoutMode, useGps: Boolean, autoPauseOffBody: Boolean, fieldTest: Boolean) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.wear_workout_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        val initialState = WorkoutLiveState(
            mode = mode,
            phase = WorkoutPhase.PREPARING,
            gpsEnabled = useGps,
            statusMessage = getString(R.string.wear_workout_status_starting, modeTitle(mode))
        )
        try {
            startForeground(NOTIFICATION_ID, buildNotification(initialState))
        } catch (_: SecurityException) {
            _state.value = initialState.copy(phase = WorkoutPhase.ERROR, statusMessage = getString(R.string.wear_workout_status_allow_perms))
            stopSelf()
            return
        }
        _state.value = initialState
        finishSignal = CompletableDeferred()
        pendingControl = null

        workoutJob = scope.launch {
            val store = HealthRecordStore(this@WorkoutService)
            val authorization = HealthBackground.workoutAuthorization
            val revision = authorization.changes.value
            fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            val heartPermissions = HealthPermissions.requiredFor(this@WorkoutService, HealthTrackers.HEART_RATE_CONTINUOUS, SensorSource.WEAR)
            val requiredPermissions = heartPermissions + Manifest.permission.ACTIVITY_RECOGNITION +
                (if (useGps) setOf(Manifest.permission.ACCESS_FINE_LOCATION) else emptySet())
            val permissions = WorkoutPermissionFence(requiredPermissions, ::granted)
            fun heartGranted() = heartPermissions.all { permissions.allows(it, ::granted) }
            fun activityGranted() = permissions.allows(Manifest.permission.ACTIVITY_RECOGNITION, ::granted)
            if (runCatching { store.settings().enabled }.getOrDefault(false).not() || !authorization.valid(revision)) {
                _state.value = initialState.copy(phase = WorkoutPhase.ERROR, statusMessage = getString(R.string.wear_workout_status_enable_health))
                stopSelf()
                return@launch
            }
            fun authorized() = authorization.valid(revision) && permissions.valid(::granted)
            val profile = runCatching { store.profile() }.getOrNull()
            if (!authorized()) {
                _state.value = WorkoutLiveState(phase = WorkoutPhase.ERROR, statusMessage = getString(R.string.wear_workout_status_settings_changed))
                stopSelf()
                return@launch
            }
            val startWall = System.currentTimeMillis()
            val metrics = WorkoutMetricsEngine(mode, userAge = profile?.age, startWallMs = startWall, cooperTest = fieldTest && useGps && mode == WorkoutMode.RUN)
            engine = metrics

            // Unrelated Health preferences do not retire this foreground workout.
            val job = coroutineContext[Job]!!
            val consentJob = scope.launch {
                authorization.changes.collect { if (it != revision) job.cancel() }
            }
            var stepSubscription: Closeable? = null
            var wristSubscription: Closeable? = null
            var barometerJob: Job? = null
            var gpsJob: Job? = null
            var hrFallbackJob: Job? = null

            val exerciseClient = runCatching { HealthServices.getClient(this@WorkoutService).exerciseClient }.getOrNull()
            var usedExerciseClient = false
            var providerDistance = false
            var callbackRegistered = false
            var exerciseStarted = false
            val updates = Channel<ExerciseUpdate>(32)
            val registered = CompletableDeferred<Unit>()
            val callback = object : ExerciseUpdateCallback {
                override fun onRegistered() { registered.complete(Unit) }
                override fun onRegistrationFailed(throwable: Throwable) { registered.completeExceptionally(throwable) }
                override fun onExerciseUpdateReceived(update: ExerciseUpdate) { updates.trySend(update) }
                override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) = Unit
                override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {
                    if (dataType != DataType.HEART_RATE_BPM) return
                    val received = SystemClock.elapsedRealtime()
                    scope.launch {
                        if (engine === metrics && authorized())
                            metrics.onProviderHrAvailability(availability == DataTypeAvailability.AVAILABLE, received)
                    }
                }
            }

            try {
                currentCoroutineContext().ensureActive()
                if (!authorized()) {
                    _state.value = WorkoutLiveState(phase = WorkoutPhase.ERROR, statusMessage = getString(R.string.wear_workout_status_settings_changed))
                    return@launch
                }
                if (exerciseClient != null) {
                    val info = withContext(Dispatchers.IO) {
                        runCatching { exerciseClient.getCurrentExerciseInfoAsync().get(5, TimeUnit.SECONDS) }.getOrNull()
                    }
                    val caps = withContext(Dispatchers.IO) {
                        runCatching { exerciseClient.getCapabilitiesAsync().get(5, TimeUnit.SECONDS) }.getOrNull()
                    }
                    if (info?.exerciseTrackedStatus == ExerciseTrackedStatus.NO_EXERCISE_IN_PROGRESS &&
                        caps != null && mode.exerciseType in caps.supportedExerciseTypes
                    ) {
                        val supported = caps.getExerciseTypeCapabilities(mode.exerciseType).supportedDataTypes
                        val desired = buildSet {
                            if (heartGranted() && DataType.HEART_RATE_BPM in supported) add(DataType.HEART_RATE_BPM)
                            if (activityGranted() && DataType.DISTANCE_TOTAL in supported) add(DataType.DISTANCE_TOTAL)
                            if (activityGranted() && DataType.STEPS_TOTAL in supported) add(DataType.STEPS_TOTAL)
                            if (activityGranted() && DataType.CALORIES_TOTAL in supported) add(DataType.CALORIES_TOTAL)
                        }
                        if (desired.isNotEmpty()) {
                            exerciseClient.setUpdateCallback(callback)
                            callbackRegistered = true
                            val ok = withTimeoutOrNull(8_000) { registered.await(); true } == true
                            if (ok && authorized()) {
                                currentCoroutineContext().ensureActive()
                                withContext(NonCancellable + Dispatchers.IO) {
                                    exerciseClient.startExerciseAsync(
                                        ExerciseConfig(mode.exerciseType, desired, false,
                                            useGps && permissions.allows(Manifest.permission.ACCESS_FINE_LOCATION, ::granted))
                                    ).get(8, TimeUnit.SECONDS)
                                    exerciseStarted = true
                                    usedExerciseClient = true
                                    providerDistance = DataType.DISTANCE_TOTAL in desired
                                }
                            }
                        }
                    }
                }

                currentCoroutineContext().ensureActive()
                if (!authorized()) {
                    _state.value = WorkoutLiveState(phase = WorkoutPhase.ERROR, statusMessage = getString(R.string.wear_workout_status_settings_changed))
                    return@launch
                }
                if (providerDistance) metrics.useProviderDistance()
                metrics.start(startWall)
                metrics.beginCadence(SystemClock.elapsedRealtime())
                barometerJob = launchBarometer(metrics)
                gpsJob = if (useGps && permissions.allows(Manifest.permission.ACCESS_FINE_LOCATION, ::granted))
                    launchGps(metrics) else null
                if (!usedExerciseClient && heartGranted()) {
                    hrFallbackJob = launchPublicHrFallback(metrics)
                }
                if (mode != WorkoutMode.CYCLE && activityGranted())
                    stepSubscription = StepCadenceSensor.observe(this@WorkoutService, ::authorized, metrics::onStepEvent)
                // Foreground workout: a background body grant is not required.
                wristSubscription = OffBodySensor.observe(this@WorkoutService,
                    { authorized() && heartGranted() }, metrics::onWristChange)
                updateLive(WorkoutPhase.ACTIVE, "")

                fun ingestUpdate(update: ExerciseUpdate) {
                    if (!authorized()) return
                    val now = System.currentTimeMillis()
                    val latest = update.latestMetrics
                    // Delayed paused updates may arrive after a resume. They may
                    // advance provider cursors, but can never add active movement.
                    val active = update.exerciseStateInfo.state == ExerciseState.ACTIVE
                    if (active) latest.getData(DataType.HEART_RATE_BPM).forEach {
                        val measured = it.timeDurationFromBoot.toMillis()
                        if (measured <= SystemClock.elapsedRealtime()) {
                            metrics.onProviderHeartRate(it.value, (it.accuracy as? HeartRateAccuracy)?.sensorStatus, measured)
                        }
                    }
                    if (providerDistance) latest.getData(DataType.DISTANCE_TOTAL)?.let {
                        metrics.onDistanceTotal(it.total, now, active)
                    }
                    latest.getData(DataType.STEPS_TOTAL)?.let { metrics.onStepsTotal(it.total.toInt(), active) }
                    latest.getData(DataType.CALORIES_TOTAL)?.let { metrics.onCaloriesTotal(it.total, active) }
                }

                // Manual and off-wrist pauses share one serialized provider transition.
                // Treat a failed provider pause/resume as a failed workout rather than
                // silently persisting provider totals from an active exercise.
                suspend fun transition(control: Control, automatic: Boolean = false) {
                    val pausing = control == Control.PAUSE
                    if (pausing && _state.value.phase != WorkoutPhase.ACTIVE ||
                        !pausing && _state.value.phase != WorkoutPhase.PAUSED) return
                    if (!authorized()) throw CancellationException("Workout authorization retired")
                    if (usedExerciseClient && exerciseClient != null) {
                        withContext(Dispatchers.IO) {
                            if (pausing) exerciseClient.pauseExerciseAsync().get(8, TimeUnit.SECONDS)
                            else exerciseClient.resumeExerciseAsync().get(8, TimeUnit.SECONDS)
                        }
                    }
                    if (!authorized()) throw CancellationException("Workout authorization retired")
                    val now = System.currentTimeMillis()
                    if (pausing) {
                        // Include queued provider ACTIVE updates through confirmed pause.
                        for (i in 0 until 32) ingestUpdate(updates.tryReceive().getOrNull() ?: break)
                        metrics.pause(now)
                        updateLive(
                            WorkoutPhase.PAUSED,
                            getString(if (automatic) R.string.wear_workout_status_paused_off_wrist else R.string.wear_workout_paused)
                        )
                    } else {
                        // Advance paused counters before activating the next segment.
                        for (i in 0 until 32) {
                            val update = updates.tryReceive().getOrNull() ?: break
                            if (update.exerciseStateInfo.state == ExerciseState.ACTIVE) {
                                metrics.resume(now)
                                ingestUpdate(update)
                            } else ingestUpdate(update)
                        }
                        metrics.resume(now)
                        metrics.beginCadence(SystemClock.elapsedRealtime())
                        updateLive(WorkoutPhase.ACTIVE, "")
                    }
                }

                while (!finishSignal.isCompleted) {
                    val update = withTimeoutOrNull(1_000) { updates.receive() }
                    if (!authorized()) throw CancellationException("Workout authorization retired")
                    if (update != null) ingestUpdate(update)
                    if (finishSignal.isCompleted) break

                    val control = pendingControl
                    pendingControl = null
                    if (control != null) transition(control)
                    // Auto-pause requires a per-workout opt-in. Never auto-resume.
                    if (autoPauseOffBody && wristSubscription != null && heartGranted() &&
                        _state.value.phase == WorkoutPhase.ACTIVE && metrics.offBodyWarning(SystemClock.elapsedRealtime())) {
                        transition(Control.PAUSE, automatic = true)
                    }
                    val phase = if (_state.value.phase == WorkoutPhase.PAUSED) WorkoutPhase.PAUSED else WorkoutPhase.ACTIVE
                    updateLive(phase, _state.value.statusMessage)
                }

                if (!authorized()) throw CancellationException("Workout authorization retired")
                val endWall = System.currentTimeMillis()
                val record = metrics.buildRecord(endWall, quality = if (usedExerciseClient) "measured" else "estimated")
                val saved = store.appendAuthorizedWorkout(record, ::authorized)
                if (saved && authorized()) {
                    val activeMs = (record.values["activeDurationMs"] ?: 0.0).toLong()
                    DailyActivityTracker.onWorkoutCompleted(
                        context = this@WorkoutService,
                        startMs = record.startMs,
                        endMs = record.endMs,
                        activeDurationMs = activeMs,
                        zoneId = ZoneId.systemDefault().id,
                        nowMs = endWall
                    )
                    DailyActivityTracker.flushCompletedDays(this@WorkoutService, store, endWall)
                }
                if (!authorized()) throw CancellationException("Workout authorization retired")
                _state.value = metrics.snapshot(
                    endWall,
                    gpsEnabled,
                    WorkoutPhase.FINISHED,
                    getString(if (saved) R.string.wear_workout_status_saved else R.string.wear_workout_status_health_disabled)
                )
                    .copy(savedRecordId = if (saved) record.id else null)
            } catch (e: CancellationException) {
                if (!authorized()) _state.value = WorkoutLiveState(phase = WorkoutPhase.ERROR, statusMessage = getString(R.string.wear_workout_status_auth_changed))
                throw e
            } catch (_: Exception) {
                _state.value = _state.value.copy(phase = WorkoutPhase.ERROR, statusMessage = getString(R.string.wear_workout_status_failed))
            } finally {
                pendingControl = null
                consentJob.cancel()
                runCatching { stepSubscription?.close() }
                runCatching { wristSubscription?.close() }
                barometerJob?.cancel()
                gpsJob?.cancel()
                hrFallbackJob?.cancel()
                withContext(NonCancellable + Dispatchers.IO) {
                    if (exerciseStarted && exerciseClient != null) {
                        runCatching { exerciseClient.endExerciseAsync().get(8, TimeUnit.SECONDS) }
                    }
                    if (callbackRegistered && exerciseClient != null) {
                        runCatching { exerciseClient.clearUpdateCallbackAsync(callback).get(8, TimeUnit.SECONDS) }
                    }
                    updates.close()
                }
                stopSelf()
            }
        }
    }

    private fun launchPublicHrFallback(metrics: WorkoutMetricsEngine): Job = scope.launch {
        runCatching {
            val client = PublicSensorClient(this@WorkoutService)
            // Route/HR joins need measured monotonic event time, not callback delivery time.
            // The stream stays local: anchor the decoder to elapsed milliseconds here only.
            client.samples(HealthTrackers.HEART_RATE_CONTINUOUS, foregroundSpot = true,
                epochClock = { ns -> ns / 1_000_000L }).collect { sample ->
                val bpm = sample.values.firstOrNull()?.intValue
                if (bpm != null) {
                    metrics.onHeartRate(bpm, sample.timestampMs)
                } else metrics.clearRouteHeartRate(sample.timestampMs)
            }
        }
    }

    private fun launchBarometer(metrics: WorkoutMetricsEngine): Job = scope.launch {
        if (!BarometerSensor.isSupported(this@WorkoutService)) return@launch
        var lastGainM = 0.0
        var lastSegment: Long? = metrics.activeSegment()
        BarometerSensor(this@WorkoutService).readings().collect { reading ->
            val segment = metrics.activeSegment()
            val delta = reading.elevationGainM - lastGainM
            lastGainM = reading.elevationGainM
            if (segment != null && lastSegment == segment && delta > 0.0) metrics.onElevationGain(delta)
            lastSegment = segment
        }
    }

    @SuppressLint("MissingPermission")
    private fun launchGps(metrics: WorkoutMetricsEngine): Job? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val lm = getSystemService(LocationManager::class.java) ?: return null
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) return null
        var lastLoc: Location? = null
        var lastSegment: Long? = null
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val segment = metrics.activeSegment()
                if (lastSegment == segment && lastLoc?.let { location.elapsedRealtimeNanos <= it.elapsedRealtimeNanos } == true) return
                if (segment == null) {
                    lastLoc = null
                    lastSegment = null
                    return
                }
                if (!metrics.acceptsLocationAt(location.elapsedRealtimeNanos / 1_000_000L)) return
                val now = System.currentTimeMillis()
                metrics.onLocation(
                    lat = location.latitude,
                    lon = location.longitude,
                    altM = if (location.hasAltitude()) location.altitude else null,
                    nowMs = now, fixWallMs = location.time, fixElapsedMs = location.elapsedRealtimeNanos / 1_000_000L,
                    horizontalM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
                    verticalM = if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters.toDouble() else null
                )
                val prev = lastLoc.takeIf { lastSegment == segment }
                lastLoc = location
                lastSegment = segment
                if (prev != null && prev.hasAccuracy() && prev.accuracy <= 25f && location.hasAccuracy() && location.accuracy <= 25f) {
                    val dist = prev.distanceTo(location).toDouble()
                    if (dist in 1.0..150.0) {
                        metrics.onDistanceDelta(dist, now)
                    }
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2_000L, 3f, listener, Looper.getMainLooper())
        return scope.launch {
            try {
                while (true) delay(60_000)
            } finally {
                lm.removeUpdates(listener)
            }
        }
    }

    private fun updateLive(phase: WorkoutPhase, message: String) {
        val m = engine ?: return
        val snap = m.snapshot(System.currentTimeMillis(), gpsEnabled, phase, message, SystemClock.elapsedRealtime())
        _state.value = snap
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(snap))
    }

    private fun buildNotification(state: WorkoutLiveState): Notification {
        fun action(name: String): PendingIntent = PendingIntent.getService(
            this,
            name.hashCode(),
            Intent(this, WorkoutService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE
        )
        val sec = state.activeDurationMs / 1000L
        val clock = "%d:%02d".format(sec / 60, sec % 60)
        val km = getString(R.string.wear_workout_km, state.distanceMeters / 1000.0)
        val hr = state.currentHrBpm?.let { getString(R.string.wear_workout_hr, it) } ?: getString(R.string.wear_workout_hr_missing)
        val toggleAction = if (state.phase == WorkoutPhase.PAUSED) {
            Notification.Action.Builder(null, getString(R.string.wear_workout_resume), action(ACTION_RESUME)).build()
        } else {
            Notification.Action.Builder(null, getString(R.string.wear_workout_pause), action(ACTION_PAUSE)).build()
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("${modeTitle(state.mode)} · $clock")
            .setContentText("$km · $hr")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(toggleAction)
            .addAction(Notification.Action.Builder(null, getString(R.string.wear_workout_finish), action(ACTION_FINISH)).build())
            .build()
    }

    private fun modeTitle(mode: WorkoutMode): String = getString(
        when (mode) {
            WorkoutMode.WALK -> R.string.wear_workout_walk
            WorkoutMode.RUN -> R.string.wear_workout_run
            WorkoutMode.CYCLE -> R.string.wear_workout_cycle
            WorkoutMode.INDOOR_RUN -> R.string.wear_workout_treadmill
            WorkoutMode.STRENGTH -> R.string.wear_workout_strength
            WorkoutMode.FREE -> R.string.wear_workout_free
        }
    )

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "loxis_workout"
        private const val NOTIFICATION_ID = 0x4c4810

        internal const val ACTION_START = "com.gw7.netbridge.health.activity.START"
        internal const val ACTION_PAUSE = "com.gw7.netbridge.health.activity.PAUSE"
        internal const val ACTION_RESUME = "com.gw7.netbridge.health.activity.RESUME"
        internal const val ACTION_FINISH = "com.gw7.netbridge.health.activity.FINISH"
        internal const val ACTION_CANCEL = "com.gw7.netbridge.health.activity.CANCEL"
        internal const val EXTRA_MODE = "mode"
        internal const val EXTRA_GPS = "gps"
        internal const val EXTRA_FIELD_TEST = "cooper12"
        internal const val EXTRA_AUTO_PAUSE = "autoPauseOffBody"

        private val _state = MutableStateFlow(WorkoutLiveState())
        val state: StateFlow<WorkoutLiveState> = _state.asStateFlow()

        fun start(context: Context, mode: WorkoutMode, gpsEnabled: Boolean, autoPauseOffBody: Boolean = false, fieldTest: Boolean = false) {
            val intent = Intent(context, WorkoutService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_MODE, mode.code)
                .putExtra(EXTRA_GPS, gpsEnabled)
                .putExtra(EXTRA_FIELD_TEST, fieldTest)
                .putExtra(EXTRA_AUTO_PAUSE, autoPauseOffBody)
            context.startForegroundService(intent)
        }

        fun sendAction(context: Context, action: String) {
            context.startService(Intent(context, WorkoutService::class.java).setAction(action))
        }

        fun resetToIdle() {
            _state.value = WorkoutLiveState()
        }
    }
}
