package com.gw7.netbridge

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SYSPROXY_RECOVERY_HOLD_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SYSPROXY_RECOVERY_START_DELAY_MS
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class SysProxyRecoveryCoordinatorTest {
    private val context = RuntimeEnvironment.getApplication()
    private val resolver = context.contentResolver
    private val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private val coordinator = SysProxyRecoveryCoordinator(context, Handler(Looper.getMainLooper())) { false }

    @Before
    fun seedSettings() {
        WearSysProxySettingsEnforcer.resetRuntimeTypeKickGuardForTest()
        shadowOf(context).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE, 3)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_FORCE_BLE_MODE, 1)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_PAIRED_DEVICE_OS_TYPE, 1)
        Settings.Global.putLong(resolver, WearSysProxySettingsEnforcer.KEY_BLUETOOTH_DISABLED_PROFILES, 0L)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_USER_HFP_CLIENT_SETTING, 1)
    }

    @After
    fun cleanUpRecovery() {
        try {
            coordinator.cancel("test cleanup")
            SysProxySettingsJobService.cancel(context)
        } finally {
            WearSysProxySettingsEnforcer.resetRuntimeTypeKickGuardForTest()
        }
    }

    @Test
    fun kicksAfterStartDelayAndRestoresAfterHold() {
        coordinator.schedule(SYSPROXY_RECOVERY_START_DELAY_MS, "Bluetooth on")
        advance(SYSPROXY_RECOVERY_START_DELAY_MS - 1L)
        assertRuntimeType(3)

        advance(1L)
        assertRuntimeType(2)
        advance(SYSPROXY_RECOVERY_HOLD_MS - 1L)
        assertRuntimeType(2)

        advance(1L)
        assertRuntimeType(3)
    }

    @Test
    fun skipsPendingKickIfBluetoothIsDisabledAtDispatch() {
        coordinator.schedule(SYSPROXY_RECOVERY_START_DELAY_MS, "Bluetooth on")
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        advance(SYSPROXY_RECOVERY_START_DELAY_MS)

        assertRuntimeType(3)
        advance(SYSPROXY_RECOVERY_HOLD_MS)
        assertRuntimeType(3)
    }

    @Test
    fun cancelRestoresRuntimeTypeImmediatelyDuringKick() {
        coordinator.schedule(0L, "manual")
        advance(0L)
        assertRuntimeType(2)

        coordinator.cancel("Bluetooth off")

        assertRuntimeType(3)
        advance(SYSPROXY_RECOVERY_HOLD_MS)
        assertRuntimeType(3)
    }

    @Test
    fun duplicateScheduleDuringKickDoesNotExtendHoldOrStartAnotherKick() {
        coordinator.schedule(0L, "first")
        advance(0L)
        assertRuntimeType(2)
        advance(1L)
        coordinator.schedule(0L, "immediate duplicate")
        advance(0L)
        assertRuntimeType(2)
        coordinator.schedule(SYSPROXY_RECOVERY_HOLD_MS + 1L, "delayed duplicate")

        advance(SYSPROXY_RECOVERY_HOLD_MS - 1L)
        assertRuntimeType(3)
        advance(2L)
        assertRuntimeType(3)
    }

    @Test
    fun bootKickWaitsForBluetoothAndRunsOnceAcrossServiceRecreation() {
        Settings.Global.putInt(resolver, Settings.Global.BOOT_COUNT, 18)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        coordinator.scheduleAtBootIfNeeded()
        advance(SYSPROXY_RECOVERY_START_DELAY_MS)
        assertRuntimeType(3)

        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        coordinator.scheduleAtBootIfNeeded()
        advance(SYSPROXY_RECOVERY_START_DELAY_MS - 1)
        coordinator.scheduleAtBootIfNeeded()
        assertRuntimeType(3)
        advance(1L)
        assertRuntimeType(0)
        advance(SYSPROXY_RECOVERY_HOLD_MS)
        assertRuntimeType(3)

        val restarted = SysProxyRecoveryCoordinator(context, Handler(Looper.getMainLooper())) { false }
        restarted.scheduleAtBootIfNeeded()
        advance(SYSPROXY_RECOVERY_START_DELAY_MS)
        assertRuntimeType(3)
    }

    @Test
    fun android17LeavesLegacySocketModeAlone() {
        Settings.Global.putInt(resolver, Settings.Global.BOOT_COUNT, 19)
        val android17 = SysProxyRecoveryCoordinator(context, Handler(Looper.getMainLooper()), sdk = 37) { false }
        android17.scheduleAtBootIfNeeded()
        android17.schedule(0L, "manual")
        advance(SYSPROXY_RECOVERY_START_DELAY_MS)
        assertRuntimeType(3)
    }

    private fun assertRuntimeType(expected: Int) {
        assertEquals(expected, Settings.Global.getInt(resolver, WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE, -1))
        assertEquals(expected != 3, WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())
    }
}
