package com.gw7.netbridge.diagnostics

import android.net.NetworkCapabilities
import com.gw7.netbridge.BleCentralKeepAliveSnapshot
import com.gw7.netbridge.BleCentralRoleState
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.LinkTone
import com.gw7.netbridge.SysProxyEnforcerStatus
import com.gw7.netbridge.WearSysProxySettingsEnforcer
import com.gw7.netbridge.ams.AmsState
import com.gw7.netbridge.ancs.AncsState
import com.gw7.netbridge.hfp.HfpAutoConnectSnapshot
import com.gw7.netbridge.hfp.HfpAutoConnectState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

class WearDiagnosticsTest {
    @Test
    fun accessibilityCheckMatchesFullAndShortComponentNames() {
        val pkg = "com.gw7.netbridge"
        val fqcn = "com.gw7.netbridge.media.BezelAndOutputBridgeService"

        assertTrue(
            WearAccessibilityDiagnostics.isServiceEnabled(
                accessibilityEnabledSetting = 1,
                enabledServicesRaw = "$pkg/$fqcn",
                packageName = pkg,
                serviceClassName = fqcn
            )
        )
        assertTrue(
            WearAccessibilityDiagnostics.isServiceEnabled(
                accessibilityEnabledSetting = 1,
                enabledServicesRaw = "com.other/com.other.Svc : $pkg/.media.BezelAndOutputBridgeService",
                packageName = pkg,
                serviceClassName = fqcn
            )
        )
        assertFalse(
            WearAccessibilityDiagnostics.isServiceEnabled(
                accessibilityEnabledSetting = 0,
                enabledServicesRaw = "$pkg/$fqcn",
                packageName = pkg,
                serviceClassName = fqcn
            )
        )
        assertFalse(
            WearAccessibilityDiagnostics.isServiceEnabled(
                accessibilityEnabledSetting = 1,
                enabledServicesRaw = null,
                packageName = pkg,
                serviceClassName = fqcn
            )
        )
        assertFalse(
            WearAccessibilityDiagnostics.isServiceEnabled(
                accessibilityEnabledSetting = 1,
                enabledServicesRaw = "com.other/.media.BezelAndOutputBridgeService",
                packageName = pkg,
                serviceClassName = fqcn
            )
        )
    }

    @Test
    fun autoTurboAccessibilityWarningTriggersOnlyWhenEnabledAndServiceIsOff() {
        assertTrue(WearDiagnostics.shouldWarnMissingAccessibility(hfpEnabled = true, autoTurboEnabled = true, accessibilityEnabled = false))
        assertFalse(WearDiagnostics.shouldWarnMissingAccessibility(hfpEnabled = true, autoTurboEnabled = true, accessibilityEnabled = true))
        assertFalse(WearDiagnostics.shouldWarnMissingAccessibility(hfpEnabled = true, autoTurboEnabled = false, accessibilityEnabled = false))
        assertFalse(WearDiagnostics.shouldWarnMissingAccessibility(hfpEnabled = false, autoTurboEnabled = true, accessibilityEnabled = false))
    }

    @Test
    fun amsAccessibilityWarningDoesNotRequireHfpOrAutoTurbo() {
        assertTrue(WearDiagnostics.shouldWarnMissingAccessibility(
            hfpEnabled = false, autoTurboEnabled = true, amsEnabled = true, accessibilityEnabled = false
        ))
        assertTrue(WearDiagnostics.shouldWarnMissingAccessibility(
            hfpEnabled = true, autoTurboEnabled = false, amsEnabled = true, accessibilityEnabled = false
        ))
        assertFalse(WearDiagnostics.shouldWarnMissingAccessibility(
            hfpEnabled = false, autoTurboEnabled = false, amsEnabled = true, accessibilityEnabled = true
        ))
    }

    @Test
    fun connectedBleShowsWhetherSysProxyIsReady() {
        for (state in listOf(BleCentralRoleState.CONNECTED_15MS, BleCentralRoleState.CONNECTED_FALLBACK)) {
            val reason = if (state == BleCentralRoleState.CONNECTED_FALLBACK) BleDiagnosticReason.FALLBACK_MODE
                else BleDiagnosticReason.NONE
            val snapshot = BleCentralKeepAliveSnapshot(state = state, reason = reason)
            val ready = WearDiagnostics.linkStatus(snapshot, reason, SysProxyDiagnosticReason.OK, true, true)
            assertEquals(LinkTone.Ready, ready.tone)
            assertEquals(R.string.wear_link_ready, ready.title)
            assertFalse(ready.channelClosed)
            val closed = WearDiagnostics.linkStatus(snapshot, reason, null, true, false)
            assertEquals(LinkTone.Joining, closed.tone)
            assertEquals(R.string.wear_bluetooth_connected, closed.title)
            assertTrue(closed.channelClosed)
            assertEquals(R.string.wear_internet_checking, closed.networkDetail(true, false))
            assertEquals(R.string.wear_internet_checking, closed.networkDetail(true, true))
            assertEquals(R.string.wear_internet_unverified, closed.networkDetail(false, true))
            assertEquals(R.string.wear_sysproxy_closed, closed.networkDetail(false, false))
            val error = WearDiagnostics.linkStatus(snapshot, reason, SysProxyDiagnosticReason.WRITE_ERROR, true, false)
            assertEquals(LinkTone.Attention, error.tone)
            assertTrue(error.channelClosed)
            assertEquals(R.string.wear_sysproxy_closed, error.networkDetail(true, false))
        }
    }

    @Test
    fun readyControlsStayReadyWithoutProxyInternet() {
        val snapshot = BleCentralKeepAliveSnapshot(state = BleCentralRoleState.CONNECTED_15MS, controlsReady = true)
        val local = WearDiagnostics.linkStatus(snapshot, BleDiagnosticReason.NONE,
            SysProxyDiagnosticReason.WRITE_ERROR, true, false)
        assertEquals(LinkTone.Ready, local.tone)
        assertEquals(R.string.wear_bluetooth_connected, local.title)
        assertTrue(local.bleConnected)
        assertTrue(local.channelClosed) // Internet remains unavailable; do not fake this.
        assertEquals(R.string.wear_sysproxy_closed, local.networkDetail(false, false))
    }

    @Test
    fun bleJoiningUiRequiresAJoiningStateAndNoError() {
        val cases = listOf(
            Triple(BleCentralRoleState.SCANNING, BleDiagnosticReason.NONE, true),
            Triple(BleCentralRoleState.CONNECTING, BleDiagnosticReason.FALLBACK_MODE, true),
            Triple(BleCentralRoleState.SCANNING, BleDiagnosticReason.SCAN_TIMEOUT, false),
            Triple(BleCentralRoleState.DISCONNECTED, BleDiagnosticReason.SCAN_TIMEOUT, false),
            Triple(BleCentralRoleState.CONNECTED_15MS, BleDiagnosticReason.NONE, false)
        )
        for ((state, reason, expected) in cases) {
            val snapshot = BleCentralKeepAliveSnapshot(state = state, reason = reason)
            assertEquals("$state / $reason", expected, WearDiagnostics.isBleJoiningUi(snapshot, reason))
            for (network in listOf(true, false)) {
                val link = WearDiagnostics.linkStatus(snapshot, reason, SysProxyDiagnosticReason.OK, true, network)
                assertEquals(expected && !network, link.title == R.string.wear_ble_joining)
                if (network) {
                    assertEquals(R.string.wear_link_ready, link.title)
                    assertEquals(LinkTone.Ready, link.tone)
                    assertFalse(link.channelClosed)
                } else if (!link.bleConnected) {
                    assertFalse(link.tone == LinkTone.Ready || link.channelClosed)
                }
            }
        }
    }

