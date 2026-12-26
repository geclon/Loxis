package com.gw7.netbridge.map

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.ParcelUuid
import com.gw7.netbridge.CompanionAddressState.Found
import com.gw7.netbridge.CompanionAddressState.Missing
import com.gw7.netbridge.CompanionAddressState.Unreadable
import com.gw7.netbridge.GlobalSettingsStore
import com.gw7.netbridge.WearSysProxySettingsEnforcer
import java.io.Closeable
import java.io.IOException
import java.util.UUID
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
class ClassicIphoneLocatorTest {
    @Test
    @Config(sdk = [30])
    fun obexIgnoresStalePeerAndOtherBondsWhenIphoneHasNoCachedUuids() {
        val stale = device("02:00:00:00:00:01", BluetoothDevice.DEVICE_TYPE_DUAL)
        shadowOf(stale).setBondState(BluetoothDevice.BOND_NONE)
        val headset = device("02:00:00:00:00:02", BluetoothDevice.DEVICE_TYPE_CLASSIC)
        val phone = device("02:00:00:00:00:03", BluetoothDevice.DEVICE_TYPE_DUAL)
        shadowOf(phone).setName("iPhone 15")
        val le = device("02:00:00:00:00:04", BluetoothDevice.DEVICE_TYPE_LE)
        val profile = ClassicIphoneLocator.MAP_MSE
        val android = device("02:00:00:00:00:05", BluetoothDevice.DEVICE_TYPE_DUAL)
        shadowOf(android).setUuids(arrayOf(ParcelUuid(profile)))
        val bonds = setOf(stale, headset, phone, le, android)
        assertEquals(phone, ClassicIphoneLocator.selectObexDevice(bonds, stale, null, profile))
        assertNull(ClassicIphoneLocator.selectObexDevice(bonds, null, stale.address, profile))
        assertNull(ClassicIphoneLocator.selectObexDevice(bonds, le, le.address, profile))
        assertNull(ClassicIphoneLocator.selectObexDevice(setOf(headset), null, null, profile))
    }

    @Test
    fun verifiedHfpPeerCanReplaceAnUnbondedCompanionAddress() {
        val phone = device("02:00:00:00:00:01", BluetoothDevice.DEVICE_TYPE_DUAL)
        assertEquals(phone, ClassicIphoneLocator.findHfp(setOf(phone), phone, Found("02:00:00:00:00:02")))
    }

    @Test
    fun hfpAudioGatewayIdentifiesAClassicOrDualPhoneAmongOtherBonds() {
        val headset = device("02:00:00:00:00:01", BluetoothDevice.DEVICE_TYPE_CLASSIC)
        for (type in listOf(BluetoothDevice.DEVICE_TYPE_CLASSIC, BluetoothDevice.DEVICE_TYPE_DUAL)) {
            val phone = device("02:00:00:00:00:02", type, advertisesHfp = true)
            assertEquals(phone, ClassicIphoneLocator.findHfp(setOf(headset, phone), null, Missing))
        }
    }

    @Test
    fun aPreferredLeOnlyOrUnbondedPhoneCannotBeUsedAsTheHfpTarget() {
        val le = device("02:00:00:00:00:01", BluetoothDevice.DEVICE_TYPE_LE, advertisesHfp = true)
        val unpaired = device("02:00:00:00:00:02", BluetoothDevice.DEVICE_TYPE_DUAL, advertisesHfp = true)
        shadowOf(unpaired).setBondState(BluetoothDevice.BOND_NONE)
        val devices = setOf(le, unpaired)

        assertNull(ClassicIphoneLocator.findHfp(devices, le, Found(le.address)))
        assertNull(ClassicIphoneLocator.findHfp(devices, unpaired, Found(unpaired.address)))
    }

