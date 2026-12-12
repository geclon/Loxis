package com.gw7.netbridge.feature

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal class FeatureSuite private constructor(context: Context) {
    private var channel: FeatureChannel? = null
    private var connectionObserver: Job? = null

    val find = FindDeviceController(AndroidFindAlert(context), HandlerFeatureScheduler(Handler(Looper.getMainLooper())),
        phoneLink = {
            channelFor(FeatureMask.FIND_PHONE)?.let { link ->
                val session = link.sessionId
                FindPhoneLink { command, window, complete ->
                    link.find(command, DispatchWindow(
                        canStart = { channel === link && session == link.sessionId && window.canStart() },
                        onStarted = window.onStarted
                    ), complete)
                }
            }
        })
    val clipboard = ClipboardController(context, supportsParts = {
        channelFor(FeatureMask.CLIPBOARD_PARTS) != null
    }) { clipboardSender() }
    val quiet = QuietModeController(context, sendSnapshot = { channelFor(FeatureMask.QUIET_MODE)?.quietSnapshot(it) }) {
        channelFor(FeatureMask.QUIET_MODE)?.let { it::quietState }
    }
    val notifications = WatchNotificationForwarder(context, session = {
        channelFor(FeatureMask.NOTIFICATIONS)?.let { WatchNotificationForwarder.Session(it, it.sessionId, it::notification) }
    })

    fun bind(link: FeatureChannel) {
        if (channel === link) return
        channel?.let(::unbind)
        channel = link
        link.onFind(find::incomingFind)
        link.onFindStop(find::stopIncomingFind)
        link.onDismiss(notifications::dismiss)
        link.onClipboardPush(clipboard::receive)
        link.onQuietState(quiet::receive)
        quiet.startObservingDnd()
        connectionObserver = CoroutineScope(Dispatchers.Main.immediate).launch {
            link.connection.collect { state ->
                notifications.refreshSession()
                if (!state.connected) {
                    disconnected()
                } else if (state.agreedFeatures and FeatureMask.QUIET_MODE != 0L) {
                    link.quietSnapshot(quiet.snapshot(source = 0))
                }
            }
        }
    }

    fun unbind(link: FeatureChannel) {
        if (channel !== link) return
        connectionObserver?.cancel()
        connectionObserver = null
        channel = null
        quiet.stopObservingDnd()
        link.onFind(null)
        link.onFindStop(null)
        link.onDismiss(null)
        link.onClipboardPush(null)
        link.onQuietState(null)
        notifications.refreshSession()
        disconnected()
    }

    private fun disconnected() {
        find.stopIncomingFind()
        find.onDisconnected()
        clipboard.onDisconnected()
        quiet.onDisconnected()
    }

    private fun channelFor(mask: Long): FeatureChannel? = channel?.takeIf {
        val connection = it.connection.value
        connection.connected && connection.agreedFeatures and mask != 0L
    }

    private fun clipboardSender(): ((FeatureClipboard, (FeatureStatus) -> Unit) -> Unit)? {
        val link = channelFor(FeatureMask.CLIPBOARD) ?: return null
        val session = link.sessionId
        return { value, complete ->
            link.clipboardPush(value, DispatchWindow({ channel === link && session == link.sessionId }), complete)
        }
    }

    companion object {
        private var instance: FeatureSuite? = null

        @Synchronized
        fun get(context: Context): FeatureSuite = instance ?: FeatureSuite(context.applicationContext).also { instance = it }
    }
}