    @Test
    fun allDiagnosticEnumsMapToValidResourceStringsAndExpectedHints() {
        for (reason in HfpDiagnosticReason.entries) {
            val strings = WearDiagnostics.hfpStrings(reason)
            assertTrue("HFP titleRes for $reason", strings.titleRes != 0)
            if (reason != HfpDiagnosticReason.NONE) {
                assertNotNull("HFP hintRes for $reason", strings.hintRes)
            }
        }
        assertEquals(R.string.diag_hfp_classic_rejected_hint, WearDiagnostics.hfpStrings(HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE).hintRes)

        for (reason in BleDiagnosticReason.entries) {
            val strings = WearDiagnostics.bleStrings(reason)
            assertTrue("BLE titleRes for $reason", strings.titleRes != 0)
            if (reason != BleDiagnosticReason.NONE) {
                assertNotNull("BLE hintRes for $reason", strings.hintRes)
            }
        }

        for (reason in SysProxyDiagnosticReason.entries) {
            val strings = WearDiagnostics.sysProxyStrings(reason)
            assertTrue("SysProxy titleRes for $reason", strings.titleRes != 0)
            if (reason != SysProxyDiagnosticReason.OK) {
                assertNotNull("SysProxy hintRes for $reason", strings.hintRes)
            }
        }

        for (reason in AncsDiagnosticReason.entries) {
            assertTrue("ANCS titleRes for $reason", WearDiagnostics.ancsStrings(reason).titleRes != 0)
        }
        assertEquals(R.string.diag_ancs_unavailable_hint, WearDiagnostics.ancsStrings(AncsDiagnosticReason.SERVICE_UNAVAILABLE).hintRes)

        for (reason in AmsDiagnosticReason.entries) {
            assertTrue("AMS titleRes for $reason", WearDiagnostics.amsStrings(reason).titleRes != 0)
        }

        for (reason in WifiDropDiagnosticReason.entries) {
            val strings = WearDiagnostics.wifiDropStrings(reason)
            assertTrue("WifiDrop titleRes for $reason", strings.titleRes != 0)
            if (reason != WifiDropDiagnosticReason.NONE) {
                assertNotNull("WifiDrop hintRes for $reason", strings.hintRes)
            }
        }

        for (reason in ContactsCallsDiagnosticReason.entries) {
            val strings = WearDiagnostics.contactsCallsStrings(reason)
            assertTrue("Contacts/Calls titleRes for $reason", strings.titleRes != 0)
            if (reason != ContactsCallsDiagnosticReason.NONE) {
                assertNotNull("Contacts/Calls hintRes for $reason", strings.hintRes)
            }
        }
    }