    @Test
    fun anUnknownTypeNeedsCachedClassicProfileEvidence() {
        val phone = device("02:00:00:00:00:01", BluetoothDevice.DEVICE_TYPE_UNKNOWN)
        assertNull(ClassicIphoneLocator.findHfp(setOf(phone), phone, Found(phone.address)))
        shadowOf(phone).setUuids(arrayOf(ParcelUuid.fromString("0000111f-0000-1000-8000-00805f9b34fb")))
        assertEquals(phone, ClassicIphoneLocator.findHfp(setOf(phone), null, Missing))
    }

    @Test
    fun unverifiedGattPeerCannotOverrideTheConfiguredCompanionOrResolveAConflict() {
        val iphone = device("02:00:00:00:00:01", BluetoothDevice.DEVICE_TYPE_DUAL, advertisesHfp = true)
        val secondPhone = device("02:00:00:00:00:02", BluetoothDevice.DEVICE_TYPE_DUAL, advertisesHfp = true)

        assertEquals(
            iphone,
            ClassicIphoneLocator.findHfp(setOf(secondPhone, iphone), null, Found(iphone.address), secondPhone)
        )
        assertNull(ClassicIphoneLocator.findHfp(setOf(secondPhone), null, Found(iphone.address), secondPhone))
        assertNull(
            ClassicIphoneLocator.findHfp(setOf(secondPhone, iphone), null, Found("02:00:00:00:00:03"), secondPhone)
        )
        assertNull(ClassicIphoneLocator.findHfp(setOf(secondPhone, iphone), null, Missing, secondPhone))
    }

    @Test
    fun unreadableCompanionSettingPreventsFallbackToTheOnlyBondedGateway() {
        val store = object : GlobalSettingsStore {
            override fun getString(key: String): String? = throw SecurityException("Settings access denied")
            override fun putInt(key: String, value: Int): Boolean = error("Unexpected write")
            override fun putLong(key: String, value: Long): Boolean = error("Unexpected write")
        }
        val secondPhone = device("02:00:00:00:00:02", BluetoothDevice.DEVICE_TYPE_DUAL, advertisesHfp = true)

        val companionAddress = WearSysProxySettingsEnforcer.readCompanionAddressState(store)
        assertEquals(Unreadable, companionAddress)
        assertNull(WearSysProxySettingsEnforcer.readCompanionAddressRaw(store))
        assertNull(ClassicIphoneLocator.findHfp(setOf(secondPhone), null, companionAddress, secondPhone))
    }

    @Test
    fun passiveCarKitSdpPublishesPbapPceAndMapMnsIdempotentlyAndClosesOnStop() {
        val opened = mutableListOf<Pair<String, UUID>>()
        var closed = 0
        var failMap = true
        val registrar = ClassicIphoneLocator.PassiveSdpRegistrar()

        registrar.start { name, uuid ->
            opened += name to uuid
            if (uuid == ClassicIphoneLocator.MAP_MNS && failMap) {
                throw IOException("SDP busy")
            }
            Closeable { closed++ }
        }
        assertEquals(1, registrar.activeCount)
        assertEquals(
            listOf("PBAP PCE" to ClassicIphoneLocator.PBAP_PCE, "MAP MNS" to ClassicIphoneLocator.MAP_MNS),
            opened
        )

        failMap = false
        registrar.start { name, uuid ->
            opened += name to uuid
            Closeable { closed++ }
        }
        assertEquals(2, registrar.activeCount)
        assertEquals(3, opened.size)

        registrar.stop()
        assertEquals(0, registrar.activeCount)
        assertEquals(2, closed)
    }

    private fun device(address: String, type: Int, advertisesHfp: Boolean = false): BluetoothDevice {
        val manager = checkNotNull(RuntimeEnvironment.getApplication().getSystemService(BluetoothManager::class.java))
        return checkNotNull(manager.adapter).getRemoteDevice(address).also { device ->
            shadowOf(device).apply {
                setType(type)
                setBondState(BluetoothDevice.BOND_BONDED)
                if (advertisesHfp) {
                    setUuids(arrayOf(ParcelUuid.fromString("0000111f-0000-1000-8000-00805f9b34fb")))
                }
            }
        }
    }
}
