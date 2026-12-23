package com.gw7.netbridge.health.ipc

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Public SensorManager only: no proprietary service binding, SDK policy probe, or hidden API.
 * A capability says the watch advertises the sensor; access still requires the wearer's grant.
 * One collection owns one registration; cancellation, denial and failure all end the session.
 */
class HealthPlatformClient(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(SensorManager::class.java)

    suspend fun getSupportedHealthTrackerTypes(): Set<String> = withContext(Dispatchers.Default) {
        // Public Android sensors can change across devices; refresh when the picker is opened.
        HealthTrackers.publicTypes.filterValues { manager?.getDefaultSensor(it) != null }.keys
    }

    @Suppress("UNUSED_PARAMETER") // Public Android sensors neither need nor transmit profile data.
    fun samples(trackerType: String, profile: TrackerUserProfile? = null, exerciseType: String? = null): Flow<SensorSample> =
        callbackFlow {
            val type = HealthTrackers.publicTypes[trackerType] ?: throw when (trackerType) {
                in HealthTrackers.partnerOnly -> HealthClientException(HealthFailure.SDK_POLICY_ERROR,
                    "This sensor requires a vendor-approved integration. It is unavailable in this build.")
                else -> HealthClientException(HealthFailure.UNSUPPORTED_TRACKER, "Unknown measurement.")
            }
            val required = HealthPermissions.requiredFor(app, trackerType)
            fun granted() = required.all { app.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
            fun denied() = HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission is required.")
            if (!granted()) throw denied()
            val sensors = manager ?: throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "No public sensor service.")
            val sensor = sensors.getDefaultSensor(type)
                ?: throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "This watch does not expose this sensor.")
            val decoder = SampleDecoder(trackerType, SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.sensor.type != type) return
                    if (!granted()) { close(denied()); return }
                    val sample = decoder.decode(event.timestamp, SystemClock.elapsedRealtimeNanos(), event.accuracy, event.values) ?: return
                    val offered = trySend(sample)
                    if (offered.isFailure && !offered.isClosed) close(HealthClientException(HealthFailure.SENSOR_FAILURE, "Sensor data could not be delivered in time."))
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    if (sensor?.type == type) decoder.onAccuracyChanged(accuracy)
                }
            }
            try {
                // Normal rate (~5 Hz when honored) is sufficient for wrist motion; HR/beat are on-change.
                if (!sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
                    throw HealthClientException(HealthFailure.SENSOR_FAILURE, "Sensor registration was declined.")
                }
                awaitClose()
            } catch (_: SecurityException) {
                throw denied()
            } finally {
                sensors.unregisterListener(listener)
            }
        }.flowOn(Dispatchers.Default)
}