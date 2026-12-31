package com.gw7.netbridge.wifidrop

import com.gw7.netbridge.wifidrop.WifiDropRadioController.Companion.HW_LOW_POWER_POLL_COUNT
import com.gw7.netbridge.wifidrop.WifiDropRadioController.Companion.HW_LOW_POWER_POLL_MS
import com.gw7.netbridge.wifidrop.WifiDropRadioController.Companion.STALE_RESET_DELAY_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread

class WifiDropRadioControllerTest {
    @Test
    fun acquiresAndReleasesWifiWhenOff() {
        val adapter = FakeRadioSettings()
        val controller = WifiDropRadioController(adapter)

        assertTrue(controller.acquireWifiForDrop())
        assertEquals(listOf(1), adapter.disableMediatorWrites)
        assertTrue(adapter.p2pUsageWrites.isEmpty())
        assertTrue(adapter.persistedAcquired)
        assertTrue(adapter.persistedStartedWithSettingOff)
        adapter.wifiEnabled = true
        adapter.clockworkSetting = "on"

        assertTrue(controller.releaseWifiForDrop())
        assertEquals(listOf(1, 0), adapter.disableMediatorWrites)
        assertEquals(listOf(true, false), adapter.acquiredWrites)
        assertEquals(listOf(true, false), adapter.startedOffWrites)
        assertFalse(adapter.persistedAcquired)
        assertFalse(adapter.persistedStartedWithSettingOff)
        assertEquals(listOf(1), adapter.hwLowPowerWrites)
        assertTrue(adapter.persistedHwLowPowerActive)
        assertTrue(adapter.sleeps.isEmpty())

        adapter.onSleep = { ms ->
            assertEquals(HW_LOW_POWER_POLL_MS, ms)
            assertEquals(listOf(1), adapter.hwLowPowerWrites)
            when (adapter.sleeps.size) {
                1 -> adapter.clockworkSetting = "off"
                2 -> {
                    adapter.wifiEnabled = false
                    adapter.clockworkSetting = "on"
                }
                3 -> adapter.clockworkSetting = "off"
                else -> error("Unexpected extra hardware low-power poll")
            }
        }
        adapter.asyncBlocks.single().invoke()

        assertEquals(List(3) { HW_LOW_POWER_POLL_MS }, adapter.sleeps)
        assertEquals(listOf(1, 0), adapter.hwLowPowerWrites)
        assertFalse(adapter.persistedHwLowPowerActive)
    }

    @Test
    fun leavesManuallyEnabledWifiUntouched() {
        val adapter = FakeRadioSettings(wifiEnabled = true, clockworkSetting = "on")
        val controller = WifiDropRadioController(adapter)

        assertFalse(controller.acquireWifiForDrop())
        assertFalse(controller.releaseWifiForDrop())
        assertTrue(adapter.disableMediatorWrites.isEmpty())
        assertTrue(adapter.p2pUsageWrites.isEmpty())
        assertTrue(adapter.acquiredWrites.isEmpty())
        assertTrue(adapter.hwLowPowerWrites.isEmpty())
        assertTrue(adapter.asyncBlocks.isEmpty())
    }

    @Test
    fun acquiresWifiWhenWearOsHasPutItToSleep() {
        val adapter = FakeRadioSettings(clockworkSetting = "on")
        val controller = WifiDropRadioController(adapter)

        assertTrue(controller.acquireWifiForDrop())
        assertTrue(adapter.persistedAcquired)
        assertFalse(adapter.persistedStartedWithSettingOff)
        assertTrue(controller.releaseWifiForDrop())
        assertFalse(adapter.persistedAcquired)
        assertEquals(listOf(1, 0), adapter.disableMediatorWrites)
        assertTrue(adapter.hwLowPowerWrites.isEmpty())
        assertTrue(adapter.asyncBlocks.isEmpty())
    }

    @Test
    fun resetsStaleDisableMediatorBeforeRequestingWifi() {
        val adapter = FakeRadioSettings(disableWifiMediator = 1)
        val controller = WifiDropRadioController(adapter)
        adapter.onSleep = { ms ->
            assertEquals(STALE_RESET_DELAY_MS, ms)
            assertEquals(listOf(0), adapter.disableMediatorWrites)
        }

        assertTrue(controller.acquireWifiForDrop())
        assertEquals(listOf(0, 1), adapter.disableMediatorWrites)
        assertEquals(listOf(STALE_RESET_DELAY_MS), adapter.sleeps)
    }

