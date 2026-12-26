package com.gw7.netbridge.health.ipc

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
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

    suspend fun getSupportedHealthTrackerTypes(): Set<String> = withContext(Dispatchers.Default) {
        // Public Android sensors can change across devices; refresh when the picker is opened.
        HealthTrackers.publicTypes.filterValues { manager?.getDefaultSensor(it) != null }.keys
    }

    @Suppress("UNUSED_PARAMETER") // Public Android sensors neither need nor transmit profile data.
    fun samples(trackerType: String, profile: TrackerUserProfile? = null, exerciseType: String? = null, batchUs: Int = 0, foregroundSpot: Boolean = false,
        accelerometerPeriodUs: Int = SensorManager.SENSOR_DELAY_NORMAL,
        epochClock: ((Long) -> Long)? = null,
        preferWakeUp: Boolean = false): Flow<SensorSample> =
        callbackFlow {
            val type = HealthTrackers.publicTypes[trackerType] ?: throw HealthClientException(HealthFailure.UNSUPPORTED_TRACKER, "Unknown public sensor.")
            val required = HealthPermissions.requiredFor(app, trackerType, SensorSource.WEAR)
            fun granted() = required.all { app.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
            fun denied() = HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission is required.")
            if (!granted()) throw denied()
            val sensors = manager ?: throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "No public sensor service.")
            val sensor = (if (preferWakeUp) sensors.getDefaultSensor(type, true) else null) ?: sensors.getDefaultSensor(type)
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
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.sensor.type != type) return
                    if (!granted()) { close(denied()); return }
                    offer(decoder.decode(event.timestamp, SystemClock.elapsedRealtimeNanos(), event.accuracy, event.values))
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    if (sensor?.type != type) return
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
            try {
                // Only V2 requests 50 Hz motion; the driver may deliver fewer samples.
                // HR and beat events retain their normal reporting mode.
                if (!sensors.registerListener(listener, sensor, if (type == Sensor.TYPE_ACCELEROMETER) accelerometerPeriodUs else SensorManager.SENSOR_DELAY_NORMAL, if (spot) 0 else batchUs)) {
                    throw HealthClientException(HealthFailure.SENSOR_FAILURE, "Sensor registration was declined.")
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
                sensors.unregisterListener(listener)
            }
        }.buffer(512).flowOn(Dispatchers.Default)
}