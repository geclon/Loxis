package com.gw7.netbridge.feature

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

internal class SleepPowerSavingController(
    context: Context,
    private val writeInt: (String, Int) -> Boolean = { key, value ->
        Settings.Global.putInt(context.contentResolver, key, value)
    }
) {
    private val resolver = context.contentResolver
    private val preferences = context.getSharedPreferences("sleep_power_saving", Context.MODE_PRIVATE)

    private val power = context.getSystemService(PowerManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val restoreAfterManualOff = Runnable { reconcileManualOff() }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            // Let the Samsung quick settings tile finish restoring its own options.
            handler.removeCallbacks(restoreAfterManualOff)
            handler.postDelayed(restoreAfterManualOff, 350L)
        }
    }

    fun startObserving() {
        resolver.registerContentObserver(Settings.Global.getUriFor(LOW_POWER), false, observer)
        reconcileManualOff()
    }

    fun stopObserving() {
        resolver.unregisterContentObserver(observer)
        handler.removeCallbacks(restoreAfterManualOff)
    }

    private fun hasSavedSettings() = AUXILIARY_SETTINGS.keys.any { preferences.contains("saved_$it") }

    @Synchronized
    private fun reconcileManualOff() {
        if (!preferences.getBoolean(OWNS_CHANGE, false) && !hasSavedSettings()) return
        if (Settings.Global.getInt(resolver, LOW_POWER, -1) != 0) return
        // Never turn the system mode off from the observer, even if the user re-enables it.
        Log.i(TAG, "Restoring Sleep settings after external power saver shutdown: " + restoreSettings())
    }

    @Synchronized
    fun applyAndVerify(enabled: Boolean): FeatureQuietAck {
        val result = setEnabled(enabled)
        val setting = Settings.Global.getInt(resolver, LOW_POWER, -1)
        val actual = power?.isPowerSaveMode
        val status = when {
            result != FeatureStatus.OK -> result
            setting != (if (enabled) 1 else 0) -> FeatureStatus.FAILED
            // PowerManager may lag behind Settings.Global. The phone retries BUSY once.
            actual != enabled -> FeatureStatus.BUSY
            else -> FeatureStatus.OK
        }
        Log.i(TAG, "Sleep requested=$enabled low_power=$setting active=$actual status=$status")
        return FeatureQuietAck(status, actual == true)
    }

    @Synchronized
    fun setEnabled(enabled: Boolean): FeatureStatus {
        val ownsChange = preferences.getBoolean(OWNS_CHANGE, false)
        return try {
            val active = Settings.Global.getInt(resolver, LOW_POWER, 0) == 1
            if (enabled) {
                if (active && !ownsChange) return FeatureStatus.OK
                // Record ownership first so a process restart cannot strand power saving on.
                if (!ownsChange && !recordOwnership(true)) return FeatureStatus.FAILED
                if (!active) {
                    val status = try {
                        if (writeSetting(true)) FeatureStatus.OK else FeatureStatus.FAILED
                    } catch (_: SecurityException) {
                        FeatureStatus.DENIED
                    }
                    if (status != FeatureStatus.OK) {
                        if (!ownsChange) {
                            runCatching { writeInt(LOW_POWER, 0) }
                            recordOwnership(false)
                        }
                        return status
                    }
                }
                for ((key, target) in AUXILIARY_SETTINGS) runCatching {
                    val original = Settings.Global.getInt(resolver, key)
                    if (original == target) return@runCatching
                    val saved = "saved_$key"
                    if (preferences.contains(saved) || preferences.edit().putInt(saved, original).commit()) {
                        writeInt(key, target)
                    }
                }
                FeatureStatus.OK
            } else {
                // An independently enabled power saver belongs to the user.
                if (active && !ownsChange) return FeatureStatus.DENIED
                if (active && !writeSetting(false)) return FeatureStatus.FAILED
                if (!ownsChange && !hasSavedSettings()) return FeatureStatus.OK
                restoreSettings()
            }
        } catch (_: SecurityException) {
            FeatureStatus.DENIED
        }
    }

    private fun restoreSettings(): FeatureStatus {
        val cleanup = preferences.edit()
        var allRestored = true
        for (key in AUXILIARY_SETTINGS.keys) {
            val saved = "saved_$key"
            if (!preferences.contains(saved)) continue
            val restored = runCatching {
                val original = preferences.getInt(saved, 0)
                val current = Settings.Global.getInt(resolver, key)
                if (current == original) return@runCatching true
                val accepted = writeInt(key, original)
                val actual = Settings.Global.getInt(resolver, key)
                if (actual != original) {
                    Log.w(TAG, "Failed to restore $key: expected=$original actual=$actual accepted=$accepted")
                }
                actual == original
            }.onFailure {
                Log.w(TAG, "Failed to restore $key: ${it.javaClass.simpleName}")
            }.getOrDefault(false)
            if (restored) cleanup.remove(saved)
            else allRestored = false
        }
        cleanup.putBoolean(OWNS_CHANGE, false)
        return if (cleanup.commit() && allRestored) FeatureStatus.OK else FeatureStatus.FAILED
    }

    private fun writeSetting(enabled: Boolean): Boolean {
        val value = if (enabled) 1 else 0
        return writeInt(LOW_POWER, value) &&
            Settings.Global.getInt(resolver, LOW_POWER, 0) == value
    }

    private fun recordOwnership(owned: Boolean): Boolean =
        preferences.edit().putBoolean(OWNS_CHANGE, owned).commit()

    private companion object {
        const val TAG = "SleepPowerSaving"
        val AUXILIARY_SETTINGS = mapOf(
            "ambient_tilt_to_wake" to 0,
            "ambient_touch_to_wake" to 0,
            "setting_wake_by_turning_bezel" to 0,
            "restricted_device_performance" to 1,
            "low_power_back_data_off" to 1
        )
        const val LOW_POWER = "low_power"
        const val OWNS_CHANGE = "owns_change"
    }
}