    @Test
    fun clearsStaleP2pUsageFromOlderApkBeforeEnablingWifi() {
        val adapter = FakeRadioSettings(wifiP2pUsage = 1)
        val controller = WifiDropRadioController(adapter)
        adapter.onSleep = { ms ->
            assertEquals(STALE_RESET_DELAY_MS, ms)
            assertEquals(listOf(0), adapter.p2pUsageWrites)
            assertTrue(adapter.disableMediatorWrites.isEmpty())
        }

        assertTrue(controller.acquireWifiForDrop())
        assertEquals(listOf(0), adapter.p2pUsageWrites)
        assertEquals(listOf(1), adapter.disableMediatorWrites)
        assertEquals(listOf(STALE_RESET_DELAY_MS), adapter.sleeps)
    }

    @Test
    fun newAcquireDuringHwLowPowerPulseCancelsResetAndReenablesWifi() {
        val adapter = FakeRadioSettings()
        val controller = WifiDropRadioController(adapter)

        assertTrue(controller.acquireWifiForDrop())
        adapter.wifiEnabled = true
        adapter.clockworkSetting = "on"

        assertTrue(controller.releaseWifiForDrop())
        adapter.onSleep = { ms ->
            assertEquals(HW_LOW_POWER_POLL_MS, ms)
            assertEquals(1, adapter.wifiHwLowPowerMode)
            assertTrue(adapter.persistedHwLowPowerActive)
            adapter.onSleep = { resetMs ->
                assertEquals(STALE_RESET_DELAY_MS, resetMs)
                assertEquals(listOf(1, 0), adapter.hwLowPowerWrites)
                assertEquals(listOf(1, 0), adapter.disableMediatorWrites)
                assertFalse(adapter.persistedHwLowPowerActive)
            }
            assertTrue(controller.acquireWifiForDrop())
        }
        adapter.asyncBlocks.single().invoke()

        assertEquals(listOf(HW_LOW_POWER_POLL_MS, STALE_RESET_DELAY_MS), adapter.sleeps)
        assertEquals(listOf(1, 0), adapter.hwLowPowerWrites)
        assertEquals(listOf(1, 0, 1), adapter.disableMediatorWrites)
        assertTrue(adapter.persistedAcquired)
        assertTrue(adapter.persistedStartedWithSettingOff)
        assertFalse(adapter.persistedHwLowPowerActive)
    }

    @Test
    fun hwLowPowerResetAlwaysRestoresZeroOnPollTimeout() {
        val adapter = FakeRadioSettings()
        val controller = WifiDropRadioController(adapter)

        assertTrue(controller.acquireWifiForDrop())
        adapter.wifiEnabled = true
        adapter.clockworkSetting = "on"
        assertTrue(controller.releaseWifiForDrop())
        assertEquals(listOf(1), adapter.hwLowPowerWrites)
        adapter.asyncBlocks.single().invoke()

        assertEquals(List(HW_LOW_POWER_POLL_COUNT) { HW_LOW_POWER_POLL_MS }, adapter.sleeps)
        assertEquals(listOf(1, 0), adapter.hwLowPowerWrites)
        assertEquals(0, adapter.wifiHwLowPowerMode)
        assertFalse(adapter.persistedHwLowPowerActive)
    }

    @Test
    fun clearsPersistedOwnershipAndHwLowPowerAfterACrash() {
        val adapter = FakeRadioSettings(
            disableWifiMediator = 1,
            wifiP2pUsage = 1,
            persistedAcquired = true,
            persistedStartedWithSettingOff = true,
            persistedHwLowPowerActive = true,
            wifiHwLowPowerMode = 1
        )
        val controller = WifiDropRadioController(adapter)

        assertTrue(controller.cleanupStaleAcquireIfNeeded())
        assertFalse(controller.cleanupStaleAcquireIfNeeded())
        assertEquals(listOf(0), adapter.hwLowPowerWrites)
        assertEquals(0, adapter.wifiHwLowPowerMode)
        assertFalse(adapter.persistedHwLowPowerActive)
        assertEquals(listOf(0), adapter.p2pUsageWrites)
        assertEquals(listOf(0), adapter.disableMediatorWrites)
        assertEquals(listOf(false), adapter.acquiredWrites)
        assertFalse(adapter.persistedAcquired)
        assertFalse(adapter.persistedStartedWithSettingOff)
        assertTrue(adapter.asyncBlocks.isEmpty())
    }

    @Test
    fun cleanupStaleAcquireClearsLeftoverHwLowPowerEvenWhenNotAcquired() {
        val adapter = FakeRadioSettings(
            persistedHwLowPowerActive = true,
            wifiHwLowPowerMode = 1
        )
        val controller = WifiDropRadioController(adapter)

        assertTrue(controller.cleanupStaleAcquireIfNeeded())
        assertFalse(controller.cleanupStaleAcquireIfNeeded())
        assertEquals(listOf(0), adapter.hwLowPowerWrites)
        assertEquals(0, adapter.wifiHwLowPowerMode)
        assertFalse(adapter.persistedHwLowPowerActive)
        assertTrue(adapter.disableMediatorWrites.isEmpty())
        assertTrue(adapter.asyncBlocks.isEmpty())
    }

