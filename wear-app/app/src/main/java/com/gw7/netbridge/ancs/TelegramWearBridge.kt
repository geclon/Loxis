package com.gw7.netbridge.ancs

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.map.PbapContactStore

internal object TelegramWearBridge {
    const val PACKAGE = "org.telegram.messenger"
    const val IOS_BUNDLE = "ph.telegra.Telegraph"
    const val ACTION_WAKE = "com.gw7.netbridge.ACTION_WAKE_TELEGRAM"
    const val MAX_EVENTS = 50

    private data class Event(val ancsUid: Long, val title: String, val message: String, val timestamp: Long)
    private val events = LinkedHashMap<Long, Event>()

    @Suppress("DEPRECATION")
    fun suppressIfInstalled(context: Context, ancsUid: Long, title: String, message: String): Boolean {
        if (!hasValidatedInternet(context) ||
            runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isFailure) {
            remove(ancsUid)
            return false
        }
        synchronized(events) {
            events.remove(ancsUid)
            events[ancsUid] = Event(ancsUid, normalize(title), normalize(message), SystemClock.elapsedRealtime())
            if (events.size > MAX_EVENTS) events.remove(events.keys.first())
        }
        val sent = runCatching {
            val receiver = ComponentName(PACKAGE, "$PACKAGE.wear.notifications.BootReceiver")
            context.sendBroadcast(Intent(ACTION_WAKE).setComponent(receiver))
        }.onFailure { Log.w("TelegramWearBridge", "Could not send Telegram wakeup", it) }.isSuccess
        if (!sent) {
            remove(ancsUid)
            return false
        }
        BleCentralKeepAliveService.wakeForTelegram()
        return true
    }

    private fun hasValidatedInternet(context: Context): Boolean = runCatching {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val network = connectivity.activeNetwork ?: return@runCatching false
        val capabilities = connectivity.getNetworkCapabilities(network)
        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    fun remove(uid: Long) {
        synchronized(events) { events.remove(uid) }
    }

    fun clear() {
        synchronized(events) { events.clear() }
    }

    fun takeDismissed(titles: List<String>, texts: List<String>, all: Boolean): List<Long> = synchronized(events) {
        val titleKeys = titles.map(::normalize).filter(String::isNotEmpty)
        val textKeys = texts.map(::normalize).filter(String::isNotEmpty)
        val titleMatches = events.values.filter { it.title.isNotEmpty() && it.title in titleKeys }
        val candidates = if (titleMatches.isEmpty()) events.values else titleMatches
        val textMatches = candidates.filter { event ->
            event.message.isNotEmpty() && textKeys.any { it == event.message || it.endsWith(": ${event.message}") }
        }
        val dismissed = if (all) events.values else textMatches.ifEmpty { titleMatches }
        dismissed.sortedByDescending { it.timestamp }.map { it.ancsUid }.also { uids -> uids.forEach(events::remove) }
    }

    private fun normalize(value: String) = PbapContactStore.normalizeName(value)
}
