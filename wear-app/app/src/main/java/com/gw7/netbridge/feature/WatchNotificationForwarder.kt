package com.gw7.netbridge.feature

import android.app.Notification
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import com.gw7.netbridge.ancs.TelegramWearBridge
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val WATCH_NOTIFICATION_ECHO_MARKER = "\u200B\u2060"

internal class WatchNotificationForwarder(
    private val context: Context,
    private val session: () -> Session?,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val randomId: () -> Long = SecureRandom()::nextNotificationId
) {
    data class Settings(
        val enabled: Boolean = false,
        val shareContent: Boolean = false,
        val samsungHealth: Boolean = false,
        val allApps: Boolean = false
    )

    data class Session(
        val channel: Any,
        val generation: Long,
        val send: (FeatureNotification, DispatchWindow, (FeatureStatus) -> Unit) -> Unit
    )

    private data class Mapping(
        val key: String,
        val postedAtMs: Long,
        val packageName: String,
        val category: Int,
        val source: String?,
        val summary: String?,
        val expires: Long,
        val dispatchExpires: Long,
        var dispatched: Boolean = false
    )

    private val preferences = context.getSharedPreferences("watch_notification_forwarding", Context.MODE_PRIVATE)
    private val mutableSettings = MutableStateFlow(Settings(
        enabled = preferences.getBoolean("enabled", false),
        shareContent = preferences.getBoolean("share_content", false),
        samsungHealth = preferences.getBoolean("samsung_health", false),
        allApps = preferences.getBoolean("all_apps", false)
    ))
    val settings = mutableSettings.asStateFlow()

    private var currentSession: Session? = null
    private val issued = HashSet<Long>()
    private val active = LinkedHashMap<Long, Mapping>()
    private data class HealthPost(val title: String, val time: Long)
    private val recentHealthByKey = LinkedHashMap<String, HealthPost>()
    private val recentHealthByTitle = LinkedHashMap<Pair<String, String>, Long>()

    private var listener: Any? = null
    private var cancel: ((String) -> Unit)? = null
    private var settingsRevision = 0L

    fun setEnabled(enabled: Boolean) = setSettings(settings.value.copy(enabled = enabled))
    fun setShareContent(enabled: Boolean) = setSettings(settings.value.copy(shareContent = enabled))
    fun setSamsungHealth(enabled: Boolean) = setSettings(settings.value.copy(samsungHealth = enabled))
    fun setAllApps(enabled: Boolean) = setSettings(settings.value.copy(allApps = enabled))

    private fun setSettings(value: Settings) {
        if (settings.value == value) return
        settingsRevision++
        mutableSettings.value = value
        if (!value.enabled) active.clear()
        preferences.edit().putBoolean("enabled", value.enabled).putBoolean("share_content", value.shareContent)
            .putBoolean("samsung_health", value.samsungHealth).putBoolean("all_apps", value.allApps).apply()
    }

    fun registerListener(owner: Any, cancelNotification: (String) -> Unit) {
        listener = owner
        cancel = cancelNotification
    }

    fun unregisterListener(owner: Any) {
        if (listener !== owner) return
        listener = null
        cancel = null
        active.clear()
    }

    fun refreshSession(): Session? {
        val link = session()
        if (!sameSession(link, currentSession)) {
            active.clear()
            issued.clear()
            currentSession = link
        }
        return link
    }

    fun onPosted(sbn: StatusBarNotification) {
        val link = refreshSession() ?: return
        val prefs = settings.value
        val revision = settingsRevision
        prune()
        if (!prefs.enabled || issued.size >= MAX_ISSUED ||
            !runCatching { eligible(sbn, prefs) }.getOrDefault(false)) return
        val now = clock()
        val content = payload(sbn, prefs.shareContent)
        val existing = active.entries.firstOrNull { it.value.key == sbn.key }
        if (existing != null) {
            val previous = existing.value
            if (sbn.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0 ||
                previous.packageName in HEALTH_PACKAGES ||
                now - previous.postedAtMs < IN_PLACE_UPDATE_COOLDOWN_MS ||
                (content.category == previous.category && content.source == previous.source &&
                    content.summary == previous.summary)) return
        }

        val healthTitle = if (sbn.packageName in HEALTH_PACKAGES)
            sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        else null
        if (healthTitle != null) {
            val previous = recentHealthByKey[sbn.key]
            if (previous != null && (healthTitle.isEmpty() || healthTitle == previous.title) &&
                now - previous.time < HEALTH_REPOST_COOLDOWN_MS) return
            val last = recentHealthByTitle[sbn.packageName to healthTitle]
            if (last != null && now - last < HEALTH_REPOST_COOLDOWN_MS) return
        }

        val id = nextId() ?: return
        if (healthTitle != null) {
            recentHealthByKey.remember(sbn.key, HealthPost(healthTitle, now))
            recentHealthByTitle.remember(sbn.packageName to healthTitle, now)
        }
        if (existing != null) active.remove(existing.key)
        if (active.size == MAX_ACTIVE) active.remove(active.keys.first())
        val payload = content.copy(notificationId = id)
        val mapping = Mapping(sbn.key, now, sbn.packageName, payload.category, payload.source, payload.summary,
            now + TTL_MS, now + DISPATCH_TTL_MS)
        active[id] = mapping
        link.send(payload, DispatchWindow(
            canStart = {
                sameSession(link, refreshSession()) && active[id] === mapping && clock() < mapping.dispatchExpires &&
                    settingsRevision == revision
            },
            onStarted = { mapping.dispatched = true }
        )) { status ->
            if (status != FeatureStatus.OK && active[id] === mapping) active.remove(id)
        }
    }

    private fun <K, V> LinkedHashMap<K, V>.remember(key: K, value: V) {
        remove(key)
        put(key, value)
        if (size > 64) remove(keys.first())
    }

    fun onRemoved(key: String) {
        active.values.removeAll { it.key == key }
    }

    fun dismiss(value: FeatureDismiss): FeatureStatus {
        if (refreshSession() == null) return FeatureStatus.NOT_FOUND
        prune()
        val mapping = active[value.notificationId]?.takeIf { it.dispatched } ?: return FeatureStatus.NOT_FOUND
        val callback = cancel ?: return FeatureStatus.NOT_FOUND
        return try {
            callback(mapping.key)
            active.remove(value.notificationId)
            FeatureStatus.OK
        } catch (_: RuntimeException) {
            FeatureStatus.NOT_FOUND
        }
    }

    private fun sameSession(left: Session?, right: Session?) =
        left?.channel === right?.channel && left?.generation == right?.generation

    private fun prune() {
        val now = clock()
        active.values.removeAll { now >= it.expires }
    }

    private fun nextId(): Long? {
        repeat(16) {
            val id = randomId()
            if (id in 1..0xffffffffL && issued.add(id)) return id
        }
        return null
    }

    private fun eligible(sbn: StatusBarNotification, prefs: Settings): Boolean {
        val pkg = sbn.packageName
        val notification = sbn.notification
        val extras = notification.extras
        if (pkg == TelegramWearBridge.PACKAGE || pkg == context.packageName || pkg == "com.android.shell" ||
            sbn.tag in ANCS_TAGS || sbn.isOngoing ||
            extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) ||
            extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0 ||
            notification.flags and EXCLUDED_FLAGS != 0 || notification.category == Notification.CATEGORY_TRANSPORT ||
            extras.getCharSequence(Notification.EXTRA_TITLE)?.contains(WATCH_NOTIFICATION_ECHO_MARKER) == true ||
            extras.getCharSequence(Notification.EXTRA_TEXT)?.contains(WATCH_NOTIFICATION_ECHO_MARKER) == true ||
            extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            extras.getString(Notification.EXTRA_TEMPLATE)?.let { it in MEDIA_TEMPLATES } == true ||
            extras.getBundle("customDisplayBundle")?.getString("customPanel")?.startsWith(ANCS_PREFIX) == true ||
            extras.getString("customPanel")?.startsWith(ANCS_PREFIX) == true) return false
        if (prefs.samsungHealth && pkg in HEALTH_PACKAGES) return true
        if (!prefs.allApps || pkg == "android" || WATCH_SYSTEM_PREFIXES.any(pkg::startsWith)) return false
        val info = appInfo(pkg) ?: return false
        return info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
    }

    @Suppress("DEPRECATION")
    private fun appInfo(pkg: String): ApplicationInfo? =
        runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.getOrNull()

    private fun payload(sbn: StatusBarNotification, shareContent: Boolean): FeatureNotification {
        val notification = sbn.notification
        val category = if (sbn.packageName in HEALTH_PACKAGES) 4 else when (notification.category) {
            Notification.CATEGORY_MESSAGE, Notification.CATEGORY_EMAIL, Notification.CATEGORY_SOCIAL -> 1
            Notification.CATEGORY_CALL, Notification.CATEGORY_MISSED_CALL -> 2
            Notification.CATEGORY_ALARM -> 3
            Notification.CATEGORY_SYSTEM, Notification.CATEGORY_SERVICE, Notification.CATEGORY_STATUS -> 4
            else -> 0
        }
        if (!shareContent) return FeatureNotification(0, category, null, null)
        val label = runCatching {
            appInfo(sbn.packageName)?.let { info ->
                context.packageManager.getApplicationLabel(info).toString()
                    .takeUnless { it == sbn.packageName }
            }.orEmpty()
        }.getOrDefault("")
        val source = fitFeatureText(sanitizeNotificationText(label), 24, stripControls = true)
        val extras = notification.extras
        val title = runCatching {
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        }.getOrDefault("")
        val description = sequenceOf(Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUB_TEXT, Notification.EXTRA_TITLE).firstNotNullOfOrNull { key ->
            runCatching { extras.getCharSequence(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
        }.orEmpty()
        val summary = fitFeatureText(sanitizeNotificationText(description, context = title),
            minOf(96, 120 - source.byteCount), stripControls = true)
        return FeatureNotification(0, category, source.text.takeUnless { it.isBlank() },
            summary.text.takeUnless { it.isBlank() })
    }

    private companion object {
        const val IN_PLACE_UPDATE_COOLDOWN_MS = 120_000L
        const val HEALTH_REPOST_COOLDOWN_MS = 180_000L
        const val MAX_ACTIVE = 32
        const val MAX_ISSUED = 1_024
        const val TTL_MS = 600_000L
        const val DISPATCH_TTL_MS = 10_000L
        const val ANCS_PREFIX = "com.gw7.netbridge.ancs"
        const val EXCLUDED_FLAGS = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or
            Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_NO_CLEAR
        val ANCS_TAGS = setOf("gw7_ancs", "gw7_ancs_summary")
        val MEDIA_TEMPLATES = setOf(Notification.MediaStyle::class.java.name,
            Notification.DecoratedMediaCustomViewStyle::class.java.name)
        val HEALTH_PACKAGES = setOf("com.sec.android.app.shealth", "com.samsung.android.wear.shealth")
        val WATCH_SYSTEM_PREFIXES = listOf("com.android.", "com.google.android.wearable.", "com.google.android.wear.",
            "com.samsung.android.wear.", "com.samsung.android.watch.")
    }
}

private fun SecureRandom.nextNotificationId() = nextInt().toLong() and 0xffffffffL
