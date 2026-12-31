package com.gw7.netbridge

import android.Manifest
import android.bluetooth.BluetoothGattService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.FEATURE_CLIENTS_FALLBACK_DEFER_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.FEATURE_CLIENTS_FALLBACK_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_SERVICE_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_FEATURE_CLIENTS_FALLBACK_DEFERS
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.ams.AmsClient
import com.gw7.netbridge.ams.AmsState
import com.gw7.netbridge.ancs.AncsClient
import com.gw7.netbridge.ancs.AncsState
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class KeepAliveFeatureClientsBridgeTest {
    private val context = RuntimeEnvironment.getApplication()
    private val phone = FeatureGattTestDevice(
        BluetoothGattService(KEEPALIVE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    )
    private val gatt = ShadowBluetoothGatt.newInstance(phone.device)
    private val ancsPrefs = AncsClient.preferences(context)
    private val amsPrefs = AmsClient.preferences(context)
    private lateinit var ancs: AncsClient
    private lateinit var ams: AmsClient
    private lateinit var bridge: KeepAliveFeatureClientsBridge
    private var setupBusy = false
    private var connectedDeviceLookups = 0

    @Before
    fun startBridge() {
        ReflectionHelpers.setStaticField(AncsClient::class.java, "instance", null)
        ReflectionHelpers.setStaticField(AmsClient::class.java, "instance", null)
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        setAncsEnabled(false)
        setAmsEnabled(false)
        ancs = AncsClient.get(context)
        ams = AmsClient.get(context)
        bridge = KeepAliveFeatureClientsBridge(
            context = context,
            mainHandler = Handler(Looper.getMainLooper()),
            isDestroyed = { false },
            getActiveGatt = { gatt },
            getConnectedDevice = {
                connectedDeviceLookups++
                phone.device
            },
            getLinkConnectedAtElapsedMs = SystemClock::elapsedRealtime,
            isInteractive = { false },
            isDeepIdle = { false },
            isDiscoveryPending = { setupBusy },
            canWriteOnGatt = { true },
            operationFinished = {}
        )
        ancs.stop()
        ams.stop()
        bridge.start {}
    }

    @After
    fun closeBridge() {
        bridge.unregisterPreferenceListeners()
        bridge.cancelFallback()
        bridge.closeGatt { bridge.isStartedForGatt = false }
        bridge.cancelContactsScope()
        bridge.unbind()
        bridge.stop()
        gatt.close()
        ancsPrefs.edit().remove(AncsClient.ENABLED_KEY).commit()
        amsPrefs.edit().remove(AmsClient.ENABLED_KEY).commit()
        advance(0L)
        ReflectionHelpers.setStaticField(AncsClient::class.java, "instance", null)
        ReflectionHelpers.setStaticField(AmsClient::class.java, "instance", null)
    }

    @Test
    fun startsOnlyEnabledClientsAndSyncsOncePerLink() {
        setAncsEnabled(true)
        bridge.startIfNeeded(gatt)

        assertTrue(bridge.isStartedForGatt)
        assertEquals(AncsState.CONNECTING, ancs.state.value)
        assertEquals(AmsState.DISABLED, ams.state.value)
        assertEquals(2, connectedDeviceLookups)
        val connectionCount = phone.connections.size

        bridge.startIfNeeded(gatt)

        assertEquals(2, connectedDeviceLookups)
        assertEquals(connectionCount, phone.connections.size)
    }

    @Test
    fun fallbackStartsClientsWhenSetupStaysBusyThroughAllDeferrals() {
        setAmsEnabled(true)
        setupBusy = true
        bridge.scheduleFallback(gatt)

        advance(FEATURE_CLIENTS_FALLBACK_DELAY_MS - 1L)
        assertFalse(bridge.isStartedForGatt)
        advance(1L)
        repeat(MAX_FEATURE_CLIENTS_FALLBACK_DEFERS) {
            assertFalse(bridge.isStartedForGatt)
            assertEquals(0, connectedDeviceLookups)
            advance(FEATURE_CLIENTS_FALLBACK_DEFER_MS)
        }

        assertTrue(bridge.isStartedForGatt)
        assertEquals(AmsState.CONNECTING, ams.state.value)
        assertEquals(AncsState.DISABLED, ancs.state.value)
        assertEquals(2, connectedDeviceLookups)
    }

    @Test
    fun fallbackStartsAtTheNextCheckAfterSetupClears() {
        setAncsEnabled(true)
        setupBusy = true
        bridge.scheduleFallback(gatt)
        advance(FEATURE_CLIENTS_FALLBACK_DELAY_MS)
        assertFalse(bridge.isStartedForGatt)

        setupBusy = false
        advance(FEATURE_CLIENTS_FALLBACK_DEFER_MS - 1L)
        assertFalse(bridge.isStartedForGatt)
        advance(1L)

        assertTrue(bridge.isStartedForGatt)
        assertEquals(AncsState.CONNECTING, ancs.state.value)
    }

    @Test
    fun preferenceChangesSyncOnlyOnAStartedLink() {
        setAncsEnabled(true)
        setAmsEnabled(true)
        advance(0L)

        assertFalse(bridge.isStartedForGatt)
        assertEquals(0, connectedDeviceLookups)
        assertEquals(AncsState.DISABLED, ancs.state.value)
        assertEquals(AmsState.DISABLED, ams.state.value)

        bridge.startIfNeeded(gatt)
        assertEquals(AncsState.CONNECTING, ancs.state.value)
        assertEquals(AmsState.CONNECTING, ams.state.value)

        setAncsEnabled(false)
        advance(0L)
        assertEquals(AncsState.DISABLED, ancs.state.value)
        assertEquals(AmsState.CONNECTING, ams.state.value)

        setAmsEnabled(false)
        advance(0L)
        assertEquals(AmsState.DISABLED, ams.state.value)
        assertEquals(4, connectedDeviceLookups)
    }

    @Test
    fun closeGattClearsDiscoveryAndStopsContactWorkAndBothClients() {
        setAncsEnabled(true)
        setAmsEnabled(true)
        bridge.startIfNeeded(gatt)
        bridge.isDiscoveryDeferred = true
        bridge.requestContactSync(phone.device)
        val contacts = ReflectionHelpers.getField<Job>(bridge, "contactsJob")
        assertTrue(contacts.isActive)
        assertEquals(AncsState.CONNECTING, ancs.state.value)
        assertEquals(AmsState.CONNECTING, ams.state.value)

        bridge.closeGatt { bridge.isStartedForGatt = false }

        assertFalse(bridge.isDiscoveryDeferred)
        assertFalse(bridge.isStartedForGatt)
        assertTrue(contacts.isCancelled)
        assertNull(ancs.currentPhone())
        assertEquals(AncsState.IDLE, ancs.state.value)
        assertEquals(AmsState.IDLE, ams.state.value)
    }

    private fun setAncsEnabled(enabled: Boolean) {
        ancsPrefs.edit().putBoolean(AncsClient.ENABLED_KEY, enabled).commit()
    }

    private fun setAmsEnabled(enabled: Boolean) {
        amsPrefs.edit().putBoolean(AmsClient.ENABLED_KEY, enabled).commit()
    }
}
