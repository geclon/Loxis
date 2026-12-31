package com.gw7.netbridge.health.pixel

import android.Manifest
import android.hardware.Sensor
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.measure.Measure
import com.gw7.netbridge.health.measure.visibleOnWatch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PixelSensorProbeTest {
    @Test
    fun vendorTypesRequireExactPairAndNeverMatchPrivateSensors() {
        val extended = PixelProbeSensors.Candidate.EXTENDED
        assertTrue(extended.matches(131086, "com.google.sensor.heart_rate_extended"))
        assertFalse(extended.matches(131086, "com.vendor.other"))
        assertFalse(extended.matches(131087, "com.google.sensor.heart_rate_extended"))
        assertTrue(PixelProbeSensors.Candidate.TEMPERATURE.matches(65555, "com.google.sensor.skin_temperature"))
        assertTrue(PixelProbeSensors.Candidate.CADENCE.matches(131087, "com.google.sensor.step_cadence"))
        assertFalse(PixelProbeSensors.Candidate.CADENCE.matches(131087, null))
        assertTrue(PixelProbeSensors.Candidate.OFF_BODY.matches(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, "android.sensor.low_latency_offbody_detect"))
        assertTrue(PixelProbeSensors.Candidate.entries.none { it.matches(131123, "com.google.sensor.private") })
    }

    @Test
    fun foregroundPermissionRespectsTargetAndDoesNotRequireBackgroundGrant() {
        val heart = PixelProbeSensors.Candidate.HEART
        val extended = PixelProbeSensors.Candidate.EXTENDED
        val temperature = PixelProbeSensors.Candidate.TEMPERATURE
        val legacy = setOf(Manifest.permission.BODY_SENSORS)
        val granular = setOf(PixelProbeSensors.HEART_RATE_PERMISSION)
        assertTrue(heart.permitted(36, 30, legacy::contains))
        assertFalse(heart.permitted(36, 30, granular::contains))
        assertFalse(heart.permitted(36, 36, legacy::contains))
        assertTrue(heart.permitted(36, 36, granular::contains))
        assertTrue(extended.permitted(36, 30, granular::contains))
        assertFalse(extended.permitted(36, 30) { false })
        assertFalse(temperature.permitted(36, 30, granular::contains))
        assertTrue(temperature.permitted(36, 36) { it == PixelProbeSensors.TEMPERATURE_PERMISSION })
        assertFalse(PixelProbeSensors.Candidate.CADENCE.permitted(36, 30) { false })
        assertTrue(PixelProbeSensors.Candidate.CADENCE.permitted(36, 30) { it == Manifest.permission.ACTIVITY_RECOGNITION })
        assertTrue(PixelProbeSensors.Candidate.OFF_BODY.permitted(36, 30) { false })
    }

    @Test
    fun reportBoundsExamplesAndNeverExportsAbsoluteTimeOrNonFiniteFloats() {
        val events = ProbeEvents()
        repeat(10) { index ->
            events.add(1_000_000_000L + index * 20_000_000L, 3, FloatArray(80) { field ->
                if (field == 0) Float.NaN else (index + field).toFloat()
            })
        }
        events.add(1_170_000_000L, -1, floatArrayOf(Float.POSITIVE_INFINITY))
        val summary = events.summary(false)
        assertEquals(11, summary.getInt("eventCount"))
        assertEquals(1, summary.getInt("valuesSizeMin"))
        assertEquals(80, summary.getInt("valuesSizeMax"))
        assertEquals(1, summary.getInt("nonIncreasingTimestamps"))
        assertEquals(20.0, summary.getDouble("intervalMeanMs"), 0.01)
        assertFalse(summary.has("min"))
        assertFalse(summary.has("max"))
        assertFalse(summary.has("examples"))
        assertFalse(summary.toString().contains("1000000000"))
        val raw = events.summary(true)
        assertEquals(3, raw.getJSONArray("examples").length())
        assertEquals(32, raw.getJSONArray("examples").getJSONArray(0).length())
        assertTrue(raw.getJSONArray("examples").getJSONArray(0).isNull(0))
        assertTrue(raw.getJSONArray("min").isNull(0))
        assertTrue(raw.getBoolean("valuesTruncated"))
        assertEquals(1.0, raw.getJSONArray("min").getDouble(1), 0.0)
        assertEquals(10.0, raw.getJSONArray("max").getDouble(1), 0.0)
    }

    @Test
    fun noEventsAreNotZeroValuedMeasurements() {
        val empty = ProbeEvents().summary(true)
        assertEquals(0, empty.getInt("eventCount"))
        assertFalse(empty.has("valuesSizeMin"))
        assertFalse(empty.has("intervalMeanMs"))
        assertFalse(empty.has("examples"))
    }

    @Test
    fun nonSamsungMeasurementTilesNeedRealSupportedPublicRoute() {
        val caps = HealthCapabilities(
            samsung = setOf(HealthTrackers.ECG_ON_DEMAND, HealthTrackers.HEART_RATE_CONTINUOUS, HealthTrackers.SPO2_ON_DEMAND),
            public = setOf(HealthTrackers.HEART_RATE_CONTINUOUS),
        )
        assertTrue(Measure.HEART.visibleOnWatch(false, caps))
        assertTrue(Measure.BREATHING.visibleOnWatch(false, null))
        assertFalse(Measure.HEART.visibleOnWatch(false, null))
        assertFalse(Measure.VARIABILITY.visibleOnWatch(false, caps))
        assertFalse(Measure.STRESS.visibleOnWatch(false, caps))
        assertFalse(Measure.ECG.visibleOnWatch(false, caps))
        assertFalse(Measure.OXYGEN.visibleOnWatch(false, caps))
        assertTrue(Measure.ECG.visibleOnWatch(true, caps))
        assertTrue(Measure.VARIABILITY.visibleOnWatch(false,
            caps.copy(public = caps.public + HealthTrackers.HEART_BEAT_CONTINUOUS)))
    }
}
