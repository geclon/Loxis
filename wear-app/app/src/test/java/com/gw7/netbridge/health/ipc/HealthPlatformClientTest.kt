package com.gw7.netbridge.health.ipc

import android.Manifest
import android.app.Application
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class HealthPlatformClientTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = shadowOf(app.getSystemService(SensorManager::class.java))
    private val client = HealthPlatformClient(app)
    private val hr = HealthTrackers.HEART_RATE_CONTINUOUS
    private val accel = HealthTrackers.ACCELEROMETER_CONTINUOUS

    private suspend fun failure(tracker: String): HealthFailure {
        try { withTimeout(3000) { client.samples(tracker).first() } }
        catch (e: HealthClientException) { return e.reason }
        error("Expected failure")
    }

    @Test fun samsungCapabilityNamesPreserveTheAdvertisedAlias() {
        val caps = HealthCapabilities(setOf(hr,HealthTrackers.MF_BIA_ON_DEMAND),setOf(hr,accel))
        assertEquals(hr,caps.samsungName(hr))
        assertEquals(HealthTrackers.MF_BIA_ON_DEMAND,caps.samsungName(HealthTrackers.MFBIA_ON_DEMAND))
        assertNull(caps.samsungName(accel))
        assertEquals(setOf(hr,accel,HealthTrackers.MF_BIA_ON_DEMAND),caps.all)
    }

    @Test fun capabilitiesReflectOnlyActualSensorsAndNeverRegister() = runBlocking {
        val s = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        manager.addSensor(s)
        assertEquals(setOf(accel), client.getSupportedHealthTrackerTypes())
        manager.removeSensor(s)
        assertTrue(client.getSupportedHealthTrackerTypes().isEmpty())
        assertTrue(manager.listeners.isEmpty())
    }

    @Test fun unknownRestrictedMissingAndDeniedNeverRegister() = runBlocking {
        assertEquals(HealthFailure.UNSUPPORTED_TRACKER, failure("arbitrary"))
        for (t in HealthTrackers.samsungTypes - HealthTrackers.publicTypes.keys) assertEquals(HealthFailure.SENSOR_UNAVAILABLE, failure(t))
        assertEquals(HealthFailure.SENSOR_UNAVAILABLE, failure(accel))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE))
        shadowOf(app).denyPermissions(Manifest.permission.BODY_SENSORS)
        assertEquals(HealthFailure.PERMISSION_DENIED, failure(hr))
        assertTrue(manager.listeners.isEmpty())
    }

    @Test fun failedRegistrationIsReportedAndCleanedUp() = runBlocking {
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        manager.setForceListenersToFail(true)
        assertEquals(HealthFailure.SENSOR_FAILURE, failure(accel))
        assertTrue(manager.listeners.isEmpty())
    }

    @Test fun collectingARealListenerCallbackThenStoppingReleasesRegistration() = runBlocking {
        val s = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        manager.addSensor(s)
        val flow = client.samples(accel)
        assertTrue(manager.listeners.isEmpty())
        withTimeout(4000) {
            val sample = async { flow.first() }
            while (manager.listeners.isEmpty()) delay(10)
            val event = SensorEventBuilder.newBuilder().setSensor(s)
                .setTimestamp(SystemClock.elapsedRealtimeNanos()).setAccuracy(3)
                .setValues(floatArrayOf(1f, -2f, 9.8f)).build()
            manager.sendSensorEventToListeners(event, s)
            assertEquals(-2f, sample.await().values[1].floatValue!!)
            assertTrue(manager.listeners.isEmpty())
            val second = launch { flow.collect() }
            while (manager.listeners.isEmpty()) delay(10)
            second.cancelAndJoin()
            assertTrue(manager.listeners.isEmpty())
        }
    }

    @Test fun foregroundSpotFlushUsesOnlyItsOwnRegisteredListenerAndDoesNotInventAReading() = runBlocking {
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE)
        manager.addSensor(sensor)
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val public = PublicSensorClient(app) { _, listener ->
            assertTrue(manager.listeners.contains(listener))
            calls.incrementAndGet()
            listener.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(sensor)
                .setTimestamp(SystemClock.elapsedRealtimeNanos()).setAccuracy(3)
                .setValues(floatArrayOf(76f)).build())
            true
        }
        val sample = withTimeout(6000) { public.samples(hr, foregroundSpot=true).first() }
        assertEquals(76, sample.values.first().intValue)
        assertEquals(1, calls.get())
        assertTrue(manager.listeners.isEmpty())
    }

    @Test fun warmupAccuracyUnreliableDoesNotDropSlightlyOlderFirstHeartReading() = runBlocking {
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE)
        manager.addSensor(sensor)
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS)
        val public = PublicSensorClient(app) { _, _ -> false }
        withTimeout(4000) {
            val pending = async { public.samples(hr, foregroundSpot = true).first() }
            while (manager.listeners.isEmpty()) delay(10)
            val listener = manager.listeners.single()
            val earlierTs = SystemClock.elapsedRealtimeNanos()
            delay(25)
            // Fires with wall time > earlierTs; must not advance lastEvent before first lock.
            listener.onAccuracyChanged(sensor, SensorManager.SENSOR_STATUS_UNRELIABLE)
            listener.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(sensor)
                .setTimestamp(earlierTs).setAccuracy(SensorManager.SENSOR_STATUS_ACCURACY_HIGH)
                .setValues(floatArrayOf(73f)).build())
            assertEquals(73, pending.await().values.first().intValue)
            assertTrue(manager.listeners.isEmpty())
        }
    }

    @Test fun permissionRevocationClosesBeforeNextReading() = runBlocking {
        val s = ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE)
        manager.addSensor(s)
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS)
        withTimeout(4000) {
            val result = async { failure(hr) }
            while (manager.listeners.isEmpty()) delay(10)
            shadowOf(app).denyPermissions(Manifest.permission.BODY_SENSORS)
            manager.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(s)
                .setTimestamp(SystemClock.elapsedRealtimeNanos()).setAccuracy(3)
                .setValues(floatArrayOf(70f)).build(), s)
            assertEquals(HealthFailure.PERMISSION_DENIED, result.await())
            assertTrue(manager.listeners.isEmpty())
        }
    }
}