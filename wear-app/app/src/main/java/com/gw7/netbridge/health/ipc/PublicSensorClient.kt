package com.gw7.netbridge.health.ipc

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.os.SystemClock
import com.gw7.netbridge.health.background.ActiveMotionControl
import com.gw7.netbridge.health.background.MotionPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Public SensorManager only: no proprietary service binding, SDK policy probe, or hidden API.
 * A capability says the watch advertises the sensor; access still requires the wearer's grant.
 * One collection owns one registration; cancellation, denial and failure all end the session.
 */
internal class PublicSensorClient(
    context: Context,
    private val flushSpot: (SensorManager, SensorEventListener) -> Boolean = SensorManager::flush,
) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(SensorManager::class.java)

    internal fun hasPublicSleepV2Sensors(): Boolean =
        manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null &&
            (manager.getDefaultSensor(Sensor.TYPE_HEART_BEAT) != null ||
                manager.getDefaultSensor(Sensor.TYPE_HEART_RATE) != null)

    suspend fun getSupportedHealthTrackerTypes(): Set<String> = withContext(Dispatchers.Default) {
        // Public Android sensors can change across devices; refresh when the picker is opened.
        HealthTrackers.publicTypes.filterValues { manager?.getDefaultSensor(it) != null }.keys
    }

    @Suppress("UNUSED_PARAMETER") // Public Android sensors neither need nor transmit profile data.
    fun samples(trackerType: String, profile: TrackerUserProfile? = null, exerciseType: String? = null, batchUs: Int = 0, foregroundSpot: Boolean = false,
        accelerometerPeriodUs: Int = SensorManager.SENSOR_DELAY_NORMAL,
        epochClock: ((Long) -> Long)? = null,
        preferWakeUp: Boolean = false,
        finishOnFlush: Deferred<Unit>? = null,
        mayFinishOnFlush: () -> Boolean = { true },
        activeMotion: ActiveMotionControl? = null,
        publicBeat: PublicBeatControl? = null,
        onRegistered: () -> Unit = {}): Flow<SensorSample> =
        callbackFlow {
            // Only the existing non-wakeup, batched preparation registration
            // may be drained once at the transition to active sleep.
            require(finishOnFlush == null || (trackerType == HealthTrackers.ACCELEROMETER_CONTINUOUS &&
                epochClock != null && batchUs > 0 && !preferWakeUp && !foregroundSpot && activeMotion == null))
            require(activeMotion == null || (trackerType == HealthTrackers.ACCELEROMETER_CONTINUOUS &&
                epochClock != null && !foregroundSpot && finishOnFlush == null &&
                accelerometerPeriodUs == HealthPlatformClient.SLEEP_V2_ACCEL_PERIOD_US))
            require(publicBeat == null || ((trackerType == HealthTrackers.HEART_BEAT_CONTINUOUS ||
                trackerType == HealthTrackers.HEART_RATE_CONTINUOUS) &&
                epochClock != null && batchUs == 0 && !preferWakeUp && !foregroundSpot &&
                activeMotion == null && finishOnFlush == null))
            val type = HealthTrackers.publicTypes[trackerType] ?: throw HealthClientException(HealthFailure.UNSUPPORTED_TRACKER, "Unknown public sensor.")
            val required = HealthPermissions.requiredFor(app, trackerType, SensorSource.WEAR)
            fun granted() = required.all { app.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
            fun denied() = HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission is required.")
            if (!granted()) throw denied()
            val sensors = manager ?: throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "No public sensor service.")
            // Active sleep plans against the exact sensor registered below,
            // not against a separate capability probe. A rejected registration
            // may try a conservative plan before the ordinary fallback sensor.
            val wakeSensor = if (preferWakeUp || activeMotion != null) sensors.getDefaultSensor(type, true) else null
            val ordinarySensor = if (activeMotion == null) sensors.getDefaultSensor(type)
                else sensors.getDefaultSensor(type, false) ?: sensors.getDefaultSensor(type)
            val sensor = (if (activeMotion != null) wakeSensor?.takeIf { it.isWakeUpSensor && it.fifoMaxEventCount >= 64 }
                else wakeSensor) ?: ordinarySensor
                ?: throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "This watch does not expose this sensor.")
            val spot = foregroundSpot && trackerType == HealthTrackers.HEART_RATE_CONTINUOUS
            val registeredNs = SystemClock.elapsedRealtimeNanos()
            val decoder = SampleDecoder(trackerType, registeredNs, epochClock?.invoke(registeredNs) ?: System.currentTimeMillis(), reportHeartLoss = spot)
            var hadValidHeart = false
            fun offer(sample: SensorSample?) {
                if (sample == null) return
                if (spot) hadValidHeart = sample.values.getOrNull(2)?.intValue == 1 && sample.values.firstOrNull()?.intValue != null
                val offered = trySend(sample)
                if (offered.isFailure && !offered.isClosed) close(HealthClientException(HealthFailure.SENSOR_FAILURE, "Sensor data could not be delivered in time."))
            }
            val finishing = AtomicBoolean(false)
            val activeSensor = AtomicReference<Sensor?>(null)
            val terminalResult = activeMotion?.flushed ?: publicBeat?.flushed
            val terminalAck = terminalResult?.let { CompletableDeferred<Unit>() }
            val terminalCloseLock = Any()
            fun interrupted() = HealthClientException(HealthFailure.PERMISSION_DENIED, "Sleep sensor capture was interrupted.")
            val listener = object : SensorEventListener2 {
                override fun onFlushCompleted(sensor: Sensor?) {
                    if (sensor?.type != type || !finishing.get() ||
                        (terminalResult != null && sensor != activeSensor.get()) ||
                        terminalResult?.isCompleted == true) return
                    if (!granted()) { close(denied()); return }
                    if (!mayFinishOnFlush()) { close(interrupted()); return }
                    // Active capture also waits for flush() to accept the request.
                    // A synchronous callback alone cannot certify that drain.
                    if (terminalAck != null) terminalAck.complete(Unit)
                    else close() // Preparation handoff drains this original listener.
                }
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.sensor.type != type ||
                        (terminalResult != null && event.sensor != activeSensor.get()) ||
                        terminalAck?.isCompleted == true) return
                    if (!granted()) { close(denied()); return }
                    offer(decoder.decode(event.timestamp, SystemClock.elapsedRealtimeNanos(), event.accuracy, event.values))
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    if (sensor?.type != type ||
                        (terminalResult != null && sensor != activeSensor.get()) ||
                        terminalAck?.isCompleted == true) return
                    if (!granted()) { close(denied()); return }
                    decoder.onAccuracyChanged(accuracy)
                    // Avoid advancing lastEvent with wall time during warmup: real sensor-hub
                    // timestamps can lag callback delivery slightly and would be dropped.
                    if (spot && accuracy <= SensorManager.SENSOR_STATUS_UNRELIABLE && hadValidHeart) {
                        val now = SystemClock.elapsedRealtimeNanos()
                        offer(decoder.decode(now, now, accuracy, floatArrayOf()))
                    }
                }
            }
            var flushJob: Job? = null
            var finishJob: Job? = null
            try {
                // Sleep requests 25 Hz motion; the driver may deliver fewer samples.
                // HR and beat events retain their normal reporting mode.
                val period = if (type == Sensor.TYPE_ACCELEROMETER) accelerometerPeriodUs else SensorManager.SENSOR_DELAY_NORMAL
                if (activeMotion == null) {
                    if (publicBeat != null) {
                        if (!mayFinishOnFlush()) throw interrupted()
                        activeSensor.set(sensor)
                    }
                    if (!sensors.registerListener(listener, sensor, period, if (spot) 0 else batchUs)) {
                        throw HealthClientException(HealthFailure.SENSOR_FAILURE, "Sensor registration was declined.")
                    }
                } else {
                    fun planFor(candidate: Sensor, experimental: Boolean) = MotionPlan.active(
                        candidate.fifoMaxEventCount, candidate.fifoReservedEventCount,
                        candidate.isWakeUpSensor, experimental)
                    fun register(candidate: Sensor, plan: MotionPlan): Boolean {
                        if (!granted()) throw denied()
                        if (!mayFinishOnFlush()) throw interrupted()
                        val ok = sensors.registerListener(listener, candidate, period, plan.batchUs)
                        if (ok) activeSensor.set(candidate)
                        else sensors.unregisterListener(listener, candidate)
                        return ok
                    }
                    var actual = planFor(sensor, activeMotion.experimentalBatching)
                    var ok = register(sensor, actual)
                    val reference = planFor(sensor, false)
                    if (!ok && actual != reference) {
                        actual = reference
                        ok = register(sensor, actual)
                    }
                    if (!ok && ordinarySensor != null && ordinarySensor != sensor) {
                        actual = planFor(ordinarySensor, false)
                        ok = register(ordinarySensor, actual)
                    }
                    if (!ok) throw HealthClientException(HealthFailure.SENSOR_FAILURE, "Sensor registration was declined.")
                    activeMotion.registered.complete(actual)
                }
                publicBeat?.ready?.complete(Unit)
                onRegistered()
                val terminalRequest = finishOnFlush ?: activeMotion?.request ?: publicBeat?.request
                if (terminalRequest != null) finishJob = launch {
                    terminalRequest.await()
                    if (!isActive || terminalResult?.isCompleted == true) return@launch
                    if (!granted()) { close(denied()); return@launch }
                    if (!mayFinishOnFlush()) { close(interrupted()); return@launch }
                    // This is a single transition request, never a polling job.
                    finishing.set(true)
                    try {
                        val accepted = flushSpot(sensors, listener)
                        if (terminalResult != null && terminalAck != null) {
                            if (accepted) terminalAck.await()
                            if (!granted()) { close(denied()); return@launch }
                            if (!mayFinishOnFlush()) { close(interrupted()); return@launch }
                            synchronized(terminalCloseLock) {
                                // Normal close preserves FIFO samples already enqueued.
                                if (close()) terminalResult.complete(accepted)
                            }
                        } else if (!accepted) close()
                    } catch (_: SecurityException) {
                        close(denied())
                    }
                }
                // Drain only this foreground registration. No flush can create a BPM;
                // a device with no FIFO can decline it and deliver its normal callbacks.
                if (spot) flushJob = launch {
                    while (isActive) {
                        delay(2_000)
                        if (!granted()) { close(denied()); break }
                        try { flushSpot(sensors, listener) }
                        catch (_: SecurityException) { close(denied()); break }
                    }
                }
                awaitClose()
            } catch (_: SecurityException) {
                throw denied()
            } finally {
                flushJob?.cancel()
                synchronized(terminalCloseLock) {
                    finishJob?.cancel()
                    terminalResult?.complete(false)
                }
                sensors.unregisterListener(listener)
                activeMotion?.registered?.cancel()
            }
        }.buffer(if (epochClock != null && trackerType == HealthTrackers.ACCELEROMETER_CONTINUOUS) 8192 else 512)
            .flowOn(Dispatchers.Default)
}
