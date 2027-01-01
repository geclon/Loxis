package com.gw7.netbridge.ancs

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Process
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.robolectric.shadows.ShadowNetworkCapabilities
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.gw7.netbridge.FeatureGattTestDevice
import com.gw7.netbridge.RecordingFeatureGatt
import com.gw7.netbridge.characteristic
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
class TelegramWearBridgeTest {
    private val app = RuntimeEnvironment.getApplication()
    private val client = AncsClient.get(app)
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
    fun connect() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
        service.characteristic(AncsProtocol.CONTROL_POINT_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE)
        client.start(phone.device)
        phone.finishConnecting()
    }

    @After
    fun stop() = client.stop()

    @Test
    fun installedTelegramSuppressesAncsCardAndSendsExplicitWakeup() {
        installTelegram()
        validatedNetwork(NetworkCapabilities.TRANSPORT_WIFI)
        incoming(42)
        assertTrue(manager.activeNotifications.isEmpty())
        val wake = shadowOf(app).broadcastIntents.single { it.action == TelegramWearBridge.ACTION_WAKE }
        assertEquals(ComponentName(TelegramWearBridge.PACKAGE, "org.telegram.messenger.wear.notifications.BootReceiver"),
            wake.component)
    }

    @Test
    fun missingTelegramUsesOrdinaryAncsCardWithoutWakeup() {
        incoming(42)
        val card = manager.activeNotifications.single { it.tag == "gw7_ancs" }
        assertEquals(AncsNotificationPoster.threadNotificationId(TelegramWearBridge.IOS_BUNDLE, "Alex"), card.id)
        assertEquals("ios_app_ph.telegra.Telegraph", card.notification.group)
        assertFalse(shadowOf(app).broadcastIntents.any { it.action == TelegramWearBridge.ACTION_WAKE })
    }

    @Test
    fun nativeTelegramDismissalNeverWritesAnAncsAction() {
        installTelegram()
        validatedNetwork(NetworkCapabilities.TRANSPORT_BLUETOOTH)
        incoming(42)
        incoming(43, title = "Other chat")
        phone.notify(source, byteArrayOf(2, 0, 0, 0, 43, 0, 0, 0))
        val listener = Robolectric.buildService(TelegramNotificationListenerService::class.java).create().get()
        val notification = Notification.Builder(app, "telegram")
            .setContentTitle("Telegram").setContentText("Alex: See you").build()
        val sbn = StatusBarNotification(TelegramWearBridge.PACKAGE, TelegramWearBridge.PACKAGE, 1, null, 10001, 0,
            /* score = */ 0, notification, Process.myUserHandle(), 0L)
        val before = phone.recording.attempts.size
        listener.onNotificationRemoved(sbn, null, NotificationListenerService.REASON_APP_CANCEL)
        assertEquals(before, phone.recording.attempts.size)
        listener.onNotificationRemoved(sbn)
        FeatureGattTestDevice.advance(0)
        assertEquals(before, phone.recording.attempts.size)
        assertTrue(TelegramWearBridge.takeDismissed(emptyList(), emptyList(), all = true).isEmpty())
        listener.onNotificationRemoved(sbn, null, NotificationListenerService.REASON_CANCEL_ALL)
        FeatureGattTestDevice.advance(500)
        assertEquals(before, phone.recording.attempts.size)
        assertFalse(phone.recording.attempts.any { it.second.firstOrNull() == AncsProtocol.PERFORM_NOTIFICATION_ACTION.toByte() })
    }

    @Test
    fun installedTelegramWithoutInternetFallsBackToAncs() {
        installTelegram()
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        shadowOf(cm).setDefaultNetworkActive(false)
        incoming(42)
        assertEquals(1, manager.activeNotifications.count { it.tag == "gw7_ancs" })
        assertFalse(shadowOf(app).broadcastIntents.any { it.action == TelegramWearBridge.ACTION_WAKE })
    }

    private fun validatedNetwork(transport: Int) {
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        shadowOf(cm).setDefaultNetworkActive(true)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(transport)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(checkNotNull(cm.activeNetwork), caps)
    }

    private fun installTelegram() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = TelegramWearBridge.PACKAGE
            applicationInfo = ApplicationInfo().apply { packageName = TelegramWearBridge.PACKAGE }
        })
    }

    private fun incoming(uid: Byte, title: String = "Alex", message: String = "See you", subtitle: String = "") {
        phone.notify(source, byteArrayOf(0, 0, AncsCategoryId.SOCIAL.id.toByte(), 1, uid, 0, 0, 0))
        phone.notify(data, byteArrayOf(0, uid, 0, 0, 0) +
            attribute(0, TelegramWearBridge.IOS_BUNDLE) + attribute(1, title) + attribute(2, subtitle) + attribute(3, message) + attribute(5, ""))
    }

    private fun attribute(id: Byte, text: String): ByteArray {
        val bytes = text.encodeToByteArray()
        return byteArrayOf(id, bytes.size.toByte(), 0) + bytes
    }
}