    @Test
    fun skipsAcquisitionWithoutPermission() {
        val adapter = FakeRadioSettings(hasPermission = false)
        val controller = WifiDropRadioController(adapter)

        assertFalse(controller.acquireWifiForDrop())
        assertTrue(adapter.disableMediatorWrites.isEmpty())
        assertTrue(adapter.acquiredWrites.isEmpty())
    }

    @Test
    fun clearsOwnershipWhenTheEnableWriteFails() {
        val adapter = FakeRadioSettings(failEnableWrite = true)
        val controller = WifiDropRadioController(adapter)

        assertFalse(controller.acquireWifiForDrop())
        assertFalse(controller.releaseWifiForDrop())
        assertEquals(listOf(1), adapter.disableMediatorWrites)
        assertEquals(listOf(true, false), adapter.acquiredWrites)
        assertFalse(adapter.persistedAcquired)
        assertFalse(adapter.persistedStartedWithSettingOff)
    }

    @Test
    fun releaseDuringStaleResetPreventsTheEnableWrite() {
        val adapter = FakeRadioSettings(disableWifiMediator = 1)
        val controller = WifiDropRadioController(adapter)
        val sleeping = CountDownLatch(1)
        val resume = CountDownLatch(1)
        adapter.onSleep = {
            sleeping.countDown()
            check(resume.await(5, SECONDS))
        }
        val acquire = FutureTask { controller.acquireWifiForDrop() }
        thread(isDaemon = true) { acquire.run() }

        try {
            assertTrue(sleeping.await(5, SECONDS))
            assertTrue(controller.releaseWifiForDrop())
        } finally {
            resume.countDown()
        }

        assertFalse(acquire.get(5, SECONDS))
        assertEquals(0, adapter.disableWifiMediator)
        assertEquals(listOf(0, 0), adapter.disableMediatorWrites)
        assertFalse(adapter.persistedAcquired)
    }

    private class FakeRadioSettings(
        var wifiEnabled: Boolean = false,
        var clockworkSetting: String? = "off",
        var disableWifiMediator: Int = 0,
        var wifiP2pUsage: Int = 0,
        var wifiHwLowPowerMode: Int = 0,
        var persistedAcquired: Boolean = false,
        var persistedStartedWithSettingOff: Boolean = false,
        var persistedHwLowPowerActive: Boolean = false,
        private val hasPermission: Boolean = true,
        private val failEnableWrite: Boolean = false
    ) : WifiRadioSettingsAdapter {
        val disableMediatorWrites = mutableListOf<Int>()
        val p2pUsageWrites = mutableListOf<Int>()
        val hwLowPowerWrites = mutableListOf<Int>()
        val acquiredWrites = mutableListOf<Boolean>()
        val startedOffWrites = mutableListOf<Boolean>()
        val sleeps = mutableListOf<Long>()
        val asyncBlocks = mutableListOf<() -> Unit>()
        var onSleep: (Long) -> Unit = {}

        override fun hasWriteSecureSettings() = hasPermission
        override fun isWifiEnabled() = wifiEnabled
        override fun readClockworkWifiSetting() = clockworkSetting
        override fun readDisableWifiMediator() = disableWifiMediator
        override fun readWifiP2pUsage() = wifiP2pUsage
        override fun readWifiHwLowPowerMode() = wifiHwLowPowerMode
        override fun readPersistedAcquired() = persistedAcquired
        override fun readPersistedStartedWithSettingOff() = persistedStartedWithSettingOff
        override fun readPersistedHwLowPowerActive() = persistedHwLowPowerActive

        override fun writeDisableWifiMediator(value: Int): Boolean {
            disableMediatorWrites += value
            if (value == 1 && failEnableWrite) return false
            disableWifiMediator = value
            return true
        }

        override fun writeWifiP2pUsage(value: Int): Boolean {
            p2pUsageWrites += value
            wifiP2pUsage = value
            return true
        }

        override fun writeWifiHwLowPowerMode(value: Int): Boolean {
            if (value == 1) assertTrue(persistedHwLowPowerActive)
            hwLowPowerWrites += value
            wifiHwLowPowerMode = value
            return true
        }

        override fun writePersistedAcquired(acquired: Boolean) {
            acquiredWrites += acquired
            persistedAcquired = acquired
        }

        override fun writePersistedStartedWithSettingOff(startedOff: Boolean) {
            startedOffWrites += startedOff
            persistedStartedWithSettingOff = startedOff
        }

        override fun writePersistedHwLowPowerActive(active: Boolean) {
            persistedHwLowPowerActive = active
        }

        override fun sleepMs(ms: Long) {
            sleeps += ms
            onSleep(ms)
        }

        override fun runAsync(block: () -> Unit) {
            asyncBlocks += block
        }
    }
}
