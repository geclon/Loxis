package com.gw7.netbridge.health.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class BarometerSensorTest {

    @Test
    fun rejectsOutOfRangeAndNonFinitePressures() {
        val calc = BarometerElevationCalculator()
        assertNull(calc.update(Double.NaN, 1_000L))
        assertNull(calc.update(Double.POSITIVE_INFINITY, 2_000L))
        assertNull(calc.update(250.0, 3_000L))
        assertNull(calc.update(1150.0, 4_000L))
        assertNotNull(calc.update(1013.25, 5_000L))
    }

    @Test
    fun ignoresSmallNoiseInsideDeadbandAndAccumulatesRealClimbAndDescent() {
        val calc = BarometerElevationCalculator(
            seaLevelHpa = 1013.25,
            alpha = 1.0, // isolate deadband behavior
            deadbandMeters = 1.5,
        )

        val base = calc.update(1013.25, 1_000L)!!
        assertEquals(0.0, base.relativeAltitudeM, 0.01)
        assertEquals(0.0, base.elevationGainM, 0.01)
        assertEquals(0.0, base.elevationLossM, 0.01)

        // ~0.8 m jitter (< 1.5 m deadband) should not accumulate gain or loss.
        val jitter = calc.update(1013.15, 2_000L)!!
        assertEquals(0.0, jitter.elevationGainM, 0.001)
        assertEquals(0.0, jitter.elevationLossM, 0.001)

        // Drop pressure by ~1.2 hPa (~10 m climb) -> exceeds 1.5 m deadband.
        val climb = calc.update(1012.0, 3_000L)!!
        assertTrue(climb.elevationGainM > 9.0)
        assertEquals(0.0, climb.elevationLossM, 0.001)

        // Increase pressure back to sea level (~10 m descent).
        val descent = calc.update(1013.25, 4_000L)!!
        assertTrue(descent.elevationLossM > 9.0)
    }

    @Test
    fun emaSmoothingDampensSingleStepSpike() {
        val calc = BarometerElevationCalculator(alpha = 0.25, deadbandMeters = 1.5)
        calc.update(1013.25, 1_000L)
        val rawJump = BarometerElevationCalculator.altitudeMeters(1012.0) -
            BarometerElevationCalculator.altitudeMeters(1013.25)
        val smoothed = calc.update(1012.0, 2_000L)!!
        assertEquals(rawJump * 0.25, smoothed.relativeAltitudeM, 0.05)
    }

    @Test
    fun isSupportedReflectsPressureSensorPresence() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val manager = shadowOf(ctx.getSystemService(SensorManager::class.java))
        assertFalse(BarometerSensor.isSupported(ctx))

        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_PRESSURE))
        assertTrue(BarometerSensor.isSupported(ctx))
    }
}
