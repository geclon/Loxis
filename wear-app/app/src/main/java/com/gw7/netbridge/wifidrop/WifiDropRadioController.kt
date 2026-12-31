package com.gw7.netbridge.wifidrop

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.Log
import com.gw7.netbridge.wifidrop.WifiDropRadioController.Companion.KEY_CLOCKWORK_WIFI_SETTING
import com.gw7.netbridge.wifidrop.WifiDropRadioController.Companion.KEY_DISABLE_WIFI_MEDIATOR
import com.gw7.netbridge.wifidrop.WifiDropRadioController.Companion.KEY_WIFI_HW_LOW_POWER_MODE
import com.gw7.netbridge.wifidrop.WifiDropRadioController.Companion.KEY_WIFI_P2P_USAGE
import java.util.concurrent.atomic.AtomicLong

internal interface WifiRadioSettingsAdapter {
    fun hasWriteSecureSettings(): Boolean
    fun isWifiEnabled(): Boolean
    fun readClockworkWifiSetting(): String?
    fun readDisableWifiMediator(): Int
    fun writeDisableWifiMediator(value: Int): Boolean
    fun readWifiP2pUsage(): Int
    fun writeWifiP2pUsage(value: Int): Boolean
    fun readWifiHwLowPowerMode(): Int
    fun writeWifiHwLowPowerMode(value: Int): Boolean
    fun readPersistedAcquired(): Boolean
    fun writePersistedAcquired(acquired: Boolean)
    fun readPersistedStartedWithSettingOff(): Boolean
    fun writePersistedStartedWithSettingOff(startedOff: Boolean)
    fun readPersistedHwLowPowerActive(): Boolean
    fun writePersistedHwLowPowerActive(active: Boolean)
    fun sleepMs(ms: Long)
    fun runAsync(block: () -> Unit)
}

internal class AndroidWifiRadioSettingsAdapter(context: Context) : WifiRadioSettingsAdapter {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("wifi_drop_radio", Context.MODE_PRIVATE)

    override fun hasWriteSecureSettings(): Boolean =
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    override fun isWifiEnabled(): Boolean = app.getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    override fun readClockworkWifiSetting(): String? =
        runCatching { Settings.System.getString(app.contentResolver, KEY_CLOCKWORK_WIFI_SETTING) }.getOrNull()

    override fun readDisableWifiMediator(): Int =
        runCatching { Settings.Global.getInt(app.contentResolver, KEY_DISABLE_WIFI_MEDIATOR, 0) }.getOrDefault(0)

    override fun writeDisableWifiMediator(value: Int): Boolean =
        writeGlobalInt(KEY_DISABLE_WIFI_MEDIATOR, value)

    override fun readWifiP2pUsage(): Int =
        runCatching { Settings.Global.getInt(app.contentResolver, KEY_WIFI_P2P_USAGE, 0) }.getOrDefault(0)

    override fun writeWifiP2pUsage(value: Int): Boolean =
        writeGlobalInt(KEY_WIFI_P2P_USAGE, value)

    override fun readWifiHwLowPowerMode(): Int =
        runCatching { Settings.Global.getInt(app.contentResolver, KEY_WIFI_HW_LOW_POWER_MODE, 0) }.getOrDefault(0)

    override fun writeWifiHwLowPowerMode(value: Int): Boolean =
        writeGlobalInt(KEY_WIFI_HW_LOW_POWER_MODE, value)

    override fun readPersistedAcquired(): Boolean = preferences.getBoolean("acquired_by_drop", false)

    override fun writePersistedAcquired(acquired: Boolean) {
        preferences.edit().putBoolean("acquired_by_drop", acquired).apply()
    }

    override fun readPersistedStartedWithSettingOff(): Boolean =
        preferences.getBoolean("started_with_setting_off", false)

    override fun writePersistedStartedWithSettingOff(startedOff: Boolean) {
        preferences.edit().putBoolean("started_with_setting_off", startedOff).apply()
    }

    override fun readPersistedHwLowPowerActive(): Boolean = preferences.getBoolean("hw_low_power_active", false)

    override fun writePersistedHwLowPowerActive(active: Boolean) {
        val editor = preferences.edit().putBoolean("hw_low_power_active", active)
        if (active) {
            check(editor.commit()) { "Could not persist the Wi-Fi hardware low-power recovery flag" }
        } else {
            editor.apply()
        }
    }

    override fun sleepMs(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun runAsync(block: () -> Unit) {
        Thread(block, "WifiDropRadioRelease").apply {
            isDaemon = true
            start()
        }
    }

    private fun writeGlobalInt(key: String, value: Int): Boolean = try {
        Settings.Global.putInt(app.contentResolver, key, value)
    } catch (_: RuntimeException) {
        false
    }
}

class WifiDropRadioController internal constructor(private val adapter: WifiRadioSettingsAdapter) {
    constructor(context: Context) : this(AndroidWifiRadioSettingsAdapter(context))

    private val lock = Any()
    private val generation = AtomicLong(0)
    @Volatile private var acquiredByDrop = false

    fun acquireWifiForDrop(): Boolean = acquireWifiForDrop { true }

