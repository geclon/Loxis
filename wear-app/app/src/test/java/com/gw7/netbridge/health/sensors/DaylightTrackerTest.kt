package com.gw7.netbridge.health.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import com.gw7.netbridge.health.sync.HealthWire
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DaylightTrackerTest {
    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        DaylightTracker.clear(ctx)
    }

    @After
    fun tearDown() {
        DaylightTracker.clear(ctx)
    }

    @Test
    fun accumulatorIgnoresIndoorLightAndEmitsValidWireRecordAfterOneMinute() {
        val acc = DaylightAccumulator()
        assertNull(acc.onSample(300f, 1_000L))
        assertNull(acc.onSample(999f, 61_000L))

        // Outdoor samples >= 1000 lux for 90 seconds (two 45s steps)
        assertNull(acc.onSample(2500f, 100_000L))
        assertNull(acc.onSample(3500f, 145_000L))
        assertNull(acc.onSample(4500f, 190_000L))

        // Transition indoors triggers window drain
        val window = acc.onSample(200f, 200_000L)
        assertNotNull(window)
        assertEquals(1.5, window!!.daylightMinutes, 0.001)
        assertEquals(4000.0, window.luxMedian, 0.001)
        assertEquals(2, window.sampleCount)

        val record = window.toHealthRecord()
        assertEquals(HealthWire.DAYLIGHT_V1, record.kind)
        assertEquals("wear", record.source)
        assertEquals("measured", record.quality)
        val encoded = HealthWire.encodeRecord(record)
        assertEquals(record, HealthWire.decodeRecord(encoded))
    }

    @Test
    fun accumulatorCapsLongGapAtMaxStepMs() {
        val acc = DaylightAccumulator(maxStepMs = 120_000L)
        assertNull(acc.onSample(5000f, 100_000L))
        // 10-minute gap should be capped to 2 minutes (120_000 ms)
        assertNull(acc.onSample(6000f, 700_000L))
        val window = acc.flush()
        assertNotNull(window)
        assertEquals(2.0, window!!.daylightMinutes, 0.001)
    }

    @Test
    fun optInDefaultsToFalseAndPersistsExplicitToggle() {
        assertFalse(DaylightTracker.isEnabled(ctx))
        assertFalse(DaylightTracker.startIfEnabled(ctx))

        val manager = shadowOf(ctx.getSystemService(SensorManager::class.java))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_LIGHT))
        assertTrue(DaylightTracker.isSupported(ctx))

        assertTrue(DaylightTracker.setEnabled(ctx, true))
        assertTrue(DaylightTracker.isEnabled(ctx))
        assertTrue(DaylightTracker.setEnabled(ctx, false))
        assertFalse(DaylightTracker.isEnabled(ctx))

        DaylightTracker.clear(ctx)
        assertFalse(DaylightTracker.isEnabled(ctx))
        assertEquals(0.0, DaylightTracker.todayMinutes(ctx), 0.001)
    }

    @Test
    fun startIfEnabledWorksFromThreadWithoutLooper() {
        val manager = shadowOf(ctx.getSystemService(SensorManager::class.java))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_LIGHT))
        assertTrue(DaylightTracker.setEnabled(ctx, true))
        DaylightTracker.stop()
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = Thread { ok.set(DaylightTracker.startIfEnabled(ctx)) }
        worker.start()
        worker.join(5_000)
        assertTrue(ok.get())
    }
}
