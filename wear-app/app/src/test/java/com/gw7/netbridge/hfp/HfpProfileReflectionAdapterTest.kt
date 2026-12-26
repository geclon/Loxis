package com.gw7.netbridge.hfp

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class HfpProfileReflectionAdapterTest {
    @Test
    fun stockProfileReadsConnectionStateWithoutVendorCommands() {
        val originalManufacturer = Build.MANUFACTURER
        ShadowBuild.setManufacturer("Mobvoi")
        try {
            val manager = RuntimeEnvironment.getApplication().getSystemService(BluetoothManager::class.java)
            val adapter = checkNotNull(manager?.adapter)
            val address = "02:00:00:00:00:01"
            var state = BluetoothProfile.STATE_CONNECTING
            val proxy = object : BluetoothProfile {
                override fun getConnectedDevices(): List<BluetoothDevice> = emptyList()
                override fun getDevicesMatchingConnectionStates(states: IntArray): List<BluetoothDevice> = emptyList()
                override fun getConnectionState(device: BluetoothDevice): Int {
                    assertEquals(address, device.address)
                    return state
                }
            }
            val session = HfpProfileReflectionAdapter.BoundProxy(adapter, proxy)
            assertEquals(BluetoothProfile.STATE_CONNECTING, session.connectionState(address))
            assertFalse(session.probe(address))
            state = BluetoothProfile.STATE_CONNECTED
            assertTrue(session.probe(address))
        } finally {
            ShadowBuild.setManufacturer(originalManufacturer)
        }
    }
}