    internal fun acquireWifiForDrop(isModeActive: () -> Boolean): Boolean {
        if (!adapter.hasWriteSecureSettings()) return false
        val opGen: Long
        val needsResetDelay: Boolean
        synchronized(lock) {
            if (!isModeActive()) return false
            opGen = generation.incrementAndGet()
            val hadHwLowPower = adapter.readPersistedHwLowPowerActive() || adapter.readWifiHwLowPowerMode() != 0
            if (hadHwLowPower) {
                adapter.writeWifiHwLowPowerMode(0)
                adapter.writePersistedHwLowPowerActive(false)
            }
            if (acquiredByDrop && adapter.isWifiEnabled()) return true
            if (!acquiredByDrop && !adapter.readPersistedAcquired() && !hadHwLowPower &&
                adapter.isWifiEnabled() && adapter.readClockworkWifiSetting() == "on"
            ) return false

            acquiredByDrop = true
            adapter.writePersistedAcquired(true)
            adapter.writePersistedStartedWithSettingOff(
                hadHwLowPower || adapter.readClockworkWifiSetting() != "on"
            )

            val hadStaleP2p = adapter.readWifiP2pUsage() != 0
            if (hadStaleP2p) adapter.writeWifiP2pUsage(0)
            val prevDisableMediator = adapter.readDisableWifiMediator()
            // Toggle the setting from off to on to request Wi-Fi.
            if (prevDisableMediator != 0) adapter.writeDisableWifiMediator(0)
            needsResetDelay = hadHwLowPower || hadStaleP2p || prevDisableMediator != 0
        }
        if (needsResetDelay) adapter.sleepMs(STALE_RESET_DELAY_MS)

        synchronized(lock) {
            if (generation.get() != opGen || !acquiredByDrop) return false
            if (!isModeActive()) {
                acquiredByDrop = false
                adapter.writePersistedAcquired(false)
                adapter.writePersistedStartedWithSettingOff(false)
                return false
            }
            val wrote = adapter.writeDisableWifiMediator(1)
            if (!wrote) {
                acquiredByDrop = false
                adapter.writePersistedAcquired(false)
                adapter.writePersistedStartedWithSettingOff(false)
                return false
            }
            runCatching { Log.i(TAG, "Enabled Watch Wi-Fi for GW7 Drop (cw_disable_wifimediator=1)") }
            return true
        }
    }

    fun releaseWifiForDrop(): Boolean {
        val releaseGen = generation.incrementAndGet()
        val wrote: Boolean
        val shouldAwaitHwLowPowerReset: Boolean
        synchronized(lock) {
            val wasOwned = acquiredByDrop || adapter.readPersistedAcquired()
            val hadHwLowPower = adapter.readPersistedHwLowPowerActive()
            val startedOff = adapter.readPersistedStartedWithSettingOff()
            if (!wasOwned && !hadHwLowPower) return false

            acquiredByDrop = false
            adapter.writePersistedAcquired(false)
            adapter.writePersistedStartedWithSettingOff(false)
            if (!adapter.hasWriteSecureSettings()) return false

            if (adapter.readWifiP2pUsage() != 0) adapter.writeWifiP2pUsage(0)
            if (hadHwLowPower) {
                adapter.writeWifiHwLowPowerMode(0)
                adapter.writePersistedHwLowPowerActive(false)
            }
            wrote = if (wasOwned) adapter.writeDisableWifiMediator(0) else true
            shouldAwaitHwLowPowerReset = if (wrote && wasOwned && startedOff && !hadHwLowPower) {
                val persisted = runCatching { adapter.writePersistedHwLowPowerActive(true) }.isSuccess
                val pulsed = persisted && adapter.writeWifiHwLowPowerMode(1)
                if (!pulsed) adapter.writePersistedHwLowPowerActive(false)
                pulsed
            } else {
                false
            }
            if (shouldAwaitHwLowPowerReset) {
                runCatching { Log.i(TAG, "Pulsing wifi_hw_low_power_mode=1 to power off Watch Wi-Fi") }
            }
            if (wrote && wasOwned) {
                runCatching { Log.i(TAG, "Released Watch Wi-Fi for GW7 Drop (cw_disable_wifimediator=0)") }
            }
        }
        if (shouldAwaitHwLowPowerReset) {
            adapter.runAsync { completeHwLowPowerReset(releaseGen) }
        }
        return wrote
    }

    private fun completeHwLowPowerReset(releaseGen: Long) {
        try {
            repeat(HW_LOW_POWER_POLL_COUNT) {
                adapter.sleepMs(HW_LOW_POWER_POLL_MS)
                if (generation.get() != releaseGen) return
                if (!adapter.isWifiEnabled() && adapter.readClockworkWifiSetting() != "on") return
            }
        } finally {
            synchronized(lock) {
                if (adapter.readPersistedHwLowPowerActive()) {
                    adapter.writeWifiHwLowPowerMode(0)
                    adapter.writePersistedHwLowPowerActive(false)
                }
            }
        }
    }

    fun cleanupStaleAcquireIfNeeded(): Boolean {
        synchronized(lock) {
            if (!adapter.readPersistedAcquired() && !adapter.readPersistedHwLowPowerActive()) return false
        }
        return releaseWifiForDrop()
    }

    companion object {
        const val KEY_DISABLE_WIFI_MEDIATOR = "cw_disable_wifimediator"
        const val KEY_WIFI_P2P_USAGE = "wifiP2pUsage"
        const val KEY_WIFI_HW_LOW_POWER_MODE = "wifi_hw_low_power_mode"
        const val KEY_CLOCKWORK_WIFI_SETTING = "clockwork_wifi_setting"
        const val STALE_RESET_DELAY_MS = 150L
        const val HW_LOW_POWER_POLL_COUNT = 25
        const val HW_LOW_POWER_POLL_MS = 200L
        private const val TAG = "WifiDropRadio"
    }
}
