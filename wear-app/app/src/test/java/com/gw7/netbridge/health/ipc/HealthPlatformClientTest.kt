package com.gw7.netbridge.health.ipc

import android.Manifest
import android.app.Application
import android.hardware.Sensor
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.os.SystemClock
import com.gw7.netbridge.health.background.ActiveMotionControl
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSystemClock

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

    private fun peak(listener: SensorEventListener2, sensor: Sensor) {
        listener.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(sensor)
            .setTimestamp(SystemClock.elapsedRealtimeNanos()).setAccuracy(3)
            .setValues(floatArrayOf(0.95f)).build())
    }

    @Test fun publicNightBeatFenceRequiresThisSensorAndDrainsThePreAckTail() = runBlocking {
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_BEAT)
        val other = ShadowSensor.newInstance(Sensor.TYPE_HEART_BEAT)
        manager.addSensor(sensor)
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS)
        val control = PublicBeatControl()
        val requested = CompletableDeferred<SensorEventListener2>()
        val first = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val intervals = mutableListOf<Int?>()
        val public = PublicSensorClient(app) { _, listener ->
            assertTrue(manager.listeners.contains(listener))
            assertTrue(requested.complete(listener as SensorEventListener2))
            true
        }
        val client = HealthPlatformClient(public, SamsungTrackerConnection(app))
        val capture = launch {
            client.sleepV2Samples(HealthTrackers.HEART_BEAT_CONTINUOUS, { it / 1_000_000L },
                publicBeat = control).collect {
                intervals += it.values[4].intValue
                if (intervals.size == 1) {
                    first.complete(Unit)
                    resume.await()
                }
            }
        }
        try {
            withTimeout(4_000) {
                while (manager.listeners.isEmpty()) delay(10)
                val listener = manager.listeners.single() as SensorEventListener2
                listener.onFlushCompleted(sensor) // A callback before the request has no effect.
                peak(listener, sensor)
                ShadowSystemClock.advanceBy(900, TimeUnit.MILLISECONDS)
                peak(listener, sensor)
                first.await()

                val stop = async(start = CoroutineStart.UNDISPATCHED) { control.finish() }
                assertSame(listener, requested.await())
                listener.onFlushCompleted(other)
                assertNull(withTimeoutOrNull(100) { stop.await() })
                ShadowSystemClock.advanceBy(1_100, TimeUnit.MILLISECONDS)
                peak(listener, sensor)
                listener.onFlushCompleted(sensor)
                ShadowSystemClock.advanceBy(1_000, TimeUnit.MILLISECONDS)
                peak(listener, sensor)

                assertTrue(stop.await())
                assertFalse(capture.isCompleted)
                resume.complete(Unit)
                capture.join()
                assertEquals(listOf(900, 1100), intervals)
                assertTrue(manager.listeners.isEmpty())
            }
        } finally {
            resume.complete(Unit)
            capture.cancelAndJoin()
        }
    }

    @Test fun publicNightBeatFlushDeclinedEvenWithSynchronousCallbackCannotCertifyDrain() = runBlocking {
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_BEAT)
        manager.addSensor(sensor)
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS)
        val control = PublicBeatControl()
        val public = PublicSensorClient(app) { _, listener ->
            (listener as SensorEventListener2).onFlushCompleted(sensor)
            false
        }
        val capture = launch {
            public.samples(HealthTrackers.HEART_BEAT_CONTINUOUS, epochClock = { it / 1_000_000L },
                publicBeat = control).collect { fail("A flush cannot create an IBI") }
        }
        try {
            withTimeout(4_000) {
                assertFalse(control.finish())
                capture.join()
                assertTrue(manager.listeners.isEmpty())
            }
        } finally {
            capture.cancelAndJoin()
        }
    }

    @Test fun activeMotionSynchronousAckCannotOverrideADeclinedOrDeniedFlush() = runBlocking {
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        manager.addSensor(sensor)
        for (denied in listOf(false, true)) {
            val control = ActiveMotionControl()
            val public = PublicSensorClient(app) { _, listener ->
                (listener as SensorEventListener2).onFlushCompleted(sensor)
                if (denied) throw SecurityException("Flush denied")
                false
            }
            val client = HealthPlatformClient(public, SamsungTrackerConnection(app))
            val capture = async {
                try {
                    client.sleepV2Samples(accel, { it / 1_000_000L }, activeMotion = control)
                        .collect { fail("A flush cannot create a motion sample") }
                    null
                } catch (e: HealthClientException) {
                    e.reason
                }
            }
            try {
                withTimeout(4_000) {
                    control.registered.await()
                    assertFalse(control.finish())
                    assertEquals(if (denied) HealthFailure.PERMISSION_DENIED else null, capture.await())
                    assertTrue(manager.listeners.isEmpty())
                }
            } finally {
                capture.cancelAndJoin()
            }
        }
    }

    @Test fun publicNightBeatTimeoutDoesNotAcceptAnAckAfterCancellation() = runBlocking {
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_BEAT)
        manager.addSensor(sensor)
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS)
        val control = PublicBeatControl()
        val requested = CompletableDeferred<SensorEventListener2>()
        val public = PublicSensorClient(app) { _, listener ->
            requested.complete(listener as SensorEventListener2)
            true
        }
        val capture = launch {
            public.samples(HealthTrackers.HEART_BEAT_CONTINUOUS, epochClock = { it / 1_000_000L },
                publicBeat = control).collect { fail("A flush cannot create an IBI") }
        }
        try {
            withTimeout(4_000) {
                val stop = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(300) { control.finish() }
                }
                val listener = requested.await()
                assertNull(stop.await())
                capture.cancelAndJoin()
                listener.onFlushCompleted(sensor)
                assertFalse(control.flushed.await())
                assertTrue(manager.listeners.isEmpty())
            }
        } finally {
            capture.cancelAndJoin()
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

    @Test fun activeRoutesPreferSamsungMotionWithGrantAndKeepPublicBpmFallback() {
        val beat = HealthTrackers.HEART_BEAT_CONTINUOUS
        val caps = HealthCapabilities(setOf(accel, hr), setOf(accel, hr))
        shadowOf(app).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        assertEquals(SensorSource.WEAR, client.sleepV2MotionSource(app, caps))
        assertNull(client.sleepV2MotionSource(app, caps.copy(public = emptySet())))
        shadowOf(app).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        assertEquals(SensorSource.SAMSUNG, client.sleepV2MotionSource(app, caps))
        assertEquals(hr to SensorSource.SAMSUNG, client.sleepV2CardiacRoute(caps))
        assertEquals(beat to SensorSource.WEAR, client.sleepV2CardiacRoute(caps.copy(public = setOf(beat))))
        assertEquals(hr to SensorSource.WEAR, client.sleepV2CardiacRoute(caps.copy(samsung = emptySet())))
    }

    @Test fun publicNightBpmDrainsOnlyTheRegisteredHeartRateSensor() = runBlocking {
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE)
        manager.addSensor(sensor)
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS)
        val control = PublicBeatControl()
        val public = PublicSensorClient(app) { _, listener ->
            listener.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(sensor)
                .setTimestamp(SystemClock.elapsedRealtimeNanos()).setAccuracy(3)
                .setValues(floatArrayOf(76f)).build())
            (listener as SensorEventListener2).onFlushCompleted(sensor)
            true
        }
        val client = HealthPlatformClient(public, SamsungTrackerConnection(app))
        val samples = mutableListOf<SensorSample>()
        val capture = launch {
            client.sleepV2Samples(hr, { it / 1_000_000L }, publicBeat = control).collect { samples.add(it) }
        }
        try {
            withTimeout(4_000L) {
                while (manager.listeners.isEmpty()) delay(10)
                assertTrue(control.finish())
                capture.join()
            }
            assertEquals(76, samples.single().values[0].intValue)
            assertEquals(1, samples.single().values[2].intValue)
            assertTrue(manager.listeners.isEmpty())
        } finally { capture.cancelAndJoin() }
    }

}