package com.gw7.netbridge.ancs

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import com.gw7.netbridge.FeatureGattTestDevice
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.RecordingFeatureGatt
import com.gw7.netbridge.characteristic
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
class AncsClientTest {
    private val app = RuntimeEnvironment.getApplication()
    private val client = AncsClient.createForTest(app)
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private val service = BluetoothGattService(AncsProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    private val phone = FeatureGattTestDevice(service)
    private val source = service.characteristic(
        AncsProtocol.NOTIFICATION_SOURCE_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, AncsProtocol.CCCD_UUID
    )
    private val data = service.characteristic(
        AncsProtocol.DATA_SOURCE_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, AncsProtocol.CCCD_UUID
    )

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
        service.characteristic(AncsProtocol.CONTROL_POINT_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE)
        client.start(phone.device)
        phone.finishConnecting()
        assertEquals(AncsState.SUBSCRIBED, client.state.value)
    }

    @After
    fun stop() = client.stop()

    @Test
    fun invalidNotificationHandleRefreshesOnceThenReconnectsWithFreshServices() {
        phone.disconnect()
        advance(2_000)
        phone.recording.descriptorStatuses.addAll(listOf(BluetoothGatt.GATT_SUCCESS, 1))
        phone.finishConnecting()
        assertEquals(AncsState.ERROR, client.state.value)
        assertEquals(1, phone.recording.refreshCount)
        advance(5_000)
        phone.recording.descriptorStatuses.add(1)
        phone.finishConnecting()
        assertEquals(0, phone.recording.refreshCount)
        advance(15_000)
        phone.finishConnecting()
        assertEquals(AncsState.SUBSCRIBED, client.state.value)
        phone.disconnect()
        advance(2_000)
        phone.recording.descriptorStatuses.add(1)
        phone.finishConnecting()
        assertEquals(1, phone.recording.refreshCount)
    }

    @Test
    fun repeatedDescriptorFailuresRefreshAfterTheSecondFailure() {
        phone.disconnect()
        advance(2_000)
        phone.recording.descriptorStatuses.add(133)
        phone.finishConnecting()
        assertEquals(AncsState.ERROR, client.state.value)
        assertEquals(0, phone.recording.refreshCount)
        advance(5_000)
        phone.recording.descriptorStatuses.addAll(listOf(BluetoothGatt.GATT_SUCCESS, 133))
        phone.finishConnecting()
        assertEquals(AncsState.ERROR, client.state.value)
        assertEquals(1, phone.recording.refreshCount)

        advance(15_000)
        phone.finishConnecting()
        assertEquals(AncsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun retriesBusyControlPointAndPostsWhenAttributesArrive() {
        phone.recording.busyWrites = 2
        add(1)
        assertEquals(1, phone.recording.attempts.size)
        advance(149)
        assertEquals(1, phone.recording.attempts.size)
        advance(1)
        assertEquals(2, phone.recording.attempts.size)
        advance(300)
        assertEquals(3, phone.recording.attempts.size)
        phone.recording.attempts.forEach { (uuid, command) ->
            assertEquals(AncsProtocol.CONTROL_POINT_UUID, uuid)
            assertArrayEquals(buildGetNotificationAttributesCommand(1, requestedAttrIds = listOf(0, 1, 2, 3, 5)), command)
        }
        phone.notify(data, response(1))
        assertEquals(1, client.activeNotificationCount.value)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channelImportance(1))
    }

    @Test
    fun suppressesForwardedWatchNotificationsAndKeepsOtherLiveContainerNotifications() {
        val defaults = listOf(
            // en
            "New notification on Watch",
            "New message on Watch",
            "Call notification on Watch",
            "Alarm went off on Watch",
            "New health notification on Watch",
            // uk
            "Нове сповіщення на Watch",
            "Нове повідомлення на Watch",
            "Сповіщення про дзвінок на Watch",
            "Спрацював будильник на Watch",
            "Нове сповіщення про здоров’я на Watch",
            // de
            "Neue Benachrichtigung auf der Watch",
            "Neue Nachricht auf der Watch",
            "Anrufbenachrichtigung auf der Watch",
            "Wecker auf der Watch ausgelöst",
            "Neue Gesundheitsbenachrichtigung auf der Watch",
            // es
            "Nueva notificación en el Watch",
            "Nuevo mensaje en el Watch",
            "Notificación de llamada en el Watch",
            "Alarma activada en el Watch",
            "Nueva notificación de salud en el Watch",
            // fr
            "Nouvelle notification sur la Watch",
            "Nouveau message sur la Watch",
            "Notification d'appel sur la Watch",
            "Alarme déclenchée sur la Watch",
            "Nouvelle notification Santé sur la Watch",
            // pl
            "Nowe powiadomienie na zegarku",
            "Nowa wiadomość na zegarku",
            "Powiadomienie o połączeniu na zegarku",
            "Alarm włączył się na zegarku",
            "Nowe powiadomienie o zdrowiu na zegarku"
        )
        val echoes = listOf(
            Triple("COM.GW7.NETBRIDGE", "Title", "Message"),
            Triple("COM.LOXIS.APP", "Title", "Message"),
            Triple("test.host", "Title", "Message\u200B\u2060"),
            Triple("test.host", "Title\u200B\u2060", "Message")
        ) + defaults.map { Triple("app.LiveContainer", "Title", it) }
        echoes.forEachIndexed { index, (appId, title, message) ->
            val uid = (index + 1).toByte()
            add(uid)
            phone.notify(data, response(uid, appId, title, message))
            assertEquals(0, client.activeNotificationCount.value)
        }
        assertEquals(echoes.size, phone.recording.attempts.size)

        add(40)
        phone.notify(data, response(40, "app.LiveContainer", "Title", "Unrelated message"))
        assertEquals(1, client.activeNotificationCount.value)
    }

    @Test
    fun postsShortcutsNotificationsWithAndWithoutTitles() {
        val appId = "com.apple.shortcuts"
        val category = AncsCategoryId.OTHER.id
        add(1, categoryId = category)
        phone.notify(data, response(1, appId, "Automation", "Done"))
        assertEquals(1, client.activeNotificationCount.value)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channelImportance(1))

        val name = "Shortcuts".encodeToByteArray()
        phone.notify(data, byteArrayOf(1) + appId.encodeToByteArray() + byteArrayOf(0, 0, name.size.toByte(), 0) + name)
        add(2, categoryId = category)
        phone.notify(data, response(2, appId, "", "Done"))
        assertEquals(2, client.activeNotificationCount.value)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channelImportance(2))
    }

    @Test
    fun retriesPartialResponseOnceAndIgnoresALateResponseForAnotherUid() {
        add(1, AncsEventFlags.PRE_EXISTING)
        add(2)
        phone.notify(data, response(1).copyOf(9))
        advance(3_000)
        assertEquals(2, phone.recording.attempts.size)
        assertArrayEquals(buildGetNotificationAttributesCommand(1), phone.recording.attempts.last().second)
        phone.notify(data, response(1, extended = false))
        assertEquals(1, client.activeNotificationCount.value)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channelImportance(1))
        assertEquals(3, phone.recording.attempts.size)

        phone.notify(data, response(1))
        phone.notify(data, response(2))
        assertEquals(2, client.activeNotificationCount.value)
        assertEquals(3, phone.recording.attempts.size)
    }

    @Test
    fun abandonsAnUnansweredRequestAfterOneResponseRetryAndDrainsQueue() {
        add(1)
        advance(6_000)
        assertEquals(2, phone.recording.attempts.size)
        assertEquals(0, client.activeNotificationCount.value)
        add(2)
        phone.notify(data, response(2))
        assertEquals(1, client.activeNotificationCount.value)
    }

    @Test
    fun aModifiedEventKeepsThePendingNewAlertAndAnUpdateKeepsItsChannel() {
        add(1)
        modify(1)
        phone.notify(data, response(1))
        assertEquals(0, client.activeNotificationCount.value)
        phone.notify(data, response(1))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channelImportance(1))
        modify(1)
        assertEquals(0, client.activeNotificationCount.value) // No stale preview while attributes are being read.
        phone.notify(data, response(1))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channelImportance(1))
        assertEquals(Notification.GROUP_ALERT_SUMMARY,
            manager.activeNotifications.single { it.id == 1 }.notification.groupAlertBehavior)
    }

    @Test
    fun reconnectsAfterErrorAndCapsTheNumberOfConsecutiveAttempts() {
        phone.disconnect()
        assertEquals(AncsState.ERROR, client.state.value)
        listOf(2_000L, 5_000L, 15_000L).forEachIndexed { index, delay ->
            advance(delay - 1)
            assertEquals(index + 1, phone.connections.size)
            advance(1)
            assertEquals(index + 2, phone.connections.size)
            phone.disconnect()
        }
        advance(30_000)
        assertEquals(4, phone.connections.size)
        assertEquals(AncsState.ERROR, client.state.value)
    }

    @Test
    fun startsSameDeviceAgainAfterExhaustingAutomaticRecovery() {
        phone.disconnect()
        for (delay in listOf(2_000L, 5_000L, 15_000L)) {
            advance(delay)
            phone.disconnect()
        }
        assertEquals(AncsState.ERROR, client.state.value)
        assertEquals(4, phone.connections.size)

        client.start(phone.device)
        assertEquals(5, phone.connections.size)
        phone.finishConnecting()
        assertEquals(AncsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun subscribesWhenAncsAppearsOnTheSecondRediscovery() {
        connectWithoutAncs()
        advance(3_000)
        assertEquals(AncsState.UNAVAILABLE, client.state.value)
        makeAncsDiscoverable()

        advance(7_999)
        assertEquals(AncsState.UNAVAILABLE, client.state.value)
        advance(1)
        assertEquals(AncsState.SUBSCRIBED, client.state.value)
        assertEquals(2, phone.connections.size)
    }

    @Test
    fun stopsRediscoveringAfterTwoAttemptsAndStillHandlesServiceChanged() {
        connectWithoutAncs()
        advance(3_000)
        advance(8_000)
        makeAncsDiscoverable()

        advance(30_000)
        assertEquals(AncsState.UNAVAILABLE, client.state.value)
        phone.serviceChanged()
        assertEquals(AncsState.SUBSCRIBED, client.state.value)
        assertEquals(2, phone.connections.size)
    }

    @Test
    fun malformedExtendedReadFallsBackOnceWithoutSendingAnAction() {
        add(7, flags = AncsEventFlags.POSITIVE_ACTION or AncsEventFlags.NEGATIVE_ACTION)
        val commands = phone.recording.attempts
        assertArrayEquals(buildGetNotificationAttributesCommand(7, requestedAttrIds = listOf(0, 1, 2, 3, 5, 6, 7)), commands.last().second)
        val bad = response(7, extended = false) + byteArrayOf(5, 16, 0)
        phone.notify(data, bad)
        assertArrayEquals(buildGetNotificationAttributesCommand(7), commands.last().second)
        phone.notify(data, response(7, extended = false))
        assertEquals(1, client.activeNotificationCount.value)
        assertEquals(2, commands.size)
    }

    @Test
    fun removedWhileExtendedReadIsPendingDoesNotRetryOrPost() {
        add(3)
        phone.notify(source, byteArrayOf(2, 0, 0, 0, 3, 0, 0, 0))
        phone.notify(data, response(3, extended = false) + byteArrayOf(5, 16, 0))
        assertEquals(0, client.activeNotificationCount.value)
        assertEquals(1, phone.recording.attempts.size)
    }

    private fun connectWithoutAncs() {
        phone.disconnect()
        advance(2_000)
        val otherService = BluetoothGattService(UUID.randomUUID(), BluetoothGattService.SERVICE_TYPE_PRIMARY)
        phone.recording.addDiscoverableService(otherService)
        phone.recording.gattCallback.onConnectionStateChange(
            phone.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED
        )
        advance(0)
        assertEquals(AncsState.UNAVAILABLE, client.state.value)
    }

    private fun makeAncsDiscoverable() {
        phone.recording.addDiscoverableService(service)
        service.characteristics.forEach(phone.recording::allowCharacteristicNotification)
    }

    private fun channelImportance(uid: Int): Int {
        val channelId = manager.activeNotifications.single { it.id == uid }.notification.channelId
        return checkNotNull(manager.getNotificationChannel(channelId)).importance
    }

    private fun add(uid: Byte, flags: Int = 0, categoryId: Int = AncsCategoryId.OTHER.id) =
        phone.notify(source, byteArrayOf(0, flags.toByte(), categoryId.toByte(), 1, uid, 0, 0, 0))

    private fun modify(uid: Byte) =
        phone.notify(source, byteArrayOf(1, 0, 0, 1, uid, 0, 0, 0))

    private fun response(uid: Byte, appId: String = "", title: String = "t", message: String = "m", subtitle: String = "", extended: Boolean = true): ByteArray {
        fun attribute(id: Byte, value: String): ByteArray {
            val bytes = value.encodeToByteArray()
            return byteArrayOf(id, bytes.size.toByte(), (bytes.size shr 8).toByte()) + bytes
        }
        return byteArrayOf(0, uid, 0, 0, 0) + attribute(0, appId) + attribute(1, title) + attribute(2, subtitle) + attribute(3, message) +
            (if (extended) attribute(5, "") else byteArrayOf())
    }
}
