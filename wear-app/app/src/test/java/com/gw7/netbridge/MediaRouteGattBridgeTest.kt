package com.gw7.netbridge

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.os.Handler
import android.os.Looper
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CCCD_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_SERVICE_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MEDIA_ROUTE_STATE_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TARGET_MTU_BYTES
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.ams.AmsMediaSessionBridge
import com.gw7.netbridge.ams.AmsPlaybackState
import com.gw7.netbridge.ams.AmsTrackState
import com.gw7.netbridge.ams.LivePhoneBridgeRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MediaRouteGattBridgeTest {
    private val service = BluetoothGattService(KEEPALIVE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    private val state = service.characteristic(
        MEDIA_ROUTE_STATE_CHAR_UUID,
        BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        CCCD_UUID
    )
    private val cccd = checkNotNull(state.getDescriptor(CCCD_UUID))
    private val gatt = ShadowBluetoothGatt.newInstance(FeatureGattTestDevice(service).device)
    private val recording = Shadow.extract<RecordingFeatureGatt>(gatt)
    private val handler = Handler(Looper.getMainLooper())
    private val gattOperations = mutableListOf<String>()
    private var mtu = 23
    private var canStart = true
    private var finished = 0
    private var resumed = 0
    private val bridge = MediaRouteGattBridge(
        mainHandler = handler,
        isDestroyed = { false },
        getActiveGatt = { gatt },
        getNegotiatedMtu = { mtu },
        canStartGattOp = { canStart },
        onOpFinishedOrCleared = { finished++ },
        resumeDeferredProbe = { resumed++ }
    )

    init {
        recording.reportMtu = false
        recording.attributeReadValue = byteArrayOf()
        recording.allowCharacteristicNotification(state)
        // Record the GATT calls and deliver their completions explicitly after pump() returns.
        recording.gattCallback = object : BluetoothGattCallback() {
            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                assertEquals(cccd, descriptor)
                gattOperations.add("CCCD")
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                assertEquals(state, characteristic)
                gattOperations.add("READ")
            }
        }
    }

    @After
    fun closeLink() {
        bridge.clear()
        gatt.close()
    }

    @Test
    fun negotiatedMtuOf247StartsWithCccd() {
        mtu = 247
        prepare()

        assertTrue(recording.mtuRequests.isEmpty())
        assertEquals(listOf("CCCD"), gattOperations)
        assertTrue(bridge.isBusy)
    }

    @Test
    fun smallMtuRunsMtuThenCccdThenRead() {
        prepare()
        assertEquals(listOf(TARGET_MTU_BYTES), recording.mtuRequests)
        assertTrue(gattOperations.isEmpty())

        bridge.onMtuChanged(gatt)
        advance(0L)
        assertEquals(listOf("CCCD"), gattOperations)
        finishCccd()
        assertEquals(listOf("CCCD", "READ"), gattOperations)

        assertTrue(bridge.onCharacteristicRead(gatt, state, byteArrayOf(), BluetoothGatt.GATT_SUCCESS))
        advance(0L)
        assertTrue(bridge.hasLink)
        assertFalse(bridge.isBusy)
        assertEquals(3, finished)
        assertEquals(3, resumed)
    }

    @Test
    fun waitsForGattToBecomeAvailableBeforePumping() {
        canStart = false
        prepare()
        assertTrue(bridge.hasLink)
        assertFalse(bridge.isBusy)
        assertTrue(recording.mtuRequests.isEmpty())
        assertTrue(gattOperations.isEmpty())

        canStart = true
        bridge.schedulePump()
        advance(0L)

        assertEquals(listOf(TARGET_MTU_BYTES), recording.mtuRequests)
        assertTrue(bridge.isBusy)
    }

    @Test
    fun mtuTimeoutAdvancesToCccdAndCccdTimeoutClearsTheLink() {
        prepare()
        advance(OP_TIMEOUT_MS - 1L)
        assertTrue(gattOperations.isEmpty())
        advance(1L)
        assertTrue(bridge.hasLink)
        assertTrue(bridge.isBusy)
        assertEquals(listOf("CCCD"), gattOperations)

        advance(OP_TIMEOUT_MS)

        assertFalse(bridge.hasLink)
        assertFalse(bridge.isBusy)
        assertEquals(listOf("CCCD"), gattOperations)
        assertEquals(2, finished)
        assertEquals(2, resumed)
    }

    @Test
    fun readTimeoutClearsTheLink() {
        mtu = 247
        prepare()
        finishCccd()
        assertEquals(listOf("CCCD", "READ"), gattOperations)

        advance(OP_TIMEOUT_MS)

        assertFalse(bridge.hasLink)
        assertFalse(bridge.isBusy)
        assertEquals(2, finished)
        assertEquals(2, resumed)
    }

    @Test
    fun readAndNotificationReportCompanionVolume() {
        val mediaOwner = AmsMediaSessionBridge(RuntimeEnvironment.getApplication()) {}
        try {
            mediaOwner.update(AmsTrackState(playbackState = AmsPlaybackState.PLAYING), fetchCoverArt = false)
            mtu = 247
            prepare()
            finishCccd()
            assertEquals(8, LivePhoneBridgeRegistry.observeState.value.volumeStep)

            val read = """{"vol":0.75}""".encodeToByteArray()
            assertTrue(bridge.onCharacteristicRead(gatt, state, read, BluetoothGatt.GATT_SUCCESS))
            advance(0L)
            assertEquals(12, LivePhoneBridgeRegistry.observeState.value.volumeStep)

            assertTrue(bridge.onCharacteristicChanged(state, """{"vol":0.25}""".encodeToByteArray()))
            advance(0L)
            assertEquals(4, LivePhoneBridgeRegistry.observeState.value.volumeStep)
        } finally {
            mediaOwner.release()
        }
    }

    @Test
    fun clearRemovesLinkAndPendingPumpAndTimeout() {
        prepare()
        assertTrue(bridge.isBusy)
        bridge.schedulePump()
        val pump = ReflectionHelpers.getField<Runnable>(bridge, "routePump")
        val timeout = ReflectionHelpers.getField<Runnable>(bridge, "routeTimeout")
        assertTrue(handler.hasCallbacks(pump))
        assertTrue(handler.hasCallbacks(timeout))

        bridge.clear()

        assertFalse(bridge.hasLink)
        assertFalse(bridge.isBusy)
        assertFalse(handler.hasCallbacks(pump))
        assertFalse(handler.hasCallbacks(timeout))
        assertEquals(1, finished)
        advance(OP_TIMEOUT_MS)
        assertEquals(1, finished)
        assertEquals(0, resumed)
        assertTrue(gattOperations.isEmpty())
    }

    private fun prepare() {
        bridge.prepare(gatt, service)
        advance(0L)
    }

    private fun finishCccd() {
        assertTrue(bridge.onDescriptorWrite(gatt, cccd))
        advance(0L)
    }

    private companion object {
        const val OP_TIMEOUT_MS = 1_500L
    }
}
