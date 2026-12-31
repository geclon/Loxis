package com.gw7.netbridge

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import com.gw7.netbridge.CompanionTargetResolver.Candidate
import android.os.Process
import android.service.notification.StatusBarNotification
import com.gw7.netbridge.ancs.TelegramNotificationListenerService
import com.gw7.netbridge.ancs.TelegramWearBridge
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.feature.FeatureChannel
import com.gw7.netbridge.feature.FeatureFragments
import com.gw7.netbridge.feature.FeatureFrame
import com.gw7.netbridge.feature.FeatureFrameType
import com.gw7.netbridge.feature.FeatureHeader
import com.gw7.netbridge.feature.FeatureLink
import com.gw7.netbridge.feature.FeatureMask
import com.gw7.netbridge.feature.FeatureNegotiation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowBluetoothManager
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import org.robolectric.util.ReflectionHelpers.ClassParameter

class BleCentralKeepAliveTest {
    @Test
    fun callKitPayloadsMatchExactly() {
        val active = "CALL:1".encodeToByteArray()
        val inactive = "CALL:0".encodeToByteArray()
        assertTrue(KeepAliveStateMachine.isCallActivePayload(active))
        assertTrue(KeepAliveStateMachine.isCallInactivePayload(inactive))
        assertFalse(KeepAliveStateMachine.isCallActivePayload(inactive))
        assertFalse(KeepAliveStateMachine.isCallInactivePayload(active))
        for (payload in listOf(null, byteArrayOf(), "CALL:1\n".encodeToByteArray(), "call:0".encodeToByteArray())) {
            assertFalse(KeepAliveStateMachine.isCallActivePayload(payload))
            assertFalse(KeepAliveStateMachine.isCallInactivePayload(payload))
        }
    }

    @Test
    fun parsesAndroid16HfpCallWhenHiddenGettersAreUnavailable() {
        fun call(state: String) =
            "BluetoothHeadsetClientCall{mDevice: XX:XX:XX:XX:XX:XX, mId: -1, mUUID: masked, mState: $state, mNumber: masked}"

        assertEquals(ParsedHfpCall(-1, 2, null, null), parseHfpCallToString(call("DIALING")))
        for (state in listOf("TERMINATED", "DISCONNECTED", "7", "8")) {
            assertEquals(false, parseHfpCallToString(call(state))?.active)
        }
        assertNull(parseHfpCallToString("BluetoothHeadsetClientCall{mState: DIALING}"))
        assertNull(parseHfpCallToString("BluetoothHeadsetClientCall{mId: -1}"))
    }

    @Test
    fun directBondFallbackRequiresIphoneEvidenceAndRejectsAudio() {
        val address = "AA:BB:CC:DD:EE:FF"
        val target = CompanionTarget(address, CompanionMacSource.BONDED_DEVICE)
        val configured = target.copy(source = CompanionMacSource.COMPANION_ADDRESS)
        assertFalse(KeepAliveLinkTuning.isIphoneFallback(target, Candidate(address, 0x020C)))
        assertTrue(KeepAliveLinkTuning.isIphoneFallback(target, Candidate(address, name = "iPhone")))
        assertTrue(KeepAliveLinkTuning.isIphoneFallback(configured, Candidate(address)))
        assertFalse(KeepAliveLinkTuning.isIphoneFallback(configured, Candidate(address, 0x0404)))
    }

    @Test
    fun requestsMaximumAttMtu() {
        assertEquals(517, BleCentralKeepAliveService.TARGET_MTU_BYTES)
    }

    @Test
    fun featureClientsFallbackAllowsMtuNegotiationToFinish() {
        val delayMs = BleCentralKeepAliveService.FEATURE_CLIENTS_FALLBACK_DELAY_MS
        assertEquals(5_000L, delayMs)
        assertTrue(delayMs > BleCentralKeepAliveService.MTU_NEGOTIATION_TIMEOUT_MS)
        assertEquals(1_000L, BleCentralKeepAliveService.FEATURE_CLIENTS_FALLBACK_DEFER_MS)
        assertEquals(3, BleCentralKeepAliveService.MAX_FEATURE_CLIENTS_FALLBACK_DEFERS)
    }

    @Test
    fun refreshesGattCacheOnlyWhenARequiredCharacteristicIsMissing() {
        assertFalse(KeepAliveLinkTuning.shouldRefreshGattCache(true, true))
        assertTrue(KeepAliveLinkTuning.shouldRefreshGattCache(true, false))
        assertTrue(KeepAliveLinkTuning.shouldRefreshGattCache(false, true))
        assertTrue(KeepAliveLinkTuning.shouldRefreshGattCache(false, false))
    }

    @Test
    fun testKeepAliveLinkTuningRefreshAndRetryDelays() {
        assertFalse(KeepAliveLinkTuning.shouldRefreshGattCache(false, false, serviceCount = 0, attempt = 0))
        assertTrue(
            KeepAliveLinkTuning.shouldRefreshGattCache(
                false, false, serviceCount = 0, attempt = 1, alreadyRefreshed = false
            )
        )
        assertTrue(
            KeepAliveLinkTuning.shouldRefreshGattCache(
                false, true, serviceCount = 1, attempt = 0, alreadyRefreshed = false
            )
        )
        assertEquals(
            listOf(800L, 1_500L, 2_500L, 4_000L),
            (1..4).map { KeepAliveLinkTuning.discoverRetryDelayMs(it) }
        )
        assertEquals(4_000L, KeepAliveLinkTuning.discoverRetryDelayMs(5))
    }

