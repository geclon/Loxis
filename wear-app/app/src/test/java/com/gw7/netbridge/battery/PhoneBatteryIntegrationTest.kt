package com.gw7.netbridge.battery

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class PhoneBatteryIntegrationTest {

    private lateinit var context: Context
    private lateinit var notifications: NotificationManager

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context = app
        notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notifications.cancelAll()
    }

    private fun newAlerts(): IphoneBatteryAlerts = IphoneBatteryAlerts(context)

    private fun active(): List<Notification> = notifications.activeNotifications.map { it.notification }

    private fun allText() = active().single().extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test
    fun defaultThresholdsAreTwentyAndHundred() {
        val limits = newAlerts().limits
        assertEquals(20, limits.low)
        assertEquals(100, limits.high)
    }

    @Test
    fun thresholdsPersistAcrossInstances() {
        val first = newAlerts()
        first.enabled = true
        first.limits = first.limits.copy(low = 35, high = 80)

        val second = newAlerts()
        assertEquals(35, second.limits.low)
        assertEquals(80, second.limits.high)
        assertTrue(second.enabled)

        second.limits = second.limits.copy(low = 5, high = 60)
        val third = newAlerts()
        assertEquals(5, third.limits.low)
        assertEquals(60, third.limits.high)
    }

    @Test
    fun firstReadingAndThresholdEditsPostNoAlert() {
        val alerts = newAlerts()
        alerts.enabled = true

        alerts.accept(3)
        assertEquals(0, notifications.activeNotifications.size)

        alerts.limits = alerts.limits.copy(low = 10, high = 40)
        assertEquals(0, notifications.activeNotifications.size)

        alerts.enabled = false
        assertEquals(0, notifications.activeNotifications.size)
    }

    @Test
    fun editAndReconnectDoNotCauseFalseAlerts() {
        val alerts = newAlerts()
        alerts.accept(50)
        alerts.limits = BatteryLimits(50, 80)
        alerts.accept(49)
        alerts.accept(null)
        alerts.accept(80)
        assertTrue(active().isEmpty())
        alerts.accept(77)
        alerts.accept(80)
        assertTrue(allText().contains("80%"))
    }

    @Test
    fun nullReadingIsIgnored() {
        val alerts = newAlerts()
        alerts.enabled = true
        alerts.accept(null)
        alerts.accept(null)
        assertEquals(0, notifications.activeNotifications.size)
    }

    @Test
    fun lowThresholdIsInclusiveAndReportsLevel() {
        val alerts = newAlerts()
        alerts.enabled = true
        alerts.accept(50)
        assertEquals(0, notifications.activeNotifications.size)

        alerts.accept(21)
        assertEquals(0, notifications.activeNotifications.size)

        alerts.accept(20)
        assertEquals(1, notifications.activeNotifications.size)
        assertTrue(allText().contains("20"))
    }

    @Test
    fun highThresholdIsInclusiveAndReportsLevel() {
        val alerts = newAlerts()
        alerts.enabled = true
        alerts.limits = alerts.limits.copy(low = 20, high = 90)
        alerts.accept(50)
        assertEquals(0, notifications.activeNotifications.size)

        alerts.accept(90)
        assertEquals(1, notifications.activeNotifications.size)
        assertTrue(allText().contains("90"))
    }

    @Test
    fun sameLevelNeverRepeats() {
        val alerts = newAlerts()
        alerts.enabled = true
        alerts.accept(50)
        alerts.accept(20)
        assertEquals(1, notifications.activeNotifications.size)

        notifications.cancelAll()
        alerts.accept(20)
        alerts.accept(20)
        assertTrue(active().isEmpty())
    }

    @Test
    fun alertIsFlaggedLocalOnly() {
        val alerts = newAlerts()
        alerts.enabled = true
        alerts.accept(50)
        alerts.accept(10)

        val notification = active().first()
        assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
    }

    @Test
    fun disablingCancelsOutstandingAlert() {
        val alerts = newAlerts()
        alerts.enabled = true
        alerts.accept(50)
        alerts.accept(10)
        assertEquals(1, notifications.activeNotifications.size)

        alerts.enabled = false
        assertEquals(0, notifications.activeNotifications.size)

        alerts.accept(60)
        alerts.accept(5)
        assertTrue(active().isEmpty())
        assertTrue(!newAlerts().enabled)
    }
}