    @Test
    fun resolversPrioritizePermissionsMissingCompanionAndServiceStates() {
        assertNull(WearDiagnostics.resolveSysProxyReason(null))
        assertEquals(
            SysProxyDiagnosticReason.MISSING_WRITE_SECURE_SETTINGS,
            WearDiagnostics.resolveSysProxyReason(
                SysProxyEnforcerStatus(3, 1, 0L, 1, hasWriteSecureSettings = false, pairedDeviceOsType = 1)
            )
        )
        assertEquals(
            SysProxyDiagnosticReason.HFP_DISABLED_IN_SYSPROXY,
            WearDiagnostics.resolveSysProxyReason(
                SysProxyEnforcerStatus(3, 1, 0x10000L, 0, hasWriteSecureSettings = true, pairedDeviceOsType = 1, disableHfp = false)
            )
        )
        // Explicitly choose the expected OS; plain JVM tests have no device SDK.
        val modern = SysProxyEnforcerStatus(
            3, 1, 0L, 1, hasWriteSecureSettings = true, disableHfp = false,
            pairedDeviceOsType = WearSysProxySettingsEnforcer.PAIRED_OS_TYPE_ANDROID,
            expectedPairedDeviceOsType = WearSysProxySettingsEnforcer.PAIRED_OS_TYPE_ANDROID
        )
        assertEquals(SysProxyDiagnosticReason.OK, WearDiagnostics.resolveSysProxyReason(modern))
        val legacyMismatch = modern.copy(expectedPairedDeviceOsType = WearSysProxySettingsEnforcer.PAIRED_OS_TYPE_IOS)
        assertEquals(SysProxyDiagnosticReason.SETTINGS_PENDING, WearDiagnostics.resolveSysProxyReason(legacyMismatch))
        val legacy = legacyMismatch.copy(pairedDeviceOsType = WearSysProxySettingsEnforcer.PAIRED_OS_TYPE_IOS)
        assertEquals(SysProxyDiagnosticReason.OK, WearDiagnostics.resolveSysProxyReason(legacy))

        assertEquals(
            BleDiagnosticReason.NO_COMPANION_ADDRESS,
            WearDiagnostics.resolveBleReason(
                snapshot = BleCentralKeepAliveSnapshot(state = BleCentralRoleState.DISCONNECTED, running = false),
                hasBluetoothConnect = true,
                hasBluetoothScan = true,
                hasCompanionAddress = false
            )
        )
        assertEquals(
            BleDiagnosticReason.MISSING_BLUETOOTH_SCAN,
            WearDiagnostics.resolveBleReason(
                snapshot = BleCentralKeepAliveSnapshot(state = BleCentralRoleState.DISCONNECTED, running = true),
                hasBluetoothConnect = true,
                hasBluetoothScan = false,
                hasCompanionAddress = true
            )
        )
        assertEquals(
            BleDiagnosticReason.FALLBACK_MODE,
            WearDiagnostics.resolveBleReason(
                snapshot = BleCentralKeepAliveSnapshot(state = BleCentralRoleState.CONNECTED_FALLBACK, running = true),
                hasBluetoothConnect = true,
                hasBluetoothScan = false,
                hasCompanionAddress = true
            )
        )
        assertEquals(
            BleDiagnosticReason.NONE,
            WearDiagnostics.resolveBleReason(
                snapshot = BleCentralKeepAliveSnapshot(
                    state = BleCentralRoleState.CONNECTED_FALLBACK, running = true, keepAliveNotificationsEnabled = true
                ),
                hasBluetoothConnect = true,
                hasBluetoothScan = false,
                hasCompanionAddress = true
            )
        )

        assertEquals(
            AncsDiagnosticReason.MISSING_POST_NOTIFICATIONS,
            WearDiagnostics.resolveAncsReason(
                enabled = true,
                state = AncsState.SUBSCRIBED,
                clientReason = AncsDiagnosticReason.OK,
                canPostNotifications = false
            )
        )
        assertEquals(
            AncsDiagnosticReason.SERVICE_UNAVAILABLE,
            WearDiagnostics.resolveAncsReason(
                enabled = true,
                state = AncsState.UNAVAILABLE,
                clientReason = AncsDiagnosticReason.SERVICE_UNAVAILABLE,
                canPostNotifications = true
            )
        )
        assertEquals(
            AmsDiagnosticReason.SUBSCRIPTION_FAILED,
            WearDiagnostics.resolveAmsReason(
                enabled = true,
                state = AmsState.ERROR,
                clientReason = AmsDiagnosticReason.SUBSCRIPTION_FAILED,
                canPostNotifications = true
            )
        )

        assertEquals(
            HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE,
            WearDiagnostics.resolveHfpReason(
                enabled = true,
                hasBluetoothConnect = true,
                sysProxyHfpEnabled = true,
                serviceRunning = true,
                snapshot = HfpAutoConnectSnapshot(HfpAutoConnectState.DISCONNECTED, reason = HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE)
            )
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SysProxyNetworkTest {
    @Test fun onlyBluetoothWithoutWifiCountsAsSysProxy() {
        val caps = ShadowNetworkCapabilities.newInstance()
        assertFalse(WearDiagnostics.isSysProxyNetwork(null))
        assertFalse(WearDiagnostics.isSysProxyNetwork(caps))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH)
        assertTrue(WearDiagnostics.isSysProxyNetwork(caps))
        assertFalse(WearDiagnostics.isValidatedSysProxy(caps))
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertTrue(WearDiagnostics.isValidatedSysProxy(caps))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        assertFalse(WearDiagnostics.isValidatedSysProxy(caps))
        assertFalse(WearDiagnostics.isSysProxyNetwork(caps))
        shadowOf(caps).removeTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH)
        assertFalse(WearDiagnostics.isSysProxyNetwork(caps))
    }
}
