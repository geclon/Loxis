package com.gw7.netbridge.hfp

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class HfpProfileReflectionAdapterTest {
    private val originalManufacturer = Build.MANUFACTURER
    private lateinit var adapter: BluetoothAdapter

    @Before
    fun setUp() {
        ShadowBuild.setManufacturer("Google")
        val manager = RuntimeEnvironment.getApplication().getSystemService(BluetoothManager::class.java)
        adapter = checkNotNull(manager?.adapter)
    }

    @After
    fun restoreManufacturer() {
        ShadowBuild.setManufacturer(originalManufacturer)
    }

    @Test
    fun connectOnlyProxyFallsBackToProfileConnectionState() {
        val proxy = ConnectOnlyProxy { device ->
            assertEquals(PHONE_ADDRESS, device.address)
            BluetoothProfile.STATE_CONNECTING
        }
        val session = HfpProfileReflectionAdapter.BoundProxy(adapter, proxy)
        assertEquals(BluetoothProfile.STATE_CONNECTING, session.connectionState(PHONE_ADDRESS))
        assertFalse(session.probe(PHONE_ADDRESS))
        assertTrue(session.connect(PHONE_ADDRESS))
    }

    @Test
    fun privilegedProfileStateFallsBackToConnectedDevicesAndAdapterProfileState() {
        val proxy = ConnectOnlyProxy { throw SecurityException("Requires BLUETOOTH_PRIVILEGED") }
        val session = HfpProfileReflectionAdapter.BoundProxy(adapter, proxy)
        val phone = adapter.getRemoteDevice(PHONE_ADDRESS)
        val otherPhone = adapter.getRemoteDevice("02:00:00:00:00:02")

        shadowOf(adapter).setProfileConnectionState(HEADSET_CLIENT_PROFILE, BluetoothProfile.STATE_CONNECTED)
        proxy.connected = listOf(otherPhone)
        assertFalse(session.probe(PHONE_ADDRESS))
        proxy.connected = listOf(phone)
        assertTrue(session.probe(PHONE_ADDRESS))
        proxy.connected = emptyList()
        shadowOf(adapter).setProfileConnectionState(HEADSET_CLIENT_PROFILE, BluetoothProfile.STATE_CONNECTING)
        assertEquals(BluetoothProfile.STATE_CONNECTING, session.connectionState(PHONE_ADDRESS))
    }

    @Test
    fun deniedSamsungCommandsFallBackWithoutBlockingConnect() {
        ShadowBuild.setManufacturer("Samsung")
        val proxy = DeniedCommandsProxy()
        val session = HfpProfileReflectionAdapter.BoundProxy(adapter, proxy)
        assertTrue(session.probe(PHONE_ADDRESS))
        assertTrue(session.probe(PHONE_ADDRESS))
        assertEquals(1, proxy.clccAttempts)
        assertEquals(1, proxy.vendorAttempts)
        assertTrue(session.connect(PHONE_ADDRESS))
    }

    open class ConnectOnlyProxy(private val state: (BluetoothDevice) -> Int) : BluetoothProfile {
        var connected: List<BluetoothDevice> = emptyList()

        override fun getConnectedDevices(): List<BluetoothDevice> = connected
        override fun getDevicesMatchingConnectionStates(states: IntArray): List<BluetoothDevice> = emptyList()
        override fun getConnectionState(device: BluetoothDevice): Int = state(device)

        fun connect(device: BluetoothDevice): Boolean = device.address == PHONE_ADDRESS
    }

    class DeniedCommandsProxy : ConnectOnlyProxy({ BluetoothProfile.STATE_CONNECTED }) {
        var clccAttempts = 0
            private set
        var vendorAttempts = 0
            private set

        @Suppress("UNUSED_PARAMETER")
        fun sendAtClccCommand(device: BluetoothDevice): Boolean {
            clccAttempts++
            throw SecurityException("CLCC denied")
        }

        @Suppress("UNUSED_PARAMETER")
        fun sendVendorAtCommand(device: BluetoothDevice, vendorId: Int, command: String): Boolean {
            vendorAttempts++
            throw SecurityException("Vendor command denied")
        }
    }

    private companion object {
        const val HEADSET_CLIENT_PROFILE = 16
        const val PHONE_ADDRESS = "02:00:00:00:00:01"
    }
}
