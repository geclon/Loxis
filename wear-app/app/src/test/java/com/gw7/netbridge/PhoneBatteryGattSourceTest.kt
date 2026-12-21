package com.gw7.netbridge

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.os.Handler
import android.os.Looper
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CCCD_UUID
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.feature.PhoneBatteryLevels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PhoneBatteryGattSourceTest {
    @Test
    fun readsOnceAndFollowsValidSinglePercentNotifications() = Fixture().run {
        start()
        assertEquals(listOf("subscribe"), operations)
        subscribe()
        assertEquals(listOf("subscribe", "read"), operations)

        read(51)
        notify(52)
        notify(53)
        notify(53)
        notify(101)
        notify(-1)
        notify(54, 55)
        notify()
        notify(0)
        notify(100)
        advance(30_000L)

        assertEquals(listOf(51, 52, 53, 0, 100), levels)
        assertEquals(listOf("subscribe", "read"), operations)
        assertEquals(2, finished)
        assertFalse(source.isBusy)
    }

    @Test
    fun ignoresReadWhenNotificationAlreadySuppliedNewerLevel() = Fixture().run {
        start()
        subscribe()

        notify(41)
        read(40)

        assertEquals(listOf(41), levels)
    }

    @Test
    fun readsDirectlyForReadOnlyBatteryService() =
        Fixture(properties = BluetoothGattCharacteristic.PROPERTY_READ).run {
            start()
            assertEquals(listOf("read"), operations)
            read(67)
            assertEquals(listOf(67), levels)
        }

    @Test
    fun neverStartsGattOperationsOnUnbondedPhoneAndPreparesWhenBonded() = Fixture().run {
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        start()
        assertTrue(operations.isEmpty())
        assertTrue(levels.isEmpty())

        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        source.onBondStateChanged(device)
        advance(0L)
        assertEquals(listOf("subscribe"), operations)
    }

    @Test
    fun waitsForSharedGattAndFallsBackToReadAfterSubscriptionTimeoutCooldown() = Fixture().run {
        canStart = false
        start()
        assertTrue(operations.isEmpty())
        assertFalse(source.isBusy)

        canStart = true
        advance(500L)
        assertEquals(listOf("subscribe"), operations)
        assertTrue(source.isBusy)
        advance(1_500L)
        assertFalse(source.isBusy)
        assertEquals(1, finished)
        assertFalse(source.onDescriptorWrite(gatt, cccd, BluetoothGatt.GATT_SUCCESS))
        notify(20)
        assertTrue(levels.isEmpty())

        // During cooldown no immediate read starts, then after 15s cooldown refresh reads 1%.
        assertEquals(listOf("subscribe"), operations)
        nowMs += 15_000L
        source.requestRefresh()
        advance(0L)
        assertEquals(listOf("subscribe", "read"), operations)
        read(88)
        assertEquals(listOf(88), levels)
    }

    @Test
    fun readTimeoutKeepsConfirmedNotificationsWorking() = Fixture().run {
        start()
        subscribe()

        advance(1_500L)
        assertFalse(source.isBusy)
        assertEquals(2, finished)
        assertFalse(source.onCharacteristicRead(gatt, characteristic, byteArrayOf(85), BluetoothGatt.GATT_SUCCESS))

        notify(84)
        assertEquals(listOf(84), levels)
        assertEquals(listOf("subscribe", "read"), operations)
    }

    @Test
    fun failedSubscriptionFallsBackToDirectReads() = Fixture().run {
        start()
        subscribe(BluetoothGatt.GATT_FAILURE)
        assertEquals(listOf("subscribe", "read"), operations)
        read(92)
        assertEquals(listOf(92), levels)
        notify(91)
        assertEquals(listOf(92), levels)
        assertFalse(source.isBusy)
    }

    @Test
    fun retriesTransientReadFailureAndCancelsPeriodicRefreshOnScreenOff() = Fixture().run {
        start()
        subscribe()
        assertTrue(source.onCharacteristicRead(gatt, characteristic, byteArrayOf(), BluetoothGatt.GATT_FAILURE))
        advance(1_500L)
        assertEquals(listOf("subscribe", "read", "read"), operations)

        read(71)
        assertEquals(listOf(71), levels)
        advance(60_000L)
        assertEquals(listOf("subscribe", "read", "read", "read"), operations)
        read(70)
        assertEquals(listOf(71, 70), levels)

        source.onScreenOff()
        advance(120_000L)
        assertEquals(listOf("subscribe", "read", "read", "read"), operations)
    }

    @Test
    fun rediscoveryInvalidatesLevelAndDrainsObsoleteRead() = Fixture().run {
        start()
        subscribe()
        notify(62)
        source.invalidate()

        assertTrue(source.isBusy)
        assertEquals(listOf(62, null), levels)

        read(63)
        assertFalse(source.isBusy)
        assertFalse(source.onCharacteristicChanged(gatt, characteristic, byteArrayOf(64)))
        assertEquals(listOf(62, null), levels)
    }

    @Test
    fun bondLossClearsLevelAndTeardownAllowsNewSetup() = Fixture().run {
        start()
        subscribe()
        read(65)
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        source.onBondStateChanged(device)
        assertEquals(listOf(65, null), levels)

        source.clear()
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        start()
        subscribe()
        read(66)
        assertEquals(listOf(65, null, 66), levels)
    }

    @Test
    fun requestRefreshReadsExactOnePercentStepsAfterInitialSetup() = Fixture().run {
        start()
        subscribe()
        read(73)
        assertEquals(listOf(73), levels)

        source.requestRefresh()
        advance(0L)
        assertEquals(listOf("subscribe", "read", "read"), operations)
        read(72)
        assertEquals(listOf(73, 72), levels)
    }

    @Test
    fun requestRefreshLazilyPreparesAndClearsStaleGattFallback() {
        Fixture().run {
            source.requestRefresh()
            advance(0L)
            assertEquals(listOf("subscribe"), operations)
        }
        var now = 1_000L
        val levels = PhoneBatteryLevels(clockMs = { now }, staleGattMs = 90_000L)
        levels.fromGatt(86)
        levels.fromCompanion(85, charging = true)
        assertEquals(86, levels.value.value)
        assertTrue(levels.isCharging.value)

        now += 95_000L
        levels.fromCompanion(75, charging = false)
        assertEquals(75, levels.value.value)
        assertFalse(levels.isCharging.value)
    }

    @Test
    fun readOnlyFallbackRefreshesInBackgroundUntilTeardown() =
        Fixture(BluetoothGattCharacteristic.PROPERTY_READ).run {
            start()
            read(21)
            interactive = false
            source.onScreenOff()
            advance(179_999L)
            assertEquals(listOf("read"), operations)
            advance(1L)
            assertEquals(listOf("read", "read"), operations)
            read(20)
            assertEquals(listOf(21, 20), levels)
            source.clear()
            advance(180_000L)
            assertEquals(2, operations.size)
        }

    @Test
    fun repeatedTimeoutsBackOffThenRecoverWithoutReconnecting() =
        Fixture(BluetoothGattCharacteristic.PROPERTY_READ).run {
            start()
            repeat(3) {
                advance(1_500L)
                nowMs += 60_000L
                advance(60_000L)
            }
            assertEquals(3, operations.size)
            nowMs += 120_000L
            advance(120_000L)
            assertEquals(4, operations.size)
            read(99)
            assertEquals(listOf(99), levels)
        }

    @Test
    fun unchangedReadRestoresExactLevelAfterStaleFallback() = Fixture().run {
        start()
        subscribe()
        read(85)
        val merged = PhoneBatteryLevels(clockMs = { nowMs })
        merged.fromGatt(levels.single())
        nowMs += 100_000L
        merged.fromCompanion(75)
        assertEquals(75, merged.value.value)
        source.requestRefresh()
        advance(0L)
        read(85)
        assertEquals(2, levels.size)
        merged.fromGatt(levels.last())
        assertEquals(85, merged.value.value)
    }

    private class Fixture(
        properties: Int = BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY
    ) {
        private val service = BluetoothGattService(PhoneBatteryGattSource.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val characteristic = service.characteristic(PhoneBatteryGattSource.LEVEL, properties, CCCD_UUID)
        val cccd = checkNotNull(characteristic.getDescriptor(CCCD_UUID))
        val device = FeatureGattTestDevice(service).device
        val gatt = ShadowBluetoothGatt.newInstance(device)
        private val recording = Shadow.extract<RecordingFeatureGatt>(gatt)
        val operations = mutableListOf<String>()
        val levels = mutableListOf<Int?>()
        var canStart = true
        var interactive = true
        var nowMs = 0L
        var finished = 0
        val source = PhoneBatteryGattSource(
            handler = Handler(Looper.getMainLooper()),
            activeGatt = { gatt },
            canStartGattOp = { canStart },
            updateLevel = { levels += it },
            onOpFinished = { finished++ },
            isInteractive = { interactive },
            clockMs = { nowMs }
        )

        init {
            recording.addDiscoverableService(service)
            recording.allowCharacteristicNotification(characteristic)
            recording.attributeReadValue = byteArrayOf()
            // Record submitted operations, then complete them from the test.
            recording.gattCallback = object : BluetoothGattCallback() {
                override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    assertEquals(cccd, descriptor)
                    operations += "subscribe"
                }

                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int
                ) {
                    assertEquals(this@Fixture.characteristic, characteristic)
                    operations += "read"
                }
            }
            assertTrue(gatt.discoverServices())
        }

        fun start() {
            source.prepare(gatt)
            advance(0L)
        }

        fun subscribe(status: Int = BluetoothGatt.GATT_SUCCESS) {
            assertTrue(source.onDescriptorWrite(gatt, cccd, status))
            advance(0L)
        }

        fun read(level: Byte) {
            assertTrue(source.onCharacteristicRead(gatt, characteristic, byteArrayOf(level), BluetoothGatt.GATT_SUCCESS))
            advance(0L)
        }

        fun notify(vararg value: Byte) {
            assertTrue(source.onCharacteristicChanged(gatt, characteristic, value))
            advance(0L)
        }
    }
}
