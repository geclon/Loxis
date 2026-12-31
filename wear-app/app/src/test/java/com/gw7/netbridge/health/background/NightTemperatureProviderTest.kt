package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.measure.Measure
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class NightTemperatureProviderTest {
    private fun point(t: Long, skin: Float = 34f, ambient: Float? = 23f, status: Int = 0,
                      tracker: String = HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS,
                      source: SensorSource = SensorSource.SAMSUNG) = SensorSample(tracker, t,
        listOf(SensorValue(floatValue = skin), SensorValue(floatValue = ambient), SensorValue(intValue = status)), source)

    @Test fun legacyFlagsNeverGrantContinuousTemperature() {
        val old = HealthSettings.samsungDefaults()
        assertTrue(old.sleepSpo2 && old.sleepSkinTemp)
        assertFalse(old.nightTemperature)
        val legacyJson = old.json().also { it.remove("nightTemperature") }
        assertFalse(HealthSettings.fromJson(legacyJson).nightTemperature)
        val chosenOnWatch = old.copy(sleepV2 = true, nightTemperature = true)
        assertTrue(HealthSettings.fromJson(chosenOnWatch.json()).nightTemperature)
        assertFalse(HealthSettings.fromJson(chosenOnWatch.json().apply {
            remove("shareNightTemperatureV1")
        }).nightTemperatureSharing)
        val sharing = chosenOnWatch.copy(shareNightTemperature = true)
        assertTrue(HealthSettings.fromJson(sharing.json()).nightTemperatureSharing)
        assertFalse(sharing.withWatchConsent(chosenOnWatch).nightTemperatureSharing)
        assertTrue(chosenOnWatch.withWatchConsent(sharing).nightTemperatureSharing)
        assertFalse(chosenOnWatch.withWatchConsent(old).nightTemperature)
        assertTrue(old.withWatchConsent(chosenOnWatch).nightTemperature)
        assertFalse(old.copy(overnight = false).withWatchConsent(chosenOnWatch).nightTemperature)
        assertFalse(HealthSettings.fromJson(chosenOnWatch.copy(sleepV2 = false).json()).nightTemperature)
        assertFalse(HealthSettings.fromJson(chosenOnWatch.copy(enabled = false).json()).nightTemperature)
    }

    @Test fun auxiliaryCapabilityIsFailClosedAndNeverSchedulesOnDemand() {
        fun capability(advertised: Boolean, blocked: Boolean, foreground: Boolean, background: Boolean, busy: Boolean = false) =
            NightAuxiliaryCapabilities.temperature(advertised, blocked, foreground, background, busy)
        assertEquals(AuxiliaryAvailability.POLICY_BLOCKED, capability(true, true, true, true))
        assertEquals(AuxiliaryAvailability.UNSUPPORTED, capability(false, false, true, true))
        assertEquals(AuxiliaryAvailability.PERMISSION_MISSING, capability(true, false, false, true))
        assertEquals(AuxiliaryAvailability.BACKGROUND_DENIED, capability(true, false, true, false))
        assertEquals(AuxiliaryAvailability.TEMPORARILY_BUSY, capability(true, false, true, true, true))
        assertEquals(AuxiliaryAvailability.AVAILABLE_CONTINUOUS, capability(true, false, true, true))
        assertEquals(AuxiliaryAvailability.UNSUPPORTED, NightAuxiliaryCapabilities.oxygen)
        assertEquals(AuxiliaryAvailability.UNSUPPORTED, NightAuxiliaryCapabilities.activityDay)
        assertEquals(setOf(HealthTrackers.SPO2_ON_DEMAND, HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND),
            HealthTrackers.foregroundOnly)
        assertEquals(30, Measure.OXYGEN.seconds)
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("android.permission.BODY_SENSORS", "android.permission.BODY_SENSORS_BACKGROUND")
        assertTrue(HealthPermissions.backgroundAllowedFor(app, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS, SensorSource.SAMSUNG))
        for (tracker in HealthTrackers.foregroundOnly)
            assertFalse(HealthPermissions.backgroundAllowedFor(app, tracker, SensorSource.SAMSUNG))
    }

    @Test fun elapsedLastBucketIsReturnedOnceAndRetainsObservedStatus() {
        val a = TemperatureMinuteAccumulator(0)
        a.add(point(50_000L), 50_000L)
        assertNull(a.finish(59_999L))
        val row = requireNotNull(a.finish(60_000L))
        assertEquals(50_000L, row.endMs)
        assertEquals(0.0, row.values.getValue("providerStatus"), 0.0)
        val wire = com.gw7.netbridge.health.sync.HealthWire
        wire.validate(wire.sanitizeForWire(row))
        assertTrue(runCatching { wire.validate(row) }.isFailure)
        assertNull(a.finish(120_000L))
        assertEquals(AuxiliaryAvailability.PROVIDER_FAILURE,
            NightAuxiliaryCapabilities.temperature(false, false, true, true,
                failure = com.gw7.netbridge.health.ipc.HealthFailure.SERVICE_DISCONNECTED))
    }

    @Test fun recordsOnlyMeasuredMinuteMeansAndSeparateAmbientCount() {
        val a = TemperatureMinuteAccumulator(1_000)
        fun add(sample: SensorSample) = a.add(sample, 180_000)
        assertNull(add(point(900))) // pre-session
        assertNull(add(point(1_200, 32f, 22f)))
        assertNull(add(point(1_200, 42f, 80f))) // duplicate
        assertNull(add(point(20_000, 35f, 27f, status = -1)))
        assertNull(add(point(45_000, 34f, null)))
        assertNull(add(point(50_000, Float.NaN, 23f)))
        assertNull(add(point(49_000, 44f))) // reordered
        assertNull(add(point(60_100, 42f, tracker = HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND)))
        val record = requireNotNull(add(point(60_200)))
        assertEquals("overnightTemperature", record.kind)
        assertEquals("samsung", record.source)
        assertEquals("measured", record.quality)
        assertEquals(1_200L, record.startMs)
        assertEquals(45_000L, record.endMs)
        assertEquals(33.0, record.values.getValue("skinTempCelsius"), 0.0)
        assertEquals(22.0, record.values.getValue("ambientTempCelsius"), 0.0)
        assertEquals(2.0, record.values.getValue("sampleCount"), 0.0)
        assertEquals(1.0, record.values.getValue("ambientSampleCount"), 0.0)
    }

    @Test fun shortOffBodyCannotRevivePendingTemperatureBucketAfterReturning() {
        val gate = NightTemperatureContactGate()
        val accumulator = TemperatureMinuteAccumulator(0)
        assertTrue(gate.valid { true })
        assertNull(accumulator.add(point(40_000), 45_000))
        gate.invalidate() // service invalidates synchronously, even with no temperature callback
        assertFalse(gate.valid { true }) // on-body returned, but this registration is retired
        assertNull(gate.finish(accumulator,60_000) { true })
        assertFalse(gate.valid { true }) // late callback still inadmissible
    }

    @Test fun emptyMissingAndOverflowMinutesNeverCreateInventedReadings() {
        val a = TemperatureMinuteAccumulator(0)
        assertNull(a.add(point(10, source = SensorSource.WEAR), 120_000))
        assertNull(a.add(point(10, status = -1), 120_000))
        assertNull(a.add(point(130_000), 120_000)) // future
        assertNull(a.add(point(60_010, ambient = Float.NaN), 120_000))
        val record = requireNotNull(a.add(point(120_010), 180_000))
        assertEquals(60_010L, record.startMs)
        assertEquals(record.startMs, record.endMs)
        assertEquals(1.0, record.values.getValue("sampleCount"), 0.0)
        assertEquals(0.0, record.values.getValue("ambientSampleCount"), 0.0)
        assertFalse(record.values.containsKey("ambientTempCelsius"))
        assertEquals(120_010L, requireNotNull(a.add(point(180_010, status = -1), 240_000)).startMs)
        assertNull(a.add(point(360_010), 360_010)) // no record for any empty minute

        val overflow = TemperatureMinuteAccumulator(0)
        repeat(TemperatureMinuteAccumulator.MAX_MINUTE_SAMPLES + 1) {
            assertNull(overflow.add(point(it.toLong()), 60_000))
        }
        assertNull(overflow.add(point(60_010), 120_000))
        val next = requireNotNull(overflow.add(point(120_010), 120_010))
        assertEquals(1.0, next.values.getValue("sampleCount"), 0.0)
    }

    @Test fun temperatureSharesSleepPowerAllowanceInSaverUntilLowBattery() {
        val app = RuntimeEnvironment.getApplication()
        val battery = app.getSystemService(android.os.BatteryManager::class.java)
        val power = app.getSystemService(android.os.PowerManager::class.java)
        shadowOf(power).setIsPowerSaveMode(true)
        shadowOf(battery).setIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY, 80)
        assertFalse(sleepPowerPaused(app))
        assertTrue(powerPaused(app))
        shadowOf(battery).setIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY, 15)
        assertTrue(sleepPowerPaused(app))
        assertTrue(powerPaused(app))
    }

}
