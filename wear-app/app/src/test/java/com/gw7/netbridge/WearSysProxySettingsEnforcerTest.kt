package com.gw7.netbridge

import android.Manifest
import android.app.job.JobScheduler
import android.content.Intent
import android.provider.Settings
import org.junit.After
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WearSysProxySettingsEnforcerTest {
    @Test
    @Config(sdk = [30])
    fun wearOs3WritesAndVerifiesIosModeThroughRecovery() {
        val enforcer = WearSysProxySettingsEnforcer
        val key = enforcer.KEY_PAIRED_DEVICE_OS_TYPE
        val store = FakeGlobalSettingsStore(mapOf(key to "1"))
        assertFalse(enforcer.readStatus(store, hasPermission = true).isPairedOsTypeOk)
        assertTrue(enforcer.beginSysProxySocketSwitchRecovery(store, hasPermission = true))
        assertEquals("2", store.values[key])
        val status = enforcer.finishSysProxySocketSwitchRecovery(store, hasPermission = true)
        assertTrue(status.isAllApplied)
        assertEquals(2, status.pairedDeviceOsType)
        assertEquals(0, enforcer.ensureApplied(store, hasPermission = true).changedCount)
    }

    @Test
    fun pairedOsTypeChangesAtApi31() {
        assertEquals(2, WearSysProxySettingsEnforcer.expectedPairedOsType(30))
        assertEquals(1, WearSysProxySettingsEnforcer.expectedPairedOsType(31))
    }

    @After
    fun resetKickGuard() {
        WearSysProxySettingsEnforcer.resetRuntimeTypeKickGuardForTest()
    }

    private class FakeGlobalSettingsStore(
        initial: Map<String, String> = emptyMap(),
        private val throwSecurityOnWrite: Boolean = false,
        private val failKeys: Set<String> = emptySet()
    ) : GlobalSettingsStore {
        val values = initial.toMutableMap()
        var writeCalls = 0

        override fun getString(key: String): String? = values[key]

        override fun putInt(key: String, value: Int): Boolean {
            if (throwSecurityOnWrite) throw SecurityException("Permission denied")
            if (key in failKeys) return false
            writeCalls++
            values[key] = value.toString()
            return true
        }

        override fun putLong(key: String, value: Long): Boolean {
            if (throwSecurityOnWrite) throw SecurityException("Permission denied")
            if (key in failKeys) return false
            writeCalls++
            values[key] = value.toString()
            return true
        }
    }

    @Test
    fun setupSkippedWritesOnlyOnChange() {
        val enforcer = WearSysProxySettingsEnforcer
        val store = FakeGlobalSettingsStore()
        assertTrue(enforcer.setSetupSkipped(store, hasPermission = true, skipped = true))
        assertEquals("1", store.values[enforcer.KEY_SETUP_SKIPPED])
        assertTrue(enforcer.setSetupSkipped(store, hasPermission = false, skipped = true))
        assertEquals(1, store.writeCalls)
        assertTrue(enforcer.setSetupSkipped(store, hasPermission = true, skipped = false))
        assertEquals("0", store.values[enforcer.KEY_SETUP_SKIPPED])
        assertTrue(enforcer.setSetupSkipped(store, hasPermission = false, skipped = false))
        assertEquals(2, store.writeCalls)
    }

    @Test
    fun setupSkippedHandlesDeniedAndFailedWrites() {
        val enforcer = WearSysProxySettingsEnforcer
        val key = enforcer.KEY_SETUP_SKIPPED
        val initial = mapOf(key to "1")
        val deniedStore = FakeGlobalSettingsStore(initial)
        assertFalse(enforcer.setSetupSkipped(deniedStore, hasPermission = false, skipped = false))
        assertEquals(0, deniedStore.writeCalls)
        for (store in listOf(
            FakeGlobalSettingsStore(initial, throwSecurityOnWrite = true),
            FakeGlobalSettingsStore(initial, failKeys = setOf(key))
        )) {
            assertFalse(enforcer.setSetupSkipped(store, hasPermission = true, skipped = false))
            assertEquals("1", store.values[key])
        }
    }

    @Test
    fun testComputeTargetDisabledProfilesPreservesExistingBits() {
        assertEquals(0x10000L, WearSysProxySettingsEnforcer.computeTargetDisabledProfiles(0L, disableHfp = true))
        assertEquals(0x10004L, WearSysProxySettingsEnforcer.computeTargetDisabledProfiles(0x4L, disableHfp = true))
        assertEquals(0x10004L, WearSysProxySettingsEnforcer.computeTargetDisabledProfiles(0x10004L, disableHfp = true))
        assertEquals(0L, WearSysProxySettingsEnforcer.computeTargetDisabledProfiles(0x10000L, disableHfp = false))
        assertEquals(0x4L, WearSysProxySettingsEnforcer.computeTargetDisabledProfiles(0x10004L, disableHfp = false))
    }

    @Test
    fun defaultEnforcementRestoresClassicHfpAfterUpgradeFromV0044() {
        val enforcer = WearSysProxySettingsEnforcer
        for (otherProfiles in listOf(0L, 0x4L)) {
            val store = FakeGlobalSettingsStore(
                initial = mapOf(
                    enforcer.KEY_RUNTIME_TYPE to "3",
                    enforcer.KEY_FORCE_BLE_MODE to "1",
                    enforcer.KEY_PAIRED_DEVICE_OS_TYPE to "1",
                    enforcer.KEY_BLUETOOTH_DISABLED_PROFILES to (65536L or otherProfiles).toString(),
                    enforcer.KEY_USER_HFP_CLIENT_SETTING to "0"
                )
            )
            val before = enforcer.readStatus(store, hasPermission = true)
            assertTrue(before.isHfpProfileDisabled)
            assertFalse(before.isHfpEnabled)
            assertFalse(before.isAllApplied)
            assertFalse(before.copy(bluetoothDisabledProfiles = otherProfiles).isAllApplied)
            assertFalse(before.copy(userHfpClientSetting = 1).isAllApplied)

            val restored = enforcer.ensureApplied(store, hasPermission = true)
            assertEquals(otherProfiles, restored.bluetoothDisabledProfiles)
            assertEquals(1, restored.userHfpClientSetting)
            assertTrue(restored.isHfpEnabled)
            assertTrue(restored.isAllApplied)
            assertEquals(2, restored.changedCount)
            assertEquals(0, enforcer.ensureApplied(store, hasPermission = true).changedCount)
            assertEquals(2, store.writeCalls)
        }
    }

    @Test
    fun defaultEnforcementLeavesMissingHfpSettingsUnwritten() {
        val enforcer = WearSysProxySettingsEnforcer
        val store = FakeGlobalSettingsStore(
            initial = mapOf(
                enforcer.KEY_RUNTIME_TYPE to "3",
                enforcer.KEY_FORCE_BLE_MODE to "1",
                enforcer.KEY_PAIRED_DEVICE_OS_TYPE to "1"
            )
        )
        repeat(2) {
            val status = enforcer.ensureApplied(store, hasPermission = true)
            assertTrue(status.isHfpEnabled)
            assertTrue(status.isAllApplied)
            assertEquals(0, status.changedCount)
        }
        assertEquals(0, store.writeCalls)
    }

    @Test
    fun testEnsureAppliedSetsMissingOrResetValuesAndIsIdempotent() {
        val store = FakeGlobalSettingsStore(
            initial = mapOf(
                WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE to "0",
                WearSysProxySettingsEnforcer.KEY_BLUETOOTH_DISABLED_PROFILES to "4",
                WearSysProxySettingsEnforcer.KEY_USER_HFP_CLIENT_SETTING to "1",
                WearSysProxySettingsEnforcer.KEY_PAIRED_DEVICE_OS_TYPE to "2"
            )
        )

        val first = WearSysProxySettingsEnforcer.ensureApplied(store, hasPermission = true, disableHfp = true)
        assertTrue(first.isAllApplied)
        assertTrue(first.isRuntimeTypeOk)
        assertTrue(first.isForceBleOk)
        assertTrue(first.isHfpProfileDisabled)
        assertTrue(first.isUserHfpClientDisabled)
        assertFalse(first.isHfpEnabled)
        assertTrue(first.isPairedOsTypeOk)
        assertEquals(3, first.runtimeType)
        assertEquals(1, first.forceBleMode)
        assertEquals(0x10004L, first.bluetoothDisabledProfiles)
        assertEquals(0, first.userHfpClientSetting)
        assertEquals(1, first.pairedDeviceOsType)
        assertEquals(5, first.changedCount)
        assertEquals(5, store.writeCalls)

        // Second call must perform zero writes so TriggerContentUri does not self-loop.
        val second = WearSysProxySettingsEnforcer.ensureApplied(store, hasPermission = true, disableHfp = true)
        assertTrue(second.isAllApplied)
        assertEquals(0, second.changedCount)
        assertEquals(5, store.writeCalls)
    }

    @Test
    fun testEnsureAppliedHandlesSecurityExceptionGracefully() {
        val store = FakeGlobalSettingsStore(
            initial = mapOf(WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE to "0"),
            throwSecurityOnWrite = true
        )

        val status = WearSysProxySettingsEnforcer.ensureApplied(store, hasPermission = false)
        assertFalse(status.hasWriteSecureSettings)
        assertFalse(status.isAllApplied)
        assertEquals(0, status.changedCount)
        assertNotNull(status.writeError)
    }

    @Test
    fun defaultEnforcementPreservesEnabledHfp() {
        val store = FakeGlobalSettingsStore(
            initial = mapOf(
                WearSysProxySettingsEnforcer.KEY_BLUETOOTH_DISABLED_PROFILES to "4",
                WearSysProxySettingsEnforcer.KEY_USER_HFP_CLIENT_SETTING to "1"
            )
        )

        val status = WearSysProxySettingsEnforcer.ensureApplied(store, hasPermission = true)

        assertTrue(status.isAllApplied)
        assertFalse(status.disableHfp)
        assertFalse(status.isHfpProfileDisabled)
        assertFalse(status.isUserHfpClientDisabled)
        assertEquals(4L, status.bluetoothDisabledProfiles)
        assertEquals(1, status.userHfpClientSetting)
        assertEquals(3, store.writeCalls)
        assertEquals(0, WearSysProxySettingsEnforcer.ensureApplied(store, hasPermission = true).changedCount)
    }

    @Test
    fun testEnsureAppliedEnforcesHfpBitAndUserHfpFromEmptyStore() {
        val store = FakeGlobalSettingsStore(
            initial = mapOf(
                WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE to "3",
                WearSysProxySettingsEnforcer.KEY_FORCE_BLE_MODE to "1"
            )
        )

        val status = WearSysProxySettingsEnforcer.ensureApplied(store, hasPermission = true, disableHfp = true)
        assertTrue(status.isAllApplied)
        assertEquals(65536L, status.bluetoothDisabledProfiles)
        assertEquals(0, status.userHfpClientSetting)
        assertEquals(1, status.pairedDeviceOsType)
        assertEquals(3, status.changedCount)
    }

    @Test
    fun sysProxyRecoveryKickWrites2ThenRestores3() {
        val enforcer = WearSysProxySettingsEnforcer
        val store = FakeGlobalSettingsStore(
            initial = mapOf(
                enforcer.KEY_RUNTIME_TYPE to "3",
                enforcer.KEY_FORCE_BLE_MODE to "1",
                enforcer.KEY_PAIRED_DEVICE_OS_TYPE to "1",
                enforcer.KEY_BLUETOOTH_DISABLED_PROFILES to "0",
                enforcer.KEY_USER_HFP_CLIENT_SETTING to "1"
            )
        )

        assertTrue(enforcer.beginSysProxySocketSwitchRecovery(store, hasPermission = true))
        assertEquals("2", store.values[enforcer.KEY_RUNTIME_TYPE])
        assertTrue(enforcer.isRuntimeTypeKickInProgress())

        // Overlapping kick must be ignored while already mid-bounce.
        assertFalse(enforcer.beginSysProxySocketSwitchRecovery(store, hasPermission = true))
        assertEquals("2", store.values[enforcer.KEY_RUNTIME_TYPE])
        assertTrue(enforcer.isRuntimeTypeKickInProgress())

        val restored = enforcer.finishSysProxySocketSwitchRecovery(store, hasPermission = true)
        assertEquals("3", store.values[enforcer.KEY_RUNTIME_TYPE])
        assertTrue(restored.isAllApplied)
        assertFalse(enforcer.isRuntimeTypeKickInProgress())
    }

    @Test
    fun sysProxyRecoveryKickRefusesWhenForceBleOrPermissionMissing() {
        val enforcer = WearSysProxySettingsEnforcer

        val noPermStore = FakeGlobalSettingsStore(
            initial = mapOf(
                enforcer.KEY_RUNTIME_TYPE to "3",
                enforcer.KEY_FORCE_BLE_MODE to "1",
                enforcer.KEY_PAIRED_DEVICE_OS_TYPE to "1"
            )
        )
        assertFalse(enforcer.beginSysProxySocketSwitchRecovery(noPermStore, hasPermission = false))
        assertEquals("3", noPermStore.values[enforcer.KEY_RUNTIME_TYPE])
        assertEquals(0, noPermStore.writeCalls)
        assertFalse(enforcer.isRuntimeTypeKickInProgress())

        val secErrorStore = FakeGlobalSettingsStore(
            initial = mapOf(
                enforcer.KEY_RUNTIME_TYPE to "3",
                enforcer.KEY_FORCE_BLE_MODE to "0",
                enforcer.KEY_PAIRED_DEVICE_OS_TYPE to "1"
            ),
            throwSecurityOnWrite = true
        )
        assertFalse(enforcer.beginSysProxySocketSwitchRecovery(secErrorStore, hasPermission = true))
        assertEquals("3", secErrorStore.values[enforcer.KEY_RUNTIME_TYPE])
        assertFalse(enforcer.isRuntimeTypeKickInProgress())

        val blockedForceBleStore = FakeGlobalSettingsStore(
            initial = mapOf(
                enforcer.KEY_RUNTIME_TYPE to "3",
                enforcer.KEY_FORCE_BLE_MODE to "0",
                enforcer.KEY_PAIRED_DEVICE_OS_TYPE to "1"
            ),
            failKeys = setOf(enforcer.KEY_FORCE_BLE_MODE)
        )
        assertFalse(enforcer.beginSysProxySocketSwitchRecovery(blockedForceBleStore, hasPermission = true))
        assertEquals("3", blockedForceBleStore.values[enforcer.KEY_RUNTIME_TYPE])
        assertFalse(enforcer.isRuntimeTypeKickInProgress())

        val blockedRuntimeStore = FakeGlobalSettingsStore(
            initial = mapOf(
                enforcer.KEY_RUNTIME_TYPE to "3",
                enforcer.KEY_FORCE_BLE_MODE to "1",
                enforcer.KEY_PAIRED_DEVICE_OS_TYPE to "1"
            ),
            failKeys = setOf(enforcer.KEY_RUNTIME_TYPE)
        )
        assertFalse(enforcer.beginSysProxySocketSwitchRecovery(blockedRuntimeStore, hasPermission = true))
        assertEquals("3", blockedRuntimeStore.values[enforcer.KEY_RUNTIME_TYPE])
        assertFalse(enforcer.isRuntimeTypeKickInProgress())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SysProxyBootReceiverTest {
    private val app = RuntimeEnvironment.getApplication()
    private val setupSkipped = WearSysProxySettingsEnforcer.KEY_SETUP_SKIPPED

    @Test
    fun bootAndPackageReplaceClearSetupSkippedAndScheduleWatcher() {
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
        for (action in listOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
        ) {
            scheduler.cancelAll()
            Settings.Global.putInt(app.contentResolver, setupSkipped, 1)
            val osType = WearSysProxySettingsEnforcer.KEY_PAIRED_DEVICE_OS_TYPE
            Settings.Global.putInt(app.contentResolver, osType, 2)
            SysProxyBootReceiver().onReceive(app, Intent(action))
            assertEquals(0, Settings.Global.getInt(app.contentResolver, setupSkipped))
            assertEquals(1, Settings.Global.getInt(app.contentResolver, osType))
            assertNotNull(scheduler.getPendingJob(SysProxySettingsJobService.JOB_ID))
        }
    }

    @Test
    fun shutdownClearsSetupSkippedWithoutSchedulingWorkOrStartingService() {
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
        for (action in listOf(Intent.ACTION_SHUTDOWN, SysProxyBootReceiver.ACTION_QUICKBOOT_POWEROFF)) {
            Settings.Global.putInt(app.contentResolver, setupSkipped, 1)
            SysProxyBootReceiver().onReceive(app, Intent(action))
            assertEquals(0, Settings.Global.getInt(app.contentResolver, setupSkipped))
            assertTrue(scheduler.allPendingJobs.isEmpty())
            assertNull(shadowOf(app).nextStartedService)
        }
    }
}
