package com.gw7.netbridge

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ProxyPsmSignalTest {
    private val sample = "PSM:".encodeToByteArray() + byteArrayOf(8, 0xc0.toByte(), 1, 16, 15, 24, 100)

    @Test
    fun validatesAllFieldsBeforeEncoding() {
        assertEquals("CMABEA8YZA==", ProxyPsmSignal.settingValue(sample))
        for (length in sample.indices) assertNull(ProxyPsmSignal.settingValue(sample.copyOf(length)))
        for (bad in listOf(
            sample.copyOf().apply { this[0] = 0 },
            sample.copyOf().apply { this[6] = 2 }, // psm 320
            sample.copyOf().apply { this[7] = 8 }, // repeated psm
            sample.copyOf().apply { this[8] = 0 }, // zero ping
            sample.copyOf().apply { this[10] = 0 },
            sample.copyOf(10) + byteArrayOf(-1, -1, -1, -1, 8), // int overflow
            sample + byteArrayOf(24, 1)
        )) assertNull(ProxyPsmSignal.settingValue(bad))
    }

    @Test
    fun acceptsOptionalCanonicalTimestamp() {
        assertEquals("CMABEA8YZCCsAg==", ProxyPsmSignal.settingValue(sample + byteArrayOf(32, -84, 2)))
        assertNull(ProxyPsmSignal.settingValue(sample + byteArrayOf(32, -128, 0)))
        assertNull(ProxyPsmSignal.settingValue(sample + byteArrayOf(32, 10, 32, 11)))
        assertNull(ProxyPsmSignal.settingValue(sample + byteArrayOf(32) + ByteArray(9) { -1 } + byteArrayOf(1)))
    }

    @Test
    fun requiresPermissionAndBondAndOnlyWritesSecureProxySetting() {
        val app = RuntimeEnvironment.getApplication()
        val resolver = app.contentResolver
        val key = "cw_proxy_l2cap_psm"
        val osKey = "paired_device_os_type"
        Settings.Global.putInt(resolver, osKey, 1)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val peer = checkNotNull(app.getSystemService(BluetoothManager::class.java)).adapter
            .getRemoteDevice("AA:BB:CC:DD:EE:FF")
        shadowOf(peer).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        ProxyPsmSignal.receive(app, peer, sample, sdk = 37)
        assertNull(Settings.Secure.getString(resolver, key))
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        ProxyPsmSignal.receive(app, peer, sample, sdk = 35)
        assertNull(Settings.Secure.getString(resolver, key))
        shadowOf(peer).setBondState(BluetoothDevice.BOND_NONE)
        ProxyPsmSignal.receive(app, peer, sample, sdk = 37)
        assertNull(Settings.Secure.getString(resolver, key))
        shadowOf(peer).setBondState(BluetoothDevice.BOND_BONDED)
        ProxyPsmSignal.receive(app, peer, sample, sdk = 36)
        assertEquals("CMABEA8YZA==", Settings.Secure.getString(resolver, key))
        ProxyPsmSignal.receive(app, peer, sample.copyOf().apply { this[10] = 101 }, sdk = 37)
        assertEquals("CMABEA8YZQ==", Settings.Secure.getString(resolver, key))
        assertEquals(1, Settings.Global.getInt(resolver, osKey))
        assertNull(Settings.Global.getString(resolver, key))
    }
}
