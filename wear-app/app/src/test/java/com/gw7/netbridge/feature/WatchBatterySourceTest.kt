package com.gw7.netbridge.feature

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30, 34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchBatterySourceTest {
    @Test fun convertsLevelToPercentageAndRoundsHalfUp() {
        listOf(
            Round(0, 100, 0), Round(100, 100, 100), Round(1, 2, 50),
            Round(1, 8, 13), Round(2, 3, 67), Round(Int.MAX_VALUE, Int.MAX_VALUE, 100),
            Round(-1, 100, null), Round(101, 100, null), Round(1, 0, null),
            Round(1, -1, null), Round(1, null, null), Round(null, 100, null)
        ).forEach { (level, scale, expected) ->
            val intent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                level?.let { putExtra(BatteryManager.EXTRA_LEVEL, it) }
                scale?.let { putExtra(BatteryManager.EXTRA_SCALE, it) }
            }
            assertEquals("$level / $scale", expected, watchBatteryFromIntent(intent).level)
        }
    }

    @Test fun mapsChargingAndExternalPowerToWireValues() {
        val discharging = BatteryManager.BATTERY_STATUS_DISCHARGING
        val charging = BatteryManager.BATTERY_STATUS_CHARGING
        val full = BatteryManager.BATTERY_STATUS_FULL
        val notCharging = BatteryManager.BATTERY_STATUS_NOT_CHARGING
        val ac = BatteryManager.BATTERY_PLUGGED_AC
        val usb = BatteryManager.BATTERY_PLUGGED_USB
        val wireless = BatteryManager.BATTERY_PLUGGED_WIRELESS
        val dock = BatteryManager.BATTERY_PLUGGED_DOCK
        assertEquals(FeatureBattery(85, 0, false), watchBatteryFromIntent(battery(85, discharging, 0)))
        assertEquals(FeatureBattery(85, 1, true), watchBatteryFromIntent(battery(85, charging, ac)))
        assertEquals(FeatureBattery(85, 2, true), watchBatteryFromIntent(battery(85, full, usb)))
        assertEquals(FeatureBattery(85, 3, true), watchBatteryFromIntent(battery(85, notCharging, wireless)))
        assertEquals(FeatureBattery(85, 3, true), watchBatteryFromIntent(battery(85, notCharging, dock)))
        assertEquals(FeatureBattery(85, 255, false), watchBatteryFromIntent(battery(85, notCharging, 0)))
        assertEquals(FeatureBattery(85, 255, null), watchBatteryFromIntent(battery(85, 0, 16)))
        assertEquals(FeatureBattery(85, 255, true),
            watchBatteryFromIntent(battery(85, BatteryManager.BATTERY_STATUS_UNKNOWN, ac)))
        assertEquals(FeatureBattery(null, 255, null), watchBatteryFromIntent(Intent(Intent.ACTION_BATTERY_CHANGED)))
    }

    @Suppress("DEPRECATION")
    @Test fun deliversOneStickySampleAndUnregistersOnEachStop() {
        val app = RuntimeEnvironment.getApplication()
        val context: Context = app
        val looper = shadowOf(Looper.getMainLooper())
        val baselineReceivers = shadowOf(app).registeredReceivers.size
        val initial = battery(85, BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_PLUGGED_AC)
        context.sendStickyBroadcast(initial)
        looper.idle()
        val source = AndroidWatchBatterySource(context)
        val samples = mutableListOf<FeatureBattery>()
        repeat(2) {
            val stop = source.observe { samples.add(it) }
            assertEquals(listOf(FeatureBattery(85, 1, true)), samples)
            assertEquals(baselineReceivers + 1, shadowOf(app).registeredReceivers.size)
            looper.idle()
            assertEquals(1, samples.size)
            val update = battery(86, BatteryManager.BATTERY_STATUS_FULL, BatteryManager.BATTERY_PLUGGED_AC)
            context.sendBroadcast(update)
            looper.idle()
            assertEquals(FeatureBattery(86, 2, true), samples.last())
            stop()
            stop()
            assertEquals(baselineReceivers, shadowOf(app).registeredReceivers.size)
            context.sendBroadcast(update)
            looper.idle()
            assertEquals(2, samples.size)
            samples.clear()
        }
    }

    private data class Round(val level: Int?, val scale: Int?, val expected: Int?)

    private fun battery(level: Int, status: Int, plugged: Int) = Intent(Intent.ACTION_BATTERY_CHANGED)
        .putExtra(BatteryManager.EXTRA_LEVEL, level)
        .putExtra(BatteryManager.EXTRA_SCALE, 100)
        .putExtra(BatteryManager.EXTRA_STATUS, status)
        .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
}
