package com.gw7.netbridge

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Intent
import android.os.Parcel
import android.os.Parcelable
import android.os.PowerManager
import android.provider.Settings
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_AUDIO_STATE
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_CALL_CHANGED
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_PROFILE_STATE
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.EXTRA_HFP_CALL
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.calls.CallEventLogStore
import com.gw7.netbridge.diagnostics.WearAccessibilityDiagnostics
import com.gw7.netbridge.media.BezelAndOutputBridgeService
import com.gw7.netbridge.hfp.HfpAutoConnectState
import com.gw7.netbridge.hfp.HfpAutoConnectStateMachine
import com.gw7.netbridge.hfp.HfpAutoConnectStateStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class HfpCallCoordinatorTest {
    private val context = RuntimeEnvironment.getApplication()
    private val resolver = context.contentResolver
    private val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private val phone = adapter.getRemoteDevice("02:00:00:00:00:01")
    private val otherPhone = adapter.getRemoteDevice("02:00:00:00:00:02")
    private val priorBleState = BleCentralKeepAliveState.snapshot.value
    private val priorHfpState = HfpAutoConnectStateStore.snapshot.value
    private lateinit var controller: ServiceController<BleCentralKeepAliveService>
    private lateinit var coordinator: HfpCallCoordinator
    private lateinit var machine: HfpAutoConnectStateMachine

    @Before
    fun createService() {
        shadowOf(context).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.WRITE_SECURE_SETTINGS
        )
        BleCentralKeepAliveService.setHfpAutoConnectEnabled(context, true)
        BleCentralKeepAliveService.setHfpAutoTurboEnabled(context, false)
        Settings.Global.putLong(resolver, WearSysProxySettingsEnforcer.KEY_BLUETOOTH_DISABLED_PROFILES, 0L)
        Settings.Global.putInt(resolver, WearSysProxySettingsEnforcer.KEY_USER_HFP_CLIENT_SETTING, 1)
        shadowOf(checkNotNull(context.getSystemService(PowerManager::class.java))).setIsInteractive(true)

        controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        coordinator = controller.get().hfpCalls
        // Keep the state machine eligible for events without starting background HFP checks.
        coordinator.onPowerState(isInteractive = false, isDeepIdle = false)
        coordinator.onBleConnected()
        machine = ReflectionHelpers.getField<Lazy<HfpAutoConnectStateMachine>>(coordinator, "hfp\$delegate").value
    }

    @After
    fun destroyService() {
        try {
            if (::controller.isInitialized) controller.destroy()
            CallEventLogStore.get(context).clear()
        } finally {
            BleCentralKeepAliveState.update(priorBleState)
            HfpAutoConnectStateStore.update(priorHfpState)
            WearSysProxySettingsEnforcer.resetRuntimeTypeKickGuardForTest()
        }
    }

    @Test
    fun autoTurboTracksBothAccessibilitySettingsWithoutChangingThePreference() {
        fun effectiveTurbo(): Boolean = ReflectionHelpers.getField(machine, "autoTurboEnabled")
        fun change(key: String, value: String) {
            if (key == Settings.Secure.ACCESSIBILITY_ENABLED) {
                Settings.Secure.putInt(resolver, key, value.toInt())
            } else {
                Settings.Secure.putString(resolver, key, value)
            }
            resolver.notifyChange(Settings.Secure.getUriFor(key), null)
            advance(0)
        }
        val bridge = ComponentName(controller.get(), BezelAndOutputBridgeService::class.java).flattenToString()
        change(Settings.Secure.ACCESSIBILITY_ENABLED, "0")
        change(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, bridge)
        BleCentralKeepAliveService.setHfpAutoTurboEnabled(context, true)
        advance(0)
        assertFalse(effectiveTurbo())
        assertTrue(ReflectionHelpers.getField<Boolean>(machine, "enabled"))
        change(Settings.Secure.ACCESSIBILITY_ENABLED, "1")
        assertTrue(WearAccessibilityDiagnostics.isBezelBridgeEnabled(controller.get()))
        assertTrue(effectiveTurbo())
        WearSysProxySettingsEnforcer.setSetupSkipped(context, true)
        change(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "other/.Service")
        assertFalse(effectiveTurbo())
        assertEquals(0, Settings.Global.getInt(resolver, WearSysProxySettingsEnforcer.KEY_SETUP_SKIPPED))
        assertTrue(BleCentralKeepAliveService.isHfpAutoTurboEnabled(context))
        change(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, bridge)
        assertTrue(effectiveTurbo())
        change(Settings.Secure.ACCESSIBILITY_ENABLED, "0")
        assertFalse(effectiveTurbo())
        BleCentralKeepAliveService.setHfpAutoTurboEnabled(context, false)
        change(Settings.Secure.ACCESSIBILITY_ENABLED, "1")
        assertFalse(effectiveTurbo())
    }

    @Test
    fun profileDisconnectClearsOnlyThatDevicesCallAndAudioAndForgetsItsCallId() {
        call(phone, id = 1, state = CALL_ACTIVE)
        coordinator.onHfpClientProfileEvent(
            deviceIntent(ACTION_HFP_AUDIO_STATE, phone)
                .putExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_CONNECTED)
        )
        call(otherPhone, id = 2, state = CALL_ACTIVE)
        assertTrue(isCallOrAudioActive())

        coordinator.onHfpClientProfileEvent(
            deviceIntent(ACTION_HFP_PROFILE_STATE, phone)
                .putExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
        )
        assertTrue(isCallOrAudioActive())
        call(otherPhone, id = 2, state = CALL_TERMINATED)
        assertFalse(isCallOrAudioActive())

        BleCentralKeepAliveService.notifyWatchDialClicked(context.packageName)
        call(phone, id = 1, state = CALL_DIALING, number = "5550101")
        advance(0L)

        assertEquals(listOf("5550101"), recordedNumbers())
    }

    @Test
    fun outgoingCallAfterWatchDialClickIsRecordedAndTerminationClearsCallState() {
        assertFalse(isCallOrAudioActive())
        BleCentralKeepAliveService.notifyWatchDialClicked(context.packageName, "5550102")
        call(phone, id = 3, state = CALL_DIALING)
        assertTrue(isCallOrAudioActive())
        advance(0L)
        assertEquals(listOf("5550102"), recordedNumbers())

        call(phone, id = 3, state = CALL_ACTIVE, number = "5550102")
        call(phone, id = 3, state = CALL_TERMINATED)
        advance(0L)

        assertFalse(isCallOrAudioActive())
        assertEquals(listOf("5550102"), recordedNumbers())
    }

    @Test
    fun aclEventsIgnoreLeTransportAndForwardClassicTransport() {
        // The profile resolves this address asynchronously in production.
        ReflectionHelpers.setField(machine, "classicMac", phone.address)
        acl(BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.TRANSPORT_LE)
        assertFalse(isClassicAclConnected())
        acl(BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.TRANSPORT_BREDR)
        assertTrue(isClassicAclConnected())

        acl(BluetoothDevice.ACTION_ACL_DISCONNECTED, BluetoothDevice.TRANSPORT_LE)
        assertTrue(isClassicAclConnected())
        acl(BluetoothDevice.ACTION_ACL_DISCONNECTED, BluetoothDevice.TRANSPORT_BREDR)
        assertFalse(isClassicAclConnected())
    }

    @Test
    fun bondedEventResetsBackoffAndUnbondedEventClosesTheCompanionProfile() {
        ReflectionHelpers.setField(machine, "classicMac", phone.address)
        ReflectionHelpers.setField(machine, "failures", 2)
        bond(BluetoothDevice.BOND_BONDED)
        assertEquals(0, ReflectionHelpers.getField<Int>(machine, "failures"))

        bond(BluetoothDevice.BOND_NONE)
        assertEquals(HfpAutoConnectState.NO_CLASSIC_BOND, machine.snapshot.state)
        assertEquals(HfpAutoConnectState.NO_CLASSIC_BOND, HfpAutoConnectStateStore.snapshot.value.state)
    }

    @Test
    fun stopClearsSetupSkippedAndStopsHfp() {
        assertTrue(WearSysProxySettingsEnforcer.setSetupSkipped(context, true))
        assertEquals(1, Settings.Global.getInt(resolver, WearSysProxySettingsEnforcer.KEY_SETUP_SKIPPED))

        coordinator.stopAndClearSetupSkipped()

        assertEquals(0, Settings.Global.getInt(resolver, WearSysProxySettingsEnforcer.KEY_SETUP_SKIPPED))
        assertEquals(HfpAutoConnectState.IDLE, machine.snapshot.state)
        coordinator.onBleConnected()
        assertEquals(HfpAutoConnectState.IDLE, machine.snapshot.state)
    }

    private fun isCallOrAudioActive(): Boolean = ReflectionHelpers.getField(machine, "hfpCallOrAudioActive")

    private fun isClassicAclConnected(): Boolean = ReflectionHelpers.getField(machine, "classicAclConnected")

    private fun recordedNumbers() = CallEventLogStore.get(context).state.value.watchOriginatedCalls.map { it.number }

    private fun call(device: BluetoothDevice, id: Int, state: Int, number: String? = null) {
        coordinator.onHfpClientProfileEvent(
            deviceIntent(ACTION_HFP_CALL_CHANGED, device).putExtra(EXTRA_HFP_CALL, TestCall(id, state, number))
        )
    }

    private fun acl(action: String, transport: Int) {
        coordinator.onHfpBluetoothDeviceEvent(
            deviceIntent(action, phone).putExtra(BluetoothDevice.EXTRA_TRANSPORT, transport)
        )
    }

    private fun bond(state: Int) {
        coordinator.onHfpBluetoothDeviceEvent(
            deviceIntent(BluetoothDevice.ACTION_BOND_STATE_CHANGED, phone)
                .putExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_LE)
                .putExtra(BluetoothDevice.EXTRA_BOND_STATE, state)
        )
    }

    private fun deviceIntent(action: String, device: BluetoothDevice) =
        Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, device)

    data class TestCall(val id: Int, val state: Int, val number: String?) : Parcelable {
        fun isOutgoing() = true

        override fun describeContents() = 0

        override fun writeToParcel(parcel: Parcel, flags: Int) {
            parcel.writeInt(id)
            parcel.writeInt(state)
            parcel.writeString(number)
        }

        companion object {
            @JvmField
            val CREATOR = object : Parcelable.Creator<TestCall> {
                override fun createFromParcel(parcel: Parcel) =
                    TestCall(parcel.readInt(), parcel.readInt(), parcel.readString())

                override fun newArray(size: Int): Array<TestCall?> = arrayOfNulls(size)
            }
        }
    }

    private companion object {
        const val CALL_ACTIVE = 0
        const val CALL_DIALING = 2
        const val CALL_TERMINATED = 7
    }
}