    @Test
    fun initialScanModeUsesLowPowerOnlyWhenScreenOffAndNotForced() {
        assertEquals(ScanSettings.SCAN_MODE_LOW_POWER, KeepAliveLinkTuning.computeInitialScanMode(false, false))
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, KeepAliveLinkTuning.computeInitialScanMode(false, true))
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, KeepAliveLinkTuning.computeInitialScanMode(true, false))
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, KeepAliveLinkTuning.computeInitialScanMode(true, true))
    }

    @Test
    fun initialScanTimeoutIsShorterWhenScreenOffAndNotForced() {
        assertEquals(5_000L, KeepAliveLinkTuning.computeInitialScanTimeoutMs(false, false))
        assertEquals(12_000L, KeepAliveLinkTuning.computeInitialScanTimeoutMs(false, true))
        assertEquals(12_000L, KeepAliveLinkTuning.computeInitialScanTimeoutMs(true, false))
        assertEquals(12_000L, KeepAliveLinkTuning.computeInitialScanTimeoutMs(true, true))
    }

    @Test
    fun initialScanPrefersGattServerFallbackOnlyWhenScreenOffAndNotForced() {
        assertTrue(KeepAliveLinkTuning.shouldPreferGattServerFallbackBeforeScan(false, false))
        assertFalse(KeepAliveLinkTuning.shouldPreferGattServerFallbackBeforeScan(false, true))
        assertFalse(KeepAliveLinkTuning.shouldPreferGattServerFallbackBeforeScan(true, false))
        assertFalse(KeepAliveLinkTuning.shouldPreferGattServerFallbackBeforeScan(true, true))
    }

    @Test
    fun skipsGattCacheRefreshAfterRefreshOrWhenDiscoveryRetriesAreExhausted() {
        for (serviceCount in 0..1) {
            assertFalse(
                KeepAliveLinkTuning.shouldRefreshGattCache(
                    false, false, serviceCount = serviceCount, attempt = 1, alreadyRefreshed = true
                )
            )
            for (attempt in 4..5) {
                assertFalse(
                    KeepAliveLinkTuning.shouldRefreshGattCache(
                        false, false, serviceCount = serviceCount, attempt = attempt
                    )
                )
            }
        }
    }

    @Test
    fun postRefreshDiscoveryUsesTheRemainingDelay() {
        val refreshedAtMs = 5_000L
        val allowedAtMs = refreshedAtMs + BleCentralKeepAliveService.POST_REFRESH_DISCOVER_RETRY_DELAY_MS

        assertEquals(0L, KeepAliveLinkTuning.remainingPostRefreshDelayMs(0L, refreshedAtMs))
        assertEquals(3_000L, KeepAliveLinkTuning.remainingPostRefreshDelayMs(allowedAtMs, refreshedAtMs))
        assertEquals(1_000L, KeepAliveLinkTuning.remainingPostRefreshDelayMs(allowedAtMs, 7_000L))
        assertEquals(1L, KeepAliveLinkTuning.remainingPostRefreshDelayMs(allowedAtMs, 7_999L))
        assertEquals(0L, KeepAliveLinkTuning.remainingPostRefreshDelayMs(allowedAtMs, 8_000L))
        assertEquals(0L, KeepAliveLinkTuning.remainingPostRefreshDelayMs(allowedAtMs, 9_000L))
    }

    @Test
    fun pbapDeferralUsesRemainingTimeSinceConnection() {
        assertEquals(0L, KeepAliveLinkTuning.computePbapDeferMs(nowMs = 5_000L, linkConnectedAtMs = 0L))
        assertEquals(0L, KeepAliveLinkTuning.computePbapDeferMs(nowMs = 5_000L, linkConnectedAtMs = -1L))
        assertEquals(15_000L, KeepAliveLinkTuning.computePbapDeferMs(nowMs = 5_000L, linkConnectedAtMs = 5_000L))
        assertEquals(1L, KeepAliveLinkTuning.computePbapDeferMs(nowMs = 19_999L, linkConnectedAtMs = 5_000L))
        assertEquals(0L, KeepAliveLinkTuning.computePbapDeferMs(nowMs = 20_000L, linkConnectedAtMs = 5_000L))
        assertEquals(0L, KeepAliveLinkTuning.computePbapDeferMs(nowMs = 21_000L, linkConnectedAtMs = 5_000L))
        assertEquals(250L, KeepAliveLinkTuning.computePbapDeferMs(5_750L, 5_000L, minDeferMs = 1_000L))
    }


    private class FakeSettingsStore(
        private val values: Map<String, String> = emptyMap()
    ) : GlobalSettingsStore {
        override fun getString(key: String): String? = values[key]
        override fun putInt(key: String, value: Int): Boolean = true
        override fun putLong(key: String, value: Long): Boolean = true
    }

    @Test
    fun testNormalizeValidMac() {
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            CompanionTargetResolver.normalizeValidMac(" aa:bb:cc:dd:ee:ff ")
        )
        assertEquals(
            "12:34:56:78:9A:BC",
            CompanionTargetResolver.normalizeValidMac("12:34:56:78:9A:BC")
        )

        assertNull(CompanionTargetResolver.normalizeValidMac(null))
        assertNull(CompanionTargetResolver.normalizeValidMac(""))
        assertNull(CompanionTargetResolver.normalizeValidMac("   "))
        assertNull(CompanionTargetResolver.normalizeValidMac("00:00:00:00:00:00"))
        assertNull(CompanionTargetResolver.normalizeValidMac("ff:ff:ff:ff:ff:ff"))
        assertNull(CompanionTargetResolver.normalizeValidMac("AA:BB:CC:DD:EE"))
        assertNull(CompanionTargetResolver.normalizeValidMac("ZZ:BB:CC:DD:EE:FF"))
        assertNull(CompanionTargetResolver.normalizeValidMac("AA-BB-CC-DD-EE-FF"))
    }

    @Test
    fun testResolveTargetPrefersCompanionAddressWhenOsTypeIsIos() {
        val target = CompanionTargetResolver.resolveTarget(
            companionAddressRaw = "aa:bb:cc:dd:ee:01",
            pairedDeviceOsType = WearSysProxySettingsEnforcer.PAIRED_OS_TYPE_IOS,
            candidates = listOf(Candidate("11:22:33:44:55:66"))
        )
        assertEquals(
            CompanionTarget("AA:BB:CC:DD:EE:01", CompanionMacSource.COMPANION_ADDRESS),
            target
        )
    }

    @Test
    fun forcedIosModePrefersBondedIphoneOverStaleAndroidAddress() {
        val android = Candidate("AA:BB:CC:DD:EE:01", 0x020c)
        val iphone = Candidate("AA:BB:CC:DD:EE:02", name = "iPhone 15")
        for (candidates in listOf(listOf(iphone), listOf(android, iphone))) {
            assertEquals(iphone.address, CompanionTargetResolver.resolveTarget(android.address, 2, candidates)?.mac)
        }
    }

    @Test
    fun testResolveTargetFallsBackToBondedDevicesWhenOsTypeNotIosOrCompanionMissing() {
        val matchingBonded = CompanionTargetResolver.resolveTarget(
            companionAddressRaw = "aa:bb:cc:dd:ee:02",
            pairedDeviceOsType = 1,
            candidates = listOf(Candidate("11:22:33:44:55:66"), Candidate("AA:BB:CC:DD:EE:02"))
        )
        assertEquals(
            CompanionTarget("AA:BB:CC:DD:EE:02", CompanionMacSource.BONDED_DEVICE),
            matchingBonded
        )

        val singleBonded = CompanionTargetResolver.resolveTarget(
            companionAddressRaw = "invalid-mac",
            pairedDeviceOsType = null,
            candidates = listOf(Candidate("00:00:00:00:00:00"), Candidate("22:33:44:55:66:77"))
        )
        assertEquals(
            CompanionTarget("22:33:44:55:66:77", CompanionMacSource.BONDED_DEVICE),
            singleBonded
        )

        assertNull(
            CompanionTargetResolver.resolveTarget(
                companionAddressRaw = null,
                pairedDeviceOsType = null,
                candidates = emptyList()
            )
        )
    }

    @Test
    fun selectsPhoneByClassOrAppleServicesAndRejectsAudioOrAmbiguity() {
        val buds = Candidate("AA:BB:CC:DD:EE:01", 0x244404, name = "Galaxy Buds4 Pro")
        val phone = Candidate("AA:BB:CC:DD:EE:02", 0x7A020C)
        val unknown = Candidate("AA:BB:CC:DD:EE:03")
        val apple = Candidate("AA:BB:CC:DD:EE:04", services = listOf(com.gw7.netbridge.ams.AmsProtocol.SERVICE_UUID))
        fun select(address: String?, vararg peers: Candidate) =
            CompanionTargetResolver.resolveTarget(address, 1, peers.toList())?.mac
        assertEquals(phone.address, select(null, buds, unknown, phone))
        assertEquals(phone.address, select(buds.address, buds, phone))
        assertEquals(apple.address, select("AA:BB:CC:DD:EE:05", buds, phone, apple))
        assertEquals(apple.address, select(null, apple, phone, buds))
        assertNull(select(null, buds))
        assertNull(select(null, unknown, unknown.copy(address = phone.address)))
    }

    @Test
    fun forcedAndroidOsModePrefersAppleEvidenceAndUsesActiveBleForEqualPhones() {
        val oldAndroid = Candidate("AA:BB:CC:DD:EE:01", 0x020c)
        val iPhone = Candidate("AA:BB:CC:DD:EE:02", 0x020c, name = "iPhone")
        val activeBuds = Candidate("AA:BB:CC:DD:EE:03", 0x244404, activeBleLink = true)
        assertEquals(iPhone.address, CompanionTargetResolver.resolveTarget(
            oldAndroid.address, 1, listOf(oldAndroid.copy(activeBleLink = true), activeBuds, iPhone)
        )?.mac)
        assertEquals(iPhone.address, CompanionTargetResolver.resolveTarget(
            oldAndroid.address, 1, listOf(oldAndroid, activeBuds, iPhone.copy(name = null, activeBleLink = true))
        )?.mac)
    }

    @Test
    fun testResolveTargetReadsFromGlobalSettingsStore() {
        val store = FakeSettingsStore(
            mapOf(
                WearSysProxySettingsEnforcer.KEY_COMPANION_ADDRESS to "10:20:30:40:50:60",
                WearSysProxySettingsEnforcer.KEY_PAIRED_DEVICE_OS_TYPE to "2"
            )
        )
        val target = CompanionTargetResolver.resolveTarget(store, emptyList())
        assertEquals(
            CompanionTarget("10:20:30:40:50:60", CompanionMacSource.COMPANION_ADDRESS),
            target
        )
    }

    @Test
    fun testKeepAliveUuidsMatchContract() {
        assertEquals(
            "7a1f0010-a898-43e2-b168-302c369e686f",
            BleCentralKeepAliveService.KEEPALIVE_SERVICE_UUID.toString()
        )
        assertEquals(
            "7a1f0011-a898-43e2-b168-302c369e686f",
            BleCentralKeepAliveService.KEEPALIVE_CHAR_UUID.toString()
        )
        assertEquals(
            "00002902-0000-1000-8000-00805f9b34fb",
            BleCentralKeepAliveService.CCCD_UUID.toString()
        )
        assertEquals(2_200L, KeepAliveStateMachine.RESET_RECONNECT_DELAY_MS)
        assertEquals(2_200L, BleCentralKeepAliveService.RESET_RECONNECT_DELAY_MS)
        assertEquals("RESET", KeepAliveStateMachine.RESET_PAYLOAD)
        assertEquals("PROBE", KeepAliveStateMachine.PROBE_PAYLOAD)
    }

    @Test
    fun testResetPayloadMatching() {
        assertTrue(KeepAliveStateMachine.isResetPayload("RESET".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isResetPayload("PROBE".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isResetPayload("GW7-KA".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isResetPayload("reset".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isResetPayload("RESET\n".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isResetPayload(ByteArray(0)))
        assertFalse(KeepAliveStateMachine.isResetPayload(null))
    }

    @Test
    fun testProbePayloadMatching() {
        assertTrue(KeepAliveStateMachine.isProbePayload("PROBE".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isProbePayload("RESET".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isProbePayload("GW7-KA".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isProbePayload("probe".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isProbePayload("PROBE\n".toByteArray(Charsets.UTF_8)))
        assertFalse(KeepAliveStateMachine.isProbePayload(ByteArray(0)))
        assertFalse(KeepAliveStateMachine.isProbePayload(null))
    }

    @Test
    fun testStateMachineScanConnectAndCleanDisconnectRetries() {
        val sm = KeepAliveStateMachine()
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)

        assertEquals(BleCentralRoleState.SCANNING, sm.onScanStarted())
        assertEquals(BleCentralRoleState.CONNECTING, sm.onConnectInitiated())

        val connectAction = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
            isFallback = false
        )
        assertEquals(
            KeepAliveAction.RequestHighPriorityAndConnected("AA:BB:CC:DD:EE:FF", isFallback = false),
            connectAction
        )
        assertEquals(BleCentralRoleState.CONNECTED_15MS, sm.state)
        assertEquals(0, sm.consecutiveErrors)

        val cleanDisconnect = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        )
        assertEquals(1_000L, KeepAliveStateMachine.CLEAN_DISCONNECT_RETRY_MS)
        assertEquals(
            KeepAliveAction.CloseAndRetryAfter(
                KeepAliveStateMachine.CLEAN_DISCONNECT_RETRY_MS,
                KeepAliveStateMachine.GATT_SUCCESS
            ),
            cleanDisconnect
        )
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(0, sm.consecutiveErrors)
    }

    @Test
    fun testStateMachineUpgradeScanFromFallbackTo15ms() {
        assertEquals(30_000L, BleCentralKeepAliveService.UPGRADE_SCAN_INTERVAL_MS)
        assertEquals(4_000L, BleCentralKeepAliveService.UPGRADE_SCAN_DURATION_MS)

        val sm = KeepAliveStateMachine()
        assertEquals(false, sm.shouldScheduleUpgradeScan())

        sm.onScanStarted()
        assertEquals(false, sm.shouldScheduleUpgradeScan())

        sm.onConnectInitiated()
        assertEquals(false, sm.shouldScheduleUpgradeScan())

        sm.onConnectionStateChange(
            mac = "11:22:33:44:55:66",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
            isFallback = true
        )
        assertEquals(BleCentralRoleState.CONNECTED_FALLBACK, sm.state)
        assertTrue(sm.shouldScheduleUpgradeScan())

        // Upgrade scan finds 7A1F0010 -> closes fallback GATT and connects as Central 15ms.
        sm.onConnectInitiated()
        assertEquals(BleCentralRoleState.CONNECTING, sm.state)
        assertEquals(false, sm.shouldScheduleUpgradeScan())

        val upgraded = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
            isFallback = false
        )
        assertEquals(
            KeepAliveAction.RequestHighPriorityAndConnected("AA:BB:CC:DD:EE:FF", isFallback = false),
            upgraded
        )
        assertEquals(BleCentralRoleState.CONNECTED_15MS, sm.state)
        assertEquals(false, sm.shouldScheduleUpgradeScan())

        // Clean disconnect from fallback also cancels upgrade eligibility and uses 1s retry.
        sm.onConnectInitiated()
        sm.onConnectionStateChange(
            mac = "11:22:33:44:55:66",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
            isFallback = true
        )
        assertTrue(sm.shouldScheduleUpgradeScan())
        val fallbackDisconnect = sm.onConnectionStateChange(
            mac = "11:22:33:44:55:66",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        )
        assertEquals(KeepAliveAction.CloseAndRetryAfter(1_000L, 0), fallbackDisconnect)
        assertEquals(false, sm.shouldScheduleUpgradeScan())
    }

    @Test
    fun testStateMachineFallbackAndScanTimeoutBackoff() {
        val sm = KeepAliveStateMachine()
        assertEquals(5_000L, sm.onScanTimeoutOrFailed())
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(10_000L, sm.onScanTimeoutOrFailed())

        sm.onConnectInitiated()
        val fallbackConnect = sm.onConnectionStateChange(
            mac = "11:22:33:44:55:66",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
            isFallback = true
        )
        assertEquals(
            KeepAliveAction.RequestHighPriorityAndConnected("11:22:33:44:55:66", isFallback = true),
            fallbackConnect
        )
        assertEquals(BleCentralRoleState.CONNECTED_FALLBACK, sm.state)
        assertEquals(0, sm.consecutiveErrors)
    }

    @Test
    fun testStateMachineError133AppliesExponentialBackoffAndResetsOnConnect() {
        val sm = KeepAliveStateMachine()
        sm.onConnectInitiated()

        val err1 = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = 133,
            newState = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        )
        assertEquals(KeepAliveAction.CloseAndRetryAfter(5_000L, 133), err1)
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(1, sm.consecutiveErrors)

        val err2 = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = 8,
            newState = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        )
        assertEquals(KeepAliveAction.CloseAndRetryAfter(10_000L, 8), err2)
        assertEquals(2, sm.consecutiveErrors)

        val err3 = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = 133,
            newState = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        )
        assertEquals(KeepAliveAction.CloseAndRetryAfter(20_000L, 133), err3)

        val err4 = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = 133,
            newState = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        )
        assertEquals(KeepAliveAction.CloseAndRetryAfter(30_000L, 133), err4)

        val recovered = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED
        )
        assertEquals(
            KeepAliveAction.RequestHighPriorityAndConnected("AA:BB:CC:DD:EE:FF"),
            recovered
        )
        assertEquals(BleCentralRoleState.CONNECTED_15MS, sm.state)
        assertEquals(0, sm.consecutiveErrors)

        // A settled connection earns a fresh backoff window.
        sm.onConnectionSettled()
        val errAfterRecovery = sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = 133,
            newState = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        )
        assertEquals(KeepAliveAction.CloseAndRetryAfter(5_000L, 133), errAfterRecovery)

        sm.onStopped()
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(0, sm.consecutiveErrors)
    }

    @Test
    fun testStateMachineFastLinkDropRecovery() {
        val mac = "AA:BB:CC:DD:EE:FF"
        val disconnected = KeepAliveStateMachine.PROFILE_STATE_DISCONNECTED
        assertEquals(1_500L, KeepAliveStateMachine.FAST_LINK_DROP_RETRY_MS)

        for (isFallback in listOf(false, true)) {
            for (status in listOf(8, 19)) {
                val sm = KeepAliveStateMachine()
                sm.onConnectInitiated()
                sm.onConnectionStateChange(
                    mac,
                    KeepAliveStateMachine.GATT_SUCCESS,
                    KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
                    isFallback
                )
                assertEquals(
                    KeepAliveAction.CloseAndRetryAfter(1_500L, status),
                    sm.onConnectionStateChange(mac, status, disconnected)
                )
                assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
                assertEquals(1, sm.consecutiveErrors)

                sm.onConnectInitiated()
                sm.onConnectionStateChange(
                    mac,
                    KeepAliveStateMachine.GATT_SUCCESS,
                    KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
                    isFallback
                )
                assertEquals(0, sm.consecutiveErrors)
                assertEquals(1, sm.rapidDropStreak)
                assertEquals(
                    KeepAliveAction.CloseAndRetryAfter(10_000L, status),
                    sm.onConnectionStateChange(mac, status, disconnected)
                )
                assertEquals(2, sm.consecutiveErrors)

                sm.onConnectInitiated()
                sm.onConnectionStateChange(
                    mac,
                    KeepAliveStateMachine.GATT_SUCCESS,
                    KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
                    isFallback
                )
                sm.onConnectionSettled()
                assertEquals(
                    KeepAliveAction.CloseAndRetryAfter(1_500L, status),
                    sm.onConnectionStateChange(mac, status, disconnected)
                )
            }
        }

        for (status in listOf(8, 19, 133)) {
            val sm = KeepAliveStateMachine()
            sm.onConnectInitiated()
            assertEquals(
                KeepAliveAction.CloseAndRetryAfter(5_000L, status),
                sm.onConnectionStateChange(mac, status, disconnected)
            )
        }
    }

    @Test
    fun testStateMachineResetNotificationTransitionsToDisconnectedAndSchedulesRescan() {
        val sm = KeepAliveStateMachine()

        // Simulate fallback connection after a prior scan timeout error.
        assertEquals(5_000L, sm.onScanTimeoutOrFailed())
        assertEquals(1, sm.consecutiveErrors)

        sm.onConnectInitiated()
        sm.onConnectionStateChange(
            mac = "11:22:33:44:55:66",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
            isFallback = true
        )
        assertEquals(BleCentralRoleState.CONNECTED_FALLBACK, sm.state)
        assertTrue(sm.shouldScheduleUpgradeScan())

        // RESET leaves time for the iPhone's ACL reset before the next scan.
        val fallbackResetDelay = sm.onResetNotification()
        assertEquals(2_200L, fallbackResetDelay)
        assertEquals(KeepAliveStateMachine.RESET_RECONNECT_DELAY_MS, fallbackResetDelay)
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(0, sm.consecutiveErrors)
        assertEquals(KeepAliveStateMachine.GATT_SUCCESS, sm.lastStatus)
        assertFalse(sm.shouldScheduleUpgradeScan())

        // Verify RESET also works after reconnecting as Watch Central.
        assertEquals(BleCentralRoleState.SCANNING, sm.onScanStarted())
        assertEquals(BleCentralRoleState.CONNECTING, sm.onConnectInitiated())
        sm.onConnectionStateChange(
            mac = "AA:BB:CC:DD:EE:FF",
            status = KeepAliveStateMachine.GATT_SUCCESS,
            newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED,
            isFallback = false
        )
        assertEquals(BleCentralRoleState.CONNECTED_15MS, sm.state)

        val centralResetDelay = sm.onResetNotification()
        assertEquals(2_200L, centralResetDelay)
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(0, sm.consecutiveErrors)
    }

    @Test
    fun testStateMachineConnectTimeoutAppliesBackoffAndConstantsMatchContract() {
        assertEquals(10_000L, BleCentralKeepAliveService.CONNECT_TIMEOUT_MS)
        assertEquals(2_500L, BleCentralKeepAliveService.MTU_NEGOTIATION_TIMEOUT_MS)
        assertEquals(20_000L, BleCentralKeepAliveService.DISCOVERY_TIMEOUT_MS)
        assertEquals(4, BleCentralKeepAliveService.MAX_DISCOVER_RETRIES)
        assertEquals(600L, BleCentralKeepAliveService.CCCD_RETRY_DELAY_MS)
        assertEquals(3, BleCentralKeepAliveService.MAX_CCCD_RETRIES)
        assertEquals(2, BleCentralKeepAliveService.MAX_INITIAL_SETUP_READ_TIMEOUTS)
        assertEquals(4_000L, BleCentralKeepAliveService.ABANDONED_READ_DRAIN_TIMEOUT_MS)
        assertEquals(3, BleCentralKeepAliveService.MAX_INTERVAL_WRITE_RETRIES)
        assertEquals(10_000L, BleCentralKeepAliveService.CONNECTION_SETTLE_STREAK_MS)
        assertEquals(600L, BleCentralKeepAliveService.GATT_CLOSE_SETTLE_DELAY_MS)

        val sm = KeepAliveStateMachine()
        sm.onConnectInitiated()
        assertEquals(BleCentralRoleState.CONNECTING, sm.state)

        assertEquals(5_000L, sm.onConnectTimeout())
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(1, sm.consecutiveErrors)

        sm.onConnectInitiated()
        assertEquals(10_000L, sm.onConnectTimeout())
        assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
        assertEquals(2, sm.consecutiveErrors)
    }

    @Test
    fun gattSetupFailureBackoffPersistsAcrossConnectionsWithoutSuccessfulSetup() {
        val sm = KeepAliveStateMachine()
        val delays = listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L)
        delays.forEachIndexed { index, delayMs ->
            sm.onConnectInitiated()
            sm.onConnectionStateChange(
                mac = "AA:BB:CC:DD:EE:FF",
                status = KeepAliveStateMachine.GATT_SUCCESS,
                newState = KeepAliveStateMachine.PROFILE_STATE_CONNECTED
            )
            assertEquals(BleCentralRoleState.CONNECTED_15MS, sm.state)
            sm.onConnectionSettled()
            assertEquals(index, sm.consecutiveGattSetupFailures)
            assertEquals(delayMs, sm.onGattSetupFailure())
            assertEquals(BleCentralRoleState.DISCONNECTED, sm.state)
            assertEquals(index + 1, sm.consecutiveGattSetupFailures)
            assertEquals(index + 1, sm.consecutiveErrors)
        }
    }

    @Test
    fun gattSetupSuccessResetNotificationAndStopResetGattSetupBackoff() {
        val resetActions: List<(KeepAliveStateMachine) -> Unit> = listOf(
            { it.onGattSetupSucceeded() },
            { it.onResetNotification() },
            { it.onStopped() }
        )
        for (reset in resetActions) {
            val sm = KeepAliveStateMachine()
            assertEquals(5_000L, sm.onGattSetupFailure())
            assertEquals(10_000L, sm.onGattSetupFailure())

            reset(sm)

            assertEquals(0, sm.consecutiveGattSetupFailures)
            assertEquals(5_000L, sm.onGattSetupFailure())
        }
    }

    @Test
    fun testKeepAliveIntervalUuidAndRttProbeClassification() {
        assertEquals(
            "7a1f0012-a898-43e2-b168-302c369e686f",
            BleCentralKeepAliveService.KEEPALIVE_INTERVAL_CHAR_UUID.toString()
        )
        assertEquals(1, KeepAliveIntervalCalculator.PROBE_WARMUP_COUNT)
        assertEquals(5, KeepAliveIntervalCalculator.PROBE_SAMPLE_COUNT)
        assertEquals(3_000L, KeepAliveIntervalCalculator.SETTLE_REPROBE_DELAY_MS)
        assertEquals(38L, KeepAliveIntervalCalculator.RTT_THRESHOLD_MS)
        assertEquals(500L, BleCentralKeepAliveService.PROBE_BUSY_RETRY_DELAY_MS)
        assertEquals(3, BleCentralKeepAliveService.MAX_PROBE_RETRIES)

        assertNull(KeepAliveIntervalCalculator.computeMedianMs(emptyList()))
        assertNull(KeepAliveIntervalCalculator.classifyIntervalFromSamplesMs(emptyList()))
        assertEquals(15L, KeepAliveIntervalCalculator.computeMedianMs(listOf(150L, 15L, 15L)))
        assertEquals("15", KeepAliveIntervalCalculator.classifyIntervalFromSamplesMs(listOf(150L, 15L, 15L)))
        assertEquals(29L, KeepAliveIntervalCalculator.computeMedianMs(listOf(28L, 29L, 30L)))
        assertEquals("15", KeepAliveIntervalCalculator.classifyIntervalFromSamplesMs(listOf(28L, 29L, 30L)))
        assertEquals(58L, KeepAliveIntervalCalculator.computeMedianMs(listOf(45L, 58L, 60L)))
        assertEquals("30", KeepAliveIntervalCalculator.classifyIntervalFromSamplesMs(listOf(45L, 58L, 60L)))
        assertEquals(22L, KeepAliveIntervalCalculator.computeMedianMs(listOf(37L, 19L, 22L)))
        assertEquals(45L, KeepAliveIntervalCalculator.computeMedianMs(listOf(60L, 45L, 35L)))
        assertEquals(25L, KeepAliveIntervalCalculator.computeMedianMs(listOf(20L, 30L)))

        assertEquals("15", KeepAliveIntervalCalculator.classifyIntervalFromRttMs(0L))
        assertEquals("15", KeepAliveIntervalCalculator.classifyIntervalFromRttMs(29L))
        assertEquals("15", KeepAliveIntervalCalculator.classifyIntervalFromRttMs(37L))
        assertEquals("30", KeepAliveIntervalCalculator.classifyIntervalFromRttMs(38L))
        assertEquals("30", KeepAliveIntervalCalculator.classifyIntervalFromRttMs(60L))
    }

    @Test
    fun testIntervalUnitsCalculationAndClassification() {
        val cases = listOf(
            Triple(12, 15, "15"),
            Triple(16, 20, "15"),
            Triple(24, 30, "30"),
            Triple(36, 45, "30"),
            Triple(0, 0, null),
            Triple(-1, 0, null)
        )
        for ((units, milliseconds, classification) in cases) {
            assertEquals(milliseconds, KeepAliveIntervalCalculator.intervalUnitsToMs(units))
            assertEquals(classification, KeepAliveIntervalCalculator.classifyIntervalFromUnits(units))
        }
    }

    @Test
    fun testSettledProbeSamplesRejectsCongestedFalsePositives() {
        val cases = listOf(
            listOf(28L, 29L, 30L, 31L, 29L) to "15",
            listOf(150L, 29L, 30L, 55L, 48L) to "15",
            listOf(58L, 60L, 61L, 59L, 62L) to "30",
            listOf(48L, 45L, 43L, 46L, 44L) to null,
            listOf(612L, 506L, 365L, 444L, 385L) to null,
            listOf(42L, 44L, 33L, 45L, 41L) to null,
            listOf(29L, 30L) to null,
            listOf(37L, 38L, 39L) to "15",
            listOf(52L, 120L, 121L) to "30"
        )
        for ((samples, classification) in cases) {
            assertEquals("Samples $samples", classification, KeepAliveIntervalCalculator.classifySettledProbeSamples(samples))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class BleCentralKeepAliveScanPermissionTest {
    @Test
    @Config(shadows = [Api30GattServerBluetoothManager::class])
    fun api30UsesFineLocationForScanningButCanConnectThroughGattServerWithoutIt() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(BleCentralKeepAliveService.hasBluetoothConnectPermission(application))
        assertFalse(BleCentralKeepAliveService.hasBluetoothScanPermission(application))

        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val service = controller.get()
        try {
            val manager = checkNotNull(service.getSystemService(BluetoothManager::class.java))
            val adapter = checkNotNull(manager.adapter)
            shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
            val device = adapter.getRemoteDevice("02:00:00:00:00:30")
            shadowOf(device).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
            Shadow.extract<Api30GattServerBluetoothManager>(manager)
                .addDevice(BluetoothProfile.GATT_SERVER, BluetoothProfile.STATE_CONNECTED, device)

            service.bleConnector.connectToCompanion(false)
            val snapshot = BleCentralKeepAliveState.snapshot.value
            assertEquals(BleCentralRoleState.CONNECTING, snapshot.state)
            assertEquals(CompanionMacSource.GATT_SERVER_FALLBACK, snapshot.targetSource)
            assertEquals(device.address, snapshot.targetMac)
            assertEquals(1, shadowOf(device).bluetoothGatts.size)

            shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            assertTrue(BleCentralKeepAliveService.hasBluetoothScanPermission(application))
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [34, 35])
    fun android12AndLaterUseBluetoothScanAndConnectPermissions() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(application).denyPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        assertFalse(BleCentralKeepAliveService.hasBluetoothScanPermission(application))
        assertFalse(BleCentralKeepAliveService.hasBluetoothConnectPermission(application))
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        assertTrue(BleCentralKeepAliveService.hasBluetoothScanPermission(application))
        assertTrue(BleCentralKeepAliveService.hasBluetoothConnectPermission(application))
    }
}

@Implements(BluetoothManager::class, maxSdk = 30)
class Api30GattServerBluetoothManager : ShadowBluetoothManager() {
    @Implementation
    // Route the API 30 binder lookup through the device table populated by addDevice().
    protected fun getConnectedDevices(profile: Int): List<BluetoothDevice> =
        getDevicesMatchingConnectionStates(profile, intArrayOf(BluetoothProfile.STATE_CONNECTED))
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
class BleCentralKeepAlivePowerTest {
    private val service = Robolectric.buildService(BleCentralKeepAliveService::class.java).get()
    private val callback = service.gattCallback
    private val keepAlive = BluetoothGattService(
        BleCentralKeepAliveService.KEEPALIVE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
    )
    private val notification = keepAlive.characteristic(
        BleCentralKeepAliveService.KEEPALIVE_CHAR_UUID,
        BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY
    )
    private val control = keepAlive.characteristic(
        BleCentralKeepAliveService.KEEPALIVE_INTERVAL_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE
    )
    private val gatt = ShadowBluetoothGatt.newInstance(FeatureGattTestDevice(keepAlive).device)
    private val recording = Shadow.extract<RecordingFeatureGatt>(gatt)
    private val governor = service.powerLink.powerGovernor

    @Test
    fun unbondedNativeIphoneServicesKeepLinkOpenWithoutRetry() {
        shadowOf(gatt.device).setBondState(BluetoothDevice.BOND_NONE)
        recording.gattCallback = callback
        recording.addDiscoverableService(BluetoothGattService(
            com.gw7.netbridge.ancs.AncsProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
        ))
        service.bleConnector.activeGatt = gatt
        service.gattSession.beginInitialServiceDiscoveryIfNeeded(gatt)
        advance(0)
        assertTrue(service.featureClients.isStartedForGatt)
        assertFalse(service.gattSession.keepAliveSubscribedForGatt)
        assertFalse(service.gattSession.gattCacheRefreshedForGatt)
        assertNull(service.gattSession.discoverRetryRunnable)
        assertEquals(gatt, service.bleConnector.activeGatt)
    }

    private fun startLink(adaptive: Boolean, interactive: Boolean = true): LinkPowerFrame {
        recording.gattCallback = callback
        service.bleConnector.activeGatt = gatt
        service.gattSession.keepAliveIntervalCharacteristicForGatt = control
        service.gattSession.keepAliveSubscribedForGatt = true
        service.gattSession.keepAliveSubscribedViaCccdForGatt = true
        governor.onLinkEstablished(isInteractive = interactive, isDeepIdle = false)
        advance(0)
        val hello = LinkPowerProtocol.decode(recording.attempts.single().second)!!
        assertEquals(LinkPowerType.HELLO, hello.type)
        if (adaptive) {
            val caps = hello.copy(body = LinkPowerBody.Caps(0x0f))
            callback.onCharacteristicChanged(gatt, notification, LinkPowerProtocol.encode(caps))
            advance(0)
        }
        assertEquals(adaptive, governor.isAdaptiveActive)
        recording.attempts.clear()
        return hello
    }

    private fun intents() = recording.attempts.mapNotNull { LinkPowerProtocol.decode(it.second) }
        .filter { it.type == LinkPowerType.INTENT }

    private fun updateConnection(
        interval: Int, latency: Int, timeout: Int, status: Int = 0,
        gattCallback: BluetoothGattCallback = callback
    ) {
        ReflectionHelpers.callInstanceMethod<Unit>(
            gattCallback, "onConnectionUpdated",
            ClassParameter.from(BluetoothGatt::class.java, gatt),
            ClassParameter.from(Int::class.javaPrimitiveType, interval),
            ClassParameter.from(Int::class.javaPrimitiveType, latency),
            ClassParameter.from(Int::class.javaPrimitiveType, timeout),
            ClassParameter.from(Int::class.javaPrimitiveType, status)
        )
        advance(0)
    }

    @Test
    fun adaptiveEpochAcceptsAsciiResetAndIgnoresProbeWithoutFeatures() {
        startLink(adaptive = true)
        callback.onCharacteristicChanged(gatt, notification, "PROBE".encodeToByteArray())
        advance(0)

        assertEquals(gatt, service.bleConnector.activeGatt)
        assertFalse(service.gattSession.probeRediscoveryTriggeredForGatt)
        assertFalse(service.intervalProber.initialProbeStartedForGatt)
        assertTrue(recording.attempts.isEmpty())

        callback.onCharacteristicChanged(gatt, notification, "RESET".encodeToByteArray())
        advance(0)

        assertNull(service.bleConnector.activeGatt)
        assertFalse(governor.isAdaptiveActive)
        val reconnect = checkNotNull(service.bleConnector.pendingRetryRunnable)
        advance(KeepAliveStateMachine.RESET_RECONNECT_DELAY_MS - 1)
        assertTrue(service.bleConnector.pendingRetryRunnable === reconnect)
        advance(1)
        assertTrue(service.bleConnector.pendingRetryRunnable !== reconnect)
    }

    private val features = BluetoothGattService(FeatureChannel.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    private val output = features.characteristic(FeatureChannel.OUTPUT, BluetoothGattCharacteristic.PROPERTY_INDICATE,
        BleCentralKeepAliveService.CCCD_UUID)
    private val channel get() = service.featureClients.featureChannel

    private fun startControls(): LinkPowerFrame {
        features.characteristic(FeatureChannel.INPUT, BluetoothGattCharacteristic.PROPERTY_WRITE)
        recording.gattCallback = object : BluetoothGattCallback() {}
        recording.addDiscoverableService(features)
        recording.allowCharacteristicNotification(output)
        assertTrue(gatt.discoverServices())
        val first = startLink(adaptive = true)
        service.featureClients.afterInitialKeepAlive(gatt)
        finishHandshake()
        return first
    }

    private fun finishHandshake() {
        // A preceding CCCD write or READY ACK may have spent the current ATT slot.
        advance(FeatureLink.RETRY_MS)
        val hello = recording.attempts.filter { it.first == FeatureChannel.INPUT }.single().second
        assertEquals(FeatureFrameType.HELLO, FeatureHeader.parse(hello, 1).type)
        val payload = FeatureNegotiation.ready(FeatureFrame.parse(hello.drop(1).toByteArray()).payload, FeatureMask.ALL)
        val ready = FeatureFrame(FeatureHeader(FeatureFrameType.READY, 0, 0, payload.size), payload)
        callback.onCharacteristicChanged(gatt, output, FeatureFragments.value(ready.bytes, 0))
        advance(300)
        assertTrue(recording.attempts.last().second.contentEquals(FeatureFragments.ack(0)))
        assertTrue(channel.connection.value.connected)
        recording.attempts.clear()
    }

    private fun receivePower(frame: LinkPowerFrame) {
        callback.onCharacteristicChanged(gatt, notification, LinkPowerProtocol.encode(frame))
        advance(0)
    }

    @Test
    fun restartProbeChecksEpochAndRenegotiatesControlsOnceOnSameGatt() {
        val first = startControls()
        val session = channel.sessionId
        callback.onCharacteristicChanged(gatt, notification, "PROBE".encodeToByteArray())
        advance(0)
        val check = intents().single()
        assertEquals(first.epoch, check.epoch)
        assertTrue(channel.connection.value.connected)
        val rejected = check.copy(body = LinkPowerBody.Ack(LinkPowerType.INTENT, LinkPowerAckResult.REJECTED_EPOCH))
        receivePower(rejected)
        val fresh = recording.attempts.mapNotNull { LinkPowerProtocol.decode(it.second) }
            .single { it.type == LinkPowerType.HELLO }
        assertTrue(fresh.epoch != first.epoch)
        assertFalse(channel.connection.value.connected)
        callback.onCharacteristicChanged(gatt, notification, "PROBE".encodeToByteArray())
        advance(0)
        assertFalse(service.gattSession.probeRediscoveryTriggeredForGatt)
        val caps = fresh.copy(body = LinkPowerBody.Caps(0x0f))
        receivePower(caps)
        receivePower(rejected)
        recording.descriptorStatuses.addLast(BluetoothGatt.GATT_FAILURE)
        finishHandshake()
        assertEquals(1, recording.descriptorStatuses.size)
        receivePower(caps)
        receivePower(rejected)
        advance(3_100)
        assertEquals(session + 1, channel.sessionId)
        assertTrue(channel.connection.value.connected)
        assertTrue(recording.attempts.none { it.first == FeatureChannel.INPUT })
        assertTrue(service.bleConnector.activeGatt === gatt)
        assertFalse(service.intervalProber.initialProbeStartedForGatt)
    }

    @Test
    fun disabledAdaptivePowerOnlyRestartsControlsOnExplicitFirstCapsReply() {
        val first = startControls()
        val session = channel.sessionId
        receivePower(first.copy(body = LinkPowerBody.Caps(0)))
        assertFalse(governor.isAdaptiveActive)
        fun probe(): LinkPowerFrame {
            recording.attempts.clear()
            callback.onCharacteristicChanged(gatt, notification, "PROBE".encodeToByteArray())
            advance(0)
            val hello = LinkPowerProtocol.decode(recording.attempts.single().second)!!
            assertTrue((hello.body as LinkPowerBody.Hello).flags and LinkPowerProtocol.FLAG_FEATURE_REPROBE != 0)
            return hello
        }
        // Beta 3 and healthy links omit the optional reply bit.
        val healthy = probe()
        receivePower(healthy.copy(body = LinkPowerBody.Caps(0)))
        assertEquals(session, channel.sessionId)
        val fresh = probe()
        val hint = LinkPowerBody.Caps(LinkPowerProtocol.FLAG_FEATURE_REPROBE)
        receivePower(healthy.copy(body = hint))
        assertTrue(channel.connection.value.connected)
        receivePower(fresh.copy(body = hint))
        assertFalse(governor.isAdaptiveActive)
        assertFalse(channel.connection.value.connected)
        finishHandshake()
        receivePower(fresh.copy(body = hint))
        assertEquals(session + 1, channel.sessionId)
        assertTrue(channel.connection.value.connected)
    }

    @Test
    fun rejectedObservationRecoversWithoutProbeButSteadyStateDoesNotResetControls() {
        val first = startControls()
        val session = channel.sessionId
        callback.onCharacteristicChanged(gatt, notification, "PROBE".encodeToByteArray())
        advance(0)
        receivePower(intents().single().copy(body = LinkPowerBody.Ack(LinkPowerType.INTENT, LinkPowerAckResult.ACCEPTED)))
        receivePower(first.copy(body = LinkPowerBody.Caps(0x1f)))
        assertEquals(session, channel.sessionId)
        assertTrue(recording.attempts.none { it.first == FeatureChannel.INPUT })
        recording.attempts.clear()
        updateConnection(interval = 12, latency = 0, timeout = 300)
        val obs = recording.attempts.mapNotNull { LinkPowerProtocol.decode(it.second) }.single { it.type == LinkPowerType.OBS }
        receivePower(obs.copy(body = LinkPowerBody.Ack(LinkPowerType.OBS, LinkPowerAckResult.REJECTED_EPOCH)))
        assertEquals(session + 1, channel.sessionId)
        finishHandshake()
    }

    @Test
    fun screenOffMovesImminentBurstRetryFromHandlerToWakeupAlarm() {
        val pm = checkNotNull(service.getSystemService(PowerManager::class.java))
        val am = checkNotNull(service.getSystemService(AlarmManager::class.java))
        val shadowAm = shadowOf(am)
        val receiver = service.screenPowerReceiver
        shadowOf(pm).setIsInteractive(true)
        startLink(adaptive = false)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS - 250)
        assertTrue(shadowAm.scheduledAlarms.isEmpty())

        shadowOf(pm).setIsInteractive(false)
        receiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF))
        advance(0)
        val migrated = shadowAm.scheduledAlarms.single()
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, migrated.type)
        advance(249)
        assertTrue(shadowAm.scheduledAlarms.single().onAlarmListener === migrated.onAlarmListener)
        advance(1)
        assertTrue(shadowAm.scheduledAlarms.single().onAlarmListener !== migrated.onAlarmListener)
    }

    @Test
    fun staleBurstRetryAlarmDoesNotReplacePeripheralRejectionBackoff() {
        val pm = checkNotNull(service.getSystemService(PowerManager::class.java))
        val am = checkNotNull(service.getSystemService(AlarmManager::class.java))
        val shadowAm = shadowOf(am)
        // Use the wakeup alarm path without arming a separate demand-expiry timer.
        shadowOf(pm).setIsInteractive(false)
        startLink(adaptive = true)
        val original = checkNotNull(shadowAm.scheduledAlarms.single().onAlarmListener)

        repeat(2) { updateConnection(interval = 0, latency = 0, timeout = 0, status = 26) }
        val replacement = checkNotNull(shadowAm.scheduledAlarms.single().onAlarmListener)
        assertTrue(original !== replacement)

        original.onAlarm()
        advance(0)
        assertTrue(shadowAm.scheduledAlarms.single().onAlarmListener === replacement)
        advance(LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS - 1)
        assertTrue(shadowAm.scheduledAlarms.single().onAlarmListener === replacement)
        advance(1)
        assertTrue(shadowAm.scheduledAlarms.single().onAlarmListener !== replacement)
    }

    @Test
    fun adaptiveCallbackWritesRawObservation() {
        startLink(adaptive = true)
        updateConnection(interval = 24, latency = 3, timeout = 420)
        val (characteristic, bytes) = recording.attempts.single()
        assertEquals(control.uuid, characteristic)
        assertEquals(LinkPowerBody.Obs(1, 0, 24, 3, 420), LinkPowerProtocol.decode(bytes)?.body)
        val state = BleCentralKeepAliveState.snapshot.value
        assertEquals(30f, state.observedIntervalMs)
        assertEquals(3, state.observedLatency)
    }

    @Test
    fun queuedIntentGetsTwoSecondsFromTheGattWriteAttempt() {
        startLink(adaptive = true, interactive = false)
        service.gattSession.keepAliveSubscribedForGatt = false
        advance(LinkPowerGovernor.HOLD_BURST_MS + LinkPowerGovernor.ACK_TIMEOUT_MS)
        assertTrue(recording.attempts.isEmpty())

        service.gattSession.keepAliveSubscribedForGatt = true
        updateConnection(interval = 24, latency = 0, timeout = 420)
        val intent = intents().single()
        assertEquals(LinkPowerGear.DOZE_SLEEP, intent.gear)
        advance(1_999)
        assertEquals(listOf(intent), intents())
        advance(1)
        assertEquals(listOf(intent, intent), intents())
    }

    @Test
    fun currentImmediateIntentRetriesBothWriteFailurePathsAndStopsAfterTwoRetries() {
        startLink(adaptive = true)
        recording.busyWrites = 1
        recording.failedWrites = 2
        governor.notifyActivity(LinkPowerReason.SCREEN_ON)
        val burst = intents().single()
        assertEquals(LinkPowerGear.ACTIVE_BURST, burst.gear)

        advance(199)
        assertEquals(listOf(burst), intents())
        advance(1)
        assertEquals(listOf(burst, burst), intents())
        advance(200)
        assertEquals(listOf(burst, burst, burst), intents())
        advance(200)
        assertEquals(listOf(burst, burst, burst), intents())
    }

    @Test
    fun failedDownshiftUsesTheWriteRetryBudgetBeforeRollingBack() {
        startLink(adaptive = true, interactive = false)
        recording.busyWrites = 3
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val downshift = intents().single()

        advance(400)
        val rollback = intents().last()
        assertEquals(LinkPowerGear.ACTIVE_BURST, rollback.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.ROLLBACK), rollback.body)
        advance(LinkPowerGovernor.ACK_TIMEOUT_MS)
        assertEquals(listOf(downshift, downshift, downshift, rollback), intents())
    }

    @Test
    fun delayedGattFailureAfterAckTimeoutSharesTheSameFrameRetryBudget() {
        startLink(adaptive = true, interactive = false)
        recording.busyWrites = 1
        recording.reportWrites = false
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val downshift = intents().single()
        advance(200)
        assertEquals(listOf(downshift, downshift), intents())

        advance(LinkPowerGovernor.ACK_TIMEOUT_MS)
        // The ACK retry is queued behind the outstanding GATT write.
        assertEquals(listOf(downshift, downshift), intents())
        recording.reportWrites = true
        recording.failedWrites = 1
        callback.onCharacteristicWrite(gatt, control, BluetoothGatt.GATT_FAILURE)
        advance(0)

        val rollback = intents().last()
        assertEquals(LinkPowerGear.ACTIVE_BURST, rollback.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.ROLLBACK), rollback.body)
        advance(LinkPowerGovernor.ACK_TIMEOUT_MS)
        assertEquals(listOf(downshift, downshift, downshift, rollback), intents())
    }

    @Test
    fun failedObservationIsNotRetried() {
        startLink(adaptive = true)
        recording.failedWrites = 1
        updateConnection(interval = 24, latency = 3, timeout = 420)
        advance(500)

        assertEquals(LinkPowerType.OBS, LinkPowerProtocol.decode(recording.attempts.single().second)?.type)
    }

    @Test
    fun downshiftSupersededByUpshiftIsNotRetriedAfterWriteFailure() {
        startLink(adaptive = true, interactive = false)
        recording.failedWrites = 1
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val downshift = intents().single()
        assertEquals(LinkPowerGear.DOZE_SLEEP, downshift.gear)

        governor.notifyActivity(LinkPowerReason.SCREEN_ON)
        advance(0)
        val burst = intents().last()
        assertEquals(LinkPowerGear.ACTIVE_BURST, burst.gear)
        advance(2_000)
        assertEquals(listOf(downshift, burst), intents())
    }

    @Test
    fun rollbackPublishesLegacyStateAndWrites15OnTheSameGatt() {
        val hello = startLink(adaptive = true)
        val rollback = hello.copy(body = LinkPowerBody.Wake(LinkPowerReason.ROLLBACK))
        callback.onCharacteristicChanged(gatt, notification, LinkPowerProtocol.encode(rollback))
        advance(0)

        assertFalse(BleCentralKeepAliveState.snapshot.value.isAdaptiveActive)
        assertEquals(LinkPowerGear.ACTIVE_BURST, BleCentralKeepAliveState.snapshot.value.gear)
        assertEquals(gatt, service.bleConnector.activeGatt)
        assertFalse(service.intervalProber.initialProbeStartedForGatt)
        assertEquals(listOf("15"), recording.attempts.map { it.second.decodeToString() })
    }

    @Test
    fun late45msCallbackDoesNotWrite30DuringRollbackSuppression() {
        val hello = startLink(adaptive = true)
        val rollback = hello.copy(body = LinkPowerBody.Wake(LinkPowerReason.ROLLBACK))
        callback.onCharacteristicChanged(gatt, notification, LinkPowerProtocol.encode(rollback))
        advance(0)

        updateConnection(interval = 36, latency = 0, timeout = 300)
        advance(4_999)
        updateConnection(interval = 36, latency = 0, timeout = 300)
        assertEquals(listOf("15"), recording.attempts.map { it.second.decodeToString() })

        advance(1)
        updateConnection(interval = 36, latency = 0, timeout = 300)
        assertEquals(listOf("15", "30"), recording.attempts.map { it.second.decodeToString() })
    }

    @Test
    fun asciiCompanionStillReceivesIntervalReportsWithoutCaps() {
        startLink(adaptive = false)
        updateConnection(interval = 12, latency = 0, timeout = 300)
        updateConnection(interval = 24, latency = 0, timeout = 300)

        assertEquals(listOf("15", "30"), recording.attempts.map { it.second.decodeToString() })
    }

    @Test
    fun peerProbeAfterRollbackOrDisabledCapsRestartsAdaptiveEpochWithoutLegacyRttProbe() {
        val hello = startLink(adaptive = true)
        val disableCaps = hello.copy(body = LinkPowerBody.Caps(0x0e))
        callback.onCharacteristicChanged(gatt, notification, LinkPowerProtocol.encode(disableCaps))
        advance(0)
        assertFalse(governor.isAdaptiveActive)
        recording.attempts.clear()

        callback.onCharacteristicChanged(gatt, notification, "PROBE".encodeToByteArray())
        advance(0)

        assertFalse(service.intervalProber.initialProbeStartedForGatt)
        assertFalse(service.intervalProber.probeInProgress)
        assertFalse(service.gattSession.probeRediscoveryTriggeredForGatt)
        val renegotiatedHello = LinkPowerProtocol.decode(recording.attempts.single().second)!!
        assertEquals(LinkPowerType.HELLO, renegotiatedHello.type)
        assertTrue(renegotiatedHello.epoch != hello.epoch)

        val enableCaps = renegotiatedHello.copy(body = LinkPowerBody.Caps(0x1f))
        callback.onCharacteristicChanged(gatt, notification, LinkPowerProtocol.encode(enableCaps))
        advance(0)
        assertTrue(governor.isAdaptiveActive)
        assertTrue(BleCentralKeepAliveState.snapshot.value.isAdaptiveActive)
    }

    @Test
    fun gw7SleepConnectionUpdateStaysInSleepAndPublishesLatency() {
        startLink(adaptive = true)
        governor.onPowerState(isInteractive = false, isDeepIdle = true)
        advance(LinkPowerGovernor.SCREEN_OFF_BURST_CAP_MS)
        val sleepIntent = intents().single()
        assertEquals(LinkPowerGear.DOZE_SLEEP, sleepIntent.gear)
        callback.onCharacteristicChanged(
            gatt,
            notification,
            LinkPowerProtocol.encode(sleepIntent.copy(body = LinkPowerBody.Ack(LinkPowerType.INTENT, LinkPowerAckResult.ACCEPTED)))
        )
        advance(0)
        recording.attempts.clear()

        updateConnection(interval = 96, latency = 2, timeout = 500)

        assertEquals(LinkPowerGear.DOZE_SLEEP, governor.gear)
        assertEquals(LinkPowerGear.DOZE_SLEEP, BleCentralKeepAliveState.snapshot.value.gear)
        assertEquals(120f, BleCentralKeepAliveState.snapshot.value.observedIntervalMs)
        assertEquals(2, BleCentralKeepAliveState.snapshot.value.observedLatency)
        val obs = LinkPowerProtocol.decode(recording.attempts.single().second)!!
        assertEquals(LinkPowerBody.Obs(1, 0, 96, 2, 500), obs.body)
    }

    @Test
    fun asciiCompanionProbeStillRunsLegacyPathWhenAdaptiveNeverSeen() {
        startLink(adaptive = false)
        shadowOf(gatt).apply {
            gattCallback = object : BluetoothGattCallback() {}
            addDiscoverableService(keepAlive)
        }
        assertTrue(gatt.discoverServices())
        shadowOf(gatt).gattCallback = callback
        recording.attributeReadValue = ByteArray(0)
        recording.attempts.clear()

        callback.onCharacteristicChanged(gatt, notification, "PROBE".encodeToByteArray())
        advance(0)

        assertTrue(service.intervalProber.initialProbeStartedForGatt)
        assertEquals(listOf("15"), recording.attempts.map { it.second.decodeToString() })
        assertFalse(governor.isAdaptiveActive)
    }

    @Test
    fun gattRecoveryIsBoundedReleasedAtHandshakeAndCancelledOnStop() {
        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val monitor = controller.get().linkMonitor
        try {
            monitor.beginRecovery()
            val lock = checkNotNull(monitor.recoveryLock)
            assertTrue(lock.isHeld)
            monitor.beginRecovery()
            monitor.updateControls(true)
            assertFalse(lock.isHeld)
            assertTrue(BleCentralKeepAliveState.snapshot.value.controlsReady)
            monitor.updateControls(false)
            assertFalse(BleCentralKeepAliveState.snapshot.value.controlsReady)
            monitor.beginRecovery()
            assertTrue(lock.isHeld)
            monitor.releaseRecovery()
            monitor.beginRecovery()
            assertFalse(lock.isHeld)
            advance(180_001)
            monitor.beginRecovery()
            assertTrue(lock.isHeld)
        } finally {
            controller.destroy()
        }
        assertFalse(checkNotNull(monitor.recoveryLock).isHeld)
    }

    @Test
    fun validatedInternetDoesNotImplyReadyCommands() {
        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        try {
            val monitor = controller.get().linkMonitor
            val network = org.robolectric.shadows.ShadowNetwork.newInstance(17)
            val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addTransportType(android.net.NetworkCapabilities.TRANSPORT_BLUETOOTH)
            shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            monitor.updateNetwork(network, caps)
            val recovering = monitor.notification("Scanning")
            org.junit.Assert.assertNotEquals("Scanning", recovering)
            monitor.updateControls(true)
            org.junit.Assert.assertNotEquals(recovering, monitor.notification("Scanning"))
            monitor.updateControls(false)
            assertEquals(recovering, monitor.notification("Scanning"))
            monitor.updateNetwork(network, null)
            assertEquals("Scanning", monitor.notification("Scanning"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun telegramWakeLockReleasesEarlyAndCanBeReacquired() {
        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val listener = Robolectric.buildService(TelegramNotificationListenerService::class.java).create()
        fun post(packageName: String) {
            val notification = Notification.Builder(controller.get(), "messages").build()
            listener.get().onNotificationPosted(StatusBarNotification(packageName, packageName, 1, null,
                10001, 0, 0, notification, Process.myUserHandle(), 0L))
            advance(0)
        }
        try {
            BleCentralKeepAliveService.wakeForTelegram()
            advance(0)
            val lock = checkNotNull(controller.get().telegramWakeLock)
            assertTrue(lock.isHeld)
            post("com.example.other")
            assertTrue(lock.isHeld)
            post(TelegramWearBridge.PACKAGE)
            post(TelegramWearBridge.PACKAGE)
            assertFalse(lock.isHeld)
            BleCentralKeepAliveService.wakeForTelegram()
            advance(0)
            assertTrue(lock.isHeld)
            advance(2_999)
            assertTrue(lock.isHeld)
            advance(2)
            assertFalse(lock.isHeld)
        } finally {
            listener.destroy()
            controller.destroy()
        }
    }

    @Test
    fun statusNotificationDefersScreenOffUpdatesAndFlushesLatestOnScreenOn() {
        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val liveService = controller.get()
        try {
            val pm = shadowOf(checkNotNull(liveService.getSystemService(PowerManager::class.java)))
            val nm = checkNotNull(liveService.getSystemService(NotificationManager::class.java))
            val receiver = liveService.screenPowerReceiver
            fun update(text: String) = liveService.updateNotification(text)
            fun postedText() = nm.activeNotifications.single().notification.extras
                .getCharSequence(Notification.EXTRA_TEXT)?.toString()

            pm.setIsInteractive(true)
            update("Connected")
            assertEquals("Connected", postedText())
            pm.setIsInteractive(false)
            update("Retrying")
            update("Reconnected")
            assertEquals("Connected", postedText())
            pm.setIsInteractive(true)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_ON))
            advance(0)
            assertEquals("Reconnected", postedText())

            pm.setIsInteractive(false)
            update("Scanning")
            liveService.updateNotification("Subscribed", immediate = true)
            assertEquals("Subscribed", postedText())
            pm.setIsInteractive(true)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_ON))
            advance(0)
            assertEquals("Subscribed", postedText())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun screenOffWakeupAlarmDrivesDozeSleepOnceAndCancelsOnScreenOnOrDestroy() {
        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val liveService = controller.get()
        var destroyed = false
        try {
            val liveCallback = liveService.gattCallback
            val liveGovernor = liveService.powerLink.powerGovernor
            val receiver = liveService.screenPowerReceiver
            val pm = checkNotNull(liveService.getSystemService(PowerManager::class.java))
            val am = checkNotNull(liveService.getSystemService(AlarmManager::class.java))
            val shadowAm = shadowOf(am)

            recording.gattCallback = liveCallback
            liveService.bleConnector.activeGatt = gatt
            liveService.gattSession.keepAliveIntervalCharacteristicForGatt = control
            liveService.gattSession.keepAliveSubscribedForGatt = true
            liveService.gattSession.keepAliveSubscribedViaCccdForGatt = true

            shadowOf(pm).setIsInteractive(true)
            liveGovernor.onLinkEstablished(isInteractive = true, isDeepIdle = false)
            advance(0)
            val hello = LinkPowerProtocol.decode(recording.attempts.single().second)!!
            liveCallback.onCharacteristicChanged(
                gatt,
                notification,
                LinkPowerProtocol.encode(hello.copy(body = LinkPowerBody.Caps(0x0f)))
            )
            advance(0)
            liveGovernor.onConnectionUpdated(12, 0, 500, 0)
            advance(0)
            recording.attempts.clear()

            shadowOf(pm).setIsInteractive(false)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_OFF))
            advance(0)
            assertEquals(1, shadowAm.scheduledAlarms.size)
            val initialAlarm = shadowAm.scheduledAlarms.single()
            assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, initialAlarm.type)

            // The confirmed burst needs only the final sleep alarm.
            advance(LinkPowerGovernor.SCREEN_OFF_BURST_CAP_MS)
            assertTrue(intents().isEmpty())
            assertEquals(1, shadowAm.scheduledAlarms.size)
            val sleepAlarm = shadowAm.scheduledAlarms.single()
            assertTrue(initialAlarm === sleepAlarm)

            // Simulate Exynos deep sleep advancing elapsedRealtime while Handler uptimeMillis stays frozen.
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(LinkPowerGovernor.IDLE_TO_SLEEP_DELAY_MS))
            advance(0)
            assertTrue(intents().none { it.gear == LinkPowerGear.DOZE_SLEEP })

            // Simulate AlarmManagerService consuming and dispatching the one-shot alarm while Handler stays frozen.
            am.cancel(checkNotNull(sleepAlarm.onAlarmListener))
            checkNotNull(sleepAlarm.onAlarmListener).onAlarm()
            advance(0)
            val sleepIntents = intents().filter { it.gear == LinkPowerGear.DOZE_SLEEP }
            assertEquals(1, sleepIntents.size)
            assertEquals(LinkPowerBody.Intent(LinkPowerReason.IDLE_TIMEOUT), sleepIntents.single().body)
            val wakeLock = liveService.powerTransitionWakeLock
            assertTrue(checkNotNull(wakeLock).isHeld)

            // Complete INTENT write, deliver ACK, update connection, and complete OBS write -> wakelock releases immediately.
            liveCallback.onCharacteristicWrite(gatt, control, BluetoothGatt.GATT_SUCCESS)
            advance(0)
            liveCallback.onCharacteristicChanged(
                gatt,
                notification,
                LinkPowerProtocol.encode(sleepIntents.single().copy(body = LinkPowerBody.Ack(LinkPowerType.INTENT, LinkPowerAckResult.ACCEPTED)))
            )
            advance(0)
            assertTrue(wakeLock.isHeld)
            updateConnection(interval = 96, latency = 2, timeout = 500, gattCallback = liveCallback)
            liveCallback.onCharacteristicWrite(gatt, control, BluetoothGatt.GATT_SUCCESS)
            advance(0)
            assertFalse(wakeLock.isHeld)
            advance(LinkPowerGovernor.IDLE_TO_SLEEP_DELAY_MS)
            assertEquals(1, intents().count { it.gear == LinkPowerGear.DOZE_SLEEP })
            assertEquals(LinkPowerGear.DOZE_SLEEP, liveGovernor.gear)

            // Screen off arms both demand expiry and the unconfirmed burst retry.
            shadowOf(pm).setIsInteractive(true)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_ON))
            advance(0)
            assertTrue(shadowAm.scheduledAlarms.isEmpty())

            shadowOf(pm).setIsInteractive(false)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_OFF))
            advance(0)
            assertEquals(2, shadowAm.scheduledAlarms.size)
            assertTrue(shadowAm.scheduledAlarms.all { it.type == AlarmManager.ELAPSED_REALTIME_WAKEUP })

            shadowOf(pm).setIsInteractive(true)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_ON))
            advance(0)
            assertTrue(shadowAm.scheduledAlarms.isEmpty())

            // Re-arm on screen off and verify onDestroy cancels both alarms.
            shadowOf(pm).setIsInteractive(false)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_OFF))
            advance(0)
            assertEquals(2, shadowAm.scheduledAlarms.size)

            controller.destroy()
            destroyed = true
            advance(0)
            assertTrue(shadowAm.scheduledAlarms.isEmpty())
        } finally {
            if (!destroyed) controller.destroy()
        }
    }

    @Test
    fun screenOffStopsInitialScanAndCancelsBothTimeouts() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT
        )
        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val liveService = controller.get()
        try {
            val manager = checkNotNull(liveService.getSystemService(BluetoothManager::class.java))
            val adapter = checkNotNull(manager.adapter)
            shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
            val scanner = shadowOf(checkNotNull(adapter.bluetoothLeScanner))
            val pm = checkNotNull(liveService.getSystemService(PowerManager::class.java))
            val alarms = shadowOf(checkNotNull(liveService.getSystemService(AlarmManager::class.java)))
            val handler = liveService.mainHandler
            val receiver = liveService.screenPowerReceiver

            shadowOf(pm).setIsInteractive(true)
            liveService.bleConnector.connectToCompanion(false)
            val scanCallback = checkNotNull(liveService.bleConnector.activeScanCallback)
            val timeout = checkNotNull(liveService.bleConnector.scanTimeoutRunnable)
            val alarm = alarms.scheduledAlarms.single { it.tag == "NetBridge:ScanTimeout" }
            val listener = checkNotNull(alarm.onAlarmListener)
            assertTrue(scanCallback in scanner.scanCallbacks)
            assertTrue(handler.hasCallbacks(timeout))
            assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)

            shadowOf(pm).setIsInteractive(false)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_OFF))
            advance(0)

            assertTrue(scanner.scanCallbacks.isEmpty())
            assertNull(liveService.bleConnector.activeScanCallback)
            assertFalse(handler.hasCallbacks(timeout))
            assertTrue(alarms.scheduledAlarms.none { it.onAlarmListener === listener })
            assertNull(liveService.bleConnector.scanTimeoutAlarmListener)

            val retry = checkNotNull(liveService.bleConnector.pendingRetryRunnable)
            listener.onAlarm()
            assertTrue(liveService.bleConnector.pendingRetryRunnable === retry)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun screenOffReconnectBackoffExtendsToFiveMinutesAndScreenOnTriggersImmediateRetry() {
        val stateMachine = KeepAliveStateMachine()
        assertEquals(5_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = true))
        assertEquals(10_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = false))
        assertEquals(20_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = false))
        assertEquals(40_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = false))
        assertEquals(80_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = false))
        assertEquals(160_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = false))
        assertEquals(300_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = false))
        assertEquals(300_000L, stateMachine.onScanTimeoutOrFailed(isScreenInteractive = false))

        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val liveService = controller.get()
        var destroyed = false
        try {
            val receiver = liveService.screenPowerReceiver
            val pm = checkNotNull(liveService.getSystemService(PowerManager::class.java))
            shadowOf(pm).setIsInteractive(false)
            liveService.bleConnector.scheduleReconnect(300_000L)
            assertTrue(liveService.bleConnector.pendingRetryRunnable != null)
            assertFalse(liveService.bleConnector.preferHighPriorityScanOnce)

            shadowOf(pm).setIsInteractive(true)
            receiver.onReceive(liveService, Intent(Intent.ACTION_SCREEN_ON))
            advance(0)

            assertNull(liveService.bleConnector.pendingRetryRunnable)
        } finally {
            if (!destroyed) controller.destroy()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class BleCentralKeepAliveProbeTest {
    private val service = Robolectric.buildService(BleCentralKeepAliveService::class.java).get()
    private val callback = service.gattCallback
    private val keepAliveService = BluetoothGattService(
        BleCentralKeepAliveService.KEEPALIVE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
    )
    private val keepAlive = keepAliveService.characteristic(
        BleCentralKeepAliveService.KEEPALIVE_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_READ
    )
    private val gatt = ShadowBluetoothGatt.newInstance(FeatureGattTestDevice(keepAliveService).device)

    @Test
    fun ignoresProbeWithCachedCharacteristicsWhileDiscoveryIsPending() {
        keepAliveService.characteristic(
            BleCentralKeepAliveService.KEEPALIVE_INTERVAL_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE
        )
        prepareGatt()
        service.gattSession.rediscoverAfterInFlightDiscovery = true

        notifyProbe()

        assertFalse(service.intervalProber.initialProbeStartedForGatt)

        service.gattSession.rediscoverAfterInFlightDiscovery = false
        service.gattSession.discoverRetryRunnable = Runnable {}

        notifyProbe()

        assertFalse(service.intervalProber.initialProbeStartedForGatt)
    }

    @Test
    fun replaysMissingCharacteristicProbeAfterSuccessfulInitialRead() {
        prepareGatt()
        awaitInitialRead(retryCount = 1)

        notifyProbe()
        notifyProbe()

        assertTrue(service.gattSession.awaitingInitialSetupReadForGatt)
        assertTrue(service.gattSession.pendingProbeRediscoveryForGatt)
        assertFalse(service.gattSession.probeRediscoveryTriggeredForGatt)

        callback.onCharacteristicRead(gatt, keepAlive, ByteArray(0), BluetoothGatt.GATT_SUCCESS)
        advance(0)

        assertFalse(service.gattSession.awaitingInitialSetupReadForGatt)
        assertFalse(service.gattSession.pendingProbeRediscoveryForGatt)
        assertTrue(service.gattSession.probeRediscoveryTriggeredForGatt)
        assertEquals(0, service.intervalProber.probeRetryCount)
        assertFalse(service.intervalProber.initialProbeStartedForGatt)
    }

    @Test
    fun initialReadTimeoutPreservesTheRetryCount() {
        prepareGatt()
        awaitInitialRead(retryCount = BleCentralKeepAliveService.MAX_PROBE_RETRIES)

        advance(2_000)

        assertEquals(1, service.gattSession.initialSetupReadTimeoutCount)
        assertEquals(
            BleCentralKeepAliveService.MAX_PROBE_RETRIES,
            service.intervalProber.probeRetryCount
        )
    }

    private fun prepareGatt() {
        shadowOf(gatt).apply {
            gattCallback = object : BluetoothGattCallback() {}
            addDiscoverableService(keepAliveService)
        }
        assertTrue(gatt.discoverServices())
        shadowOf(gatt).gattCallback = callback
        service.bleConnector.activeGatt = gatt
    }

    private fun awaitInitialRead(retryCount: Int) {
        service.gattSession.awaitingInitialSetupReadForGatt = true
        service.intervalProber.probeRetryCount = retryCount
        service.gattSession.awaitKeepAliveRead(gatt)
    }

    private fun notifyProbe() {
        callback.onCharacteristicChanged(gatt, keepAlive, "PROBE".encodeToByteArray())
        advance(0)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class BleCentralKeepAliveSysProxyRecoveryTest {
    @After
    fun resetKickGuard() {
        WearSysProxySettingsEnforcer.resetRuntimeTypeKickGuardForTest()
    }

    @Test
    fun btStateOnSchedulesSysProxyRecoveryKickAndRestoresRuntimeType() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        seedSysProxySettings(application.contentResolver)

        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val service = controller.get()
        try {
            val adapter = checkNotNull(service.getSystemService(BluetoothManager::class.java)?.adapter)
            shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
            val receiver = service.btStateReceiver

            receiver.onReceive(
                service,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON)
            )
            advance(0)
            assertEquals(3, readRuntimeType(application.contentResolver))
            assertFalse(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())

            advance(BleCentralKeepAliveService.SYSPROXY_RECOVERY_START_DELAY_MS - 1L)
            assertEquals(3, readRuntimeType(application.contentResolver))
            assertFalse(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())

            advance(1L)
            assertEquals(2, readRuntimeType(application.contentResolver))
            assertTrue(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())

            advance(BleCentralKeepAliveService.SYSPROXY_RECOVERY_HOLD_MS - 1L)
            assertEquals(2, readRuntimeType(application.contentResolver))
            assertTrue(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())

            advance(1L)
            assertEquals(3, readRuntimeType(application.contentResolver))
            assertFalse(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun btStateOffAndDestroyImmediatelyRestoreRuntimeTypeIfMidKick() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        seedSysProxySettings(application.contentResolver)

        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val service = controller.get()
        var destroyed = false
        try {
            val adapter = checkNotNull(service.getSystemService(BluetoothManager::class.java)?.adapter)
            shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
            val receiver = service.btStateReceiver

            // Case 1: STATE_OFF arrives mid-kick.
            receiver.onReceive(
                service,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON)
            )
            advance(BleCentralKeepAliveService.SYSPROXY_RECOVERY_START_DELAY_MS)
            assertEquals(2, readRuntimeType(application.contentResolver))
            assertTrue(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())

            shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
            receiver.onReceive(
                service,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)
            )
            advance(0)
            assertEquals(3, readRuntimeType(application.contentResolver))
            assertFalse(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())

            // Case 2: Service destroyed mid-kick.
            shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
            receiver.onReceive(
                service,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON)
            )
            advance(BleCentralKeepAliveService.SYSPROXY_RECOVERY_START_DELAY_MS)
            assertEquals(2, readRuntimeType(application.contentResolver))
            assertTrue(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())

            controller.destroy()
            destroyed = true
            advance(0)
            assertEquals(3, readRuntimeType(application.contentResolver))
            assertFalse(WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress())
        } finally {
            if (!destroyed) controller.destroy()
        }
    }

    private fun seedSysProxySettings(resolver: android.content.ContentResolver) {
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE, 3)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_FORCE_BLE_MODE, 1)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_PAIRED_DEVICE_OS_TYPE, 1)
        Settings.Global.putLong(resolver, WearSysProxySettingsEnforcer.KEY_BLUETOOTH_DISABLED_PROFILES, 0L)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_USER_HFP_CLIENT_SETTING, 1)
    }

    private fun readRuntimeType(resolver: android.content.ContentResolver): Int =
        Settings.Global.getInt(resolver, WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE, -1)
}
