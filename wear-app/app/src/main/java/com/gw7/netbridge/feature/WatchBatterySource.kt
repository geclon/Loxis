package com.gw7.netbridge.feature

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.util.Log

internal fun interface WatchBatterySource {
    fun observe(onBattery: (FeatureBattery) -> Unit): () -> Unit
}

internal class AndroidWatchBatterySource(private val context: Context) : WatchBatterySource {
    override fun observe(onBattery: (FeatureBattery) -> Unit): () -> Unit {
        var observing = true
        var readSticky = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!observing || intent.action != Intent.ACTION_BATTERY_CHANGED) return
                if (isInitialStickyBroadcast) {
                    if (readSticky) return
                    readSticky = true
                }
                onBattery(watchBatteryFromIntent(intent))
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = try {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
        } catch (_: SecurityException) {
            Log.w("WatchBattery", "Battery broadcast registration failed")
            return {}
        }
        if (!readSticky && sticky?.action == Intent.ACTION_BATTERY_CHANGED) {
            readSticky = true
            onBattery(watchBatteryFromIntent(sticky))
        }
        return {
            if (observing) {
                observing = false
                context.unregisterReceiver(receiver)
            }
        }
    }
}

internal fun watchBatteryFromIntent(intent: Intent): FeatureBattery {
    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    val percentage = if (scale > 0 && level in 0..scale) {
        ((100L * level + scale / 2) / scale).toInt()
    } else null
    val externalPower = when (intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
        0 -> false
        BatteryManager.BATTERY_PLUGGED_AC, BatteryManager.BATTERY_PLUGGED_USB,
        BatteryManager.BATTERY_PLUGGED_WIRELESS, BatteryManager.BATTERY_PLUGGED_DOCK -> true
        else -> null
    }
    val charging = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
        BatteryManager.BATTERY_STATUS_DISCHARGING -> 0
        BatteryManager.BATTERY_STATUS_CHARGING -> 1
        BatteryManager.BATTERY_STATUS_FULL -> 2
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> if (externalPower == true) 3 else 255
        else -> 255
    }
    return FeatureBattery(percentage, charging, externalPower)
}
