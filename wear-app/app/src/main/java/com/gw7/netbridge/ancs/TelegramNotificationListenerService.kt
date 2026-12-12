package com.gw7.netbridge.ancs

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.feature.FeatureSuite

class TelegramNotificationListenerService : NotificationListenerService() {
    private val forwarder by lazy { FeatureSuite.get(this).notifications }

    override fun onListenerConnected() {
        super.onListenerConnected()
        forwarder.registerListener(this, ::cancelNotification)
    }

    override fun onListenerDisconnected() {
        forwarder.unregisterListener(this)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        forwarder.unregisterListener(this)
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn?.packageName == TelegramWearBridge.PACKAGE) BleCentralKeepAliveService.releaseTelegramWakeLock()
        sbn?.let(forwarder::onPosted)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        onNotificationRemoved(sbn, null, UNKNOWN_REASON)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int) {
        sbn?.let { forwarder.onRemoved(it.key) }
        if (sbn?.packageName != TelegramWearBridge.PACKAGE || reason !in dismissalReasons) return
        val notification = sbn.notification
        val extras = notification.extras
        val titles = listOfNotNull(extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString())
        val texts = listOfNotNull(extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
        val all = reason == REASON_CANCEL_ALL || reason == REASON_GROUP_SUMMARY_CANCELED ||
            notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
        val uids = TelegramWearBridge.takeDismissed(titles, texts, all)
        if (uids.isNotEmpty()) {
            val client = AncsClient.get(applicationContext)
            uids.forEach(client::performNegativeAction)
        }
    }

    private companion object {
        const val UNKNOWN_REASON = -1
        val dismissalReasons = setOf(REASON_CANCEL, REASON_CANCEL_ALL, REASON_CLICK, REASON_GROUP_SUMMARY_CANCELED, UNKNOWN_REASON)
    }
}
