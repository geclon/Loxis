package com.gw7.netbridge.ancs

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class AncsNotificationFilterOptions(
    val showSilent: Boolean = true,
    val showPreexisting: Boolean = true,
    val blockedCategoryIds: Set<Int> = emptySet(),
    val respectWatchDnd: Boolean = false
) {
    companion object {
        val FILTERABLE_CATEGORY_IDS: Set<Int> = AncsCategoryId.entries
            .map { it.id }.filterNot(::isProtectedAncsCall).toSet()
    }
}

internal data class AncsNotificationApp(val bundleId: String, val displayName: String?, val allowed: Boolean)

internal data class AncsNotificationRules(
    val options: AncsNotificationFilterOptions,
    val apps: List<AncsNotificationApp>
) {
    internal val blockedBundleIds = apps.asSequence().filterNot { it.allowed }.map { it.bundleId }.toSet()

    fun allows(categoryId: Int, flags: AncsEventFlags, bundleId: String): Boolean =
        isProtectedAncsCall(categoryId) ||
            (categoryId !in options.blockedCategoryIds && bundleId !in blockedBundleIds &&
                (options.showSilent || !flags.has(AncsEventFlags.SILENT)) &&
                (options.showPreexisting || !flags.has(AncsEventFlags.PRE_EXISTING)))
}

internal fun isProtectedAncsCall(categoryId: Int): Boolean =
    categoryId == AncsCategoryId.INCOMING_CALL.id || categoryId == AncsCategoryId.MISSED_CALL.id

/** Persists app identifiers, names and filter settings. Notification text stays in the ANCS session. */
internal class AncsNotificationStore private constructor(
    private var preferences: SharedPreferences?,
    private val context: Context?
) {
    constructor(preferences: SharedPreferences) : this(preferences, null)
    constructor(context: Context) : this(null, context.applicationContext)

    private val lock = Any()
    private var selectedPhone: String? = null
    // Durable logical version is separate from the legacy wire's opaque per-read token.
    private var generation = preferences?.getLong(KEY_GENERATION, 0L) ?: 0L
    fun revision(): Long = synchronized(lock) { generation }
    private val mutableRules = MutableStateFlow(
        preferences?.let(::load) ?: AncsNotificationRules(AncsNotificationFilterOptions(), emptyList())
    )
    val notificationRules = mutableRules.asStateFlow()

    fun selectPhone(address: String) = synchronized(lock) {
        val app = context ?: return@synchronized
        val normalized = address.uppercase()
        if (normalized == selectedPhone) return@synchronized
        val key = MessageDigest.getInstance("SHA-256").digest(normalized.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        val phonePreferences = app.getSharedPreferences("ancs_notification_filters_$key", Context.MODE_PRIVATE)
        preferences = phonePreferences
        generation = phonePreferences.getLong(KEY_GENERATION, 0L)
        selectedPhone = normalized
        mutableRules.value = load(phonePreferences)
    }

    internal fun rulesForPhone(address: String): AncsNotificationRules? = synchronized(lock) {
        mutableRules.value.takeIf { context == null || address.uppercase() == selectedPhone }
    }

    // Check the actual bonded GATT peer and hold the same lock across read/modify/persist.
    internal fun <T> forSelectedPhone(address: String, block: () -> T): T? = synchronized(lock) {
        if (selectedPhone == null || address.uppercase() != selectedPhone) null else block()
    }

    fun setNotificationFilters(options: AncsNotificationFilterOptions) = synchronized(lock) {
        val sanitized = options.copy(
            blockedCategoryIds = options.blockedCategoryIds.intersect(AncsNotificationFilterOptions.FILTERABLE_CATEGORY_IDS)
        )
        save(mutableRules.value.copy(options = sanitized))
    }

    fun setAppAllowed(bundleId: String, allowed: Boolean): Boolean = synchronized(lock) {
        if (preferences == null || !isValidBundleId(bundleId)) return@synchronized false
        val app = mutableRules.value.apps.firstOrNull { it.bundleId == bundleId }
        if (app == null && allowed) return@synchronized true
        updateApp(AncsNotificationApp(bundleId, app?.displayName, allowed))
    }

    internal fun observeApp(
        bundleId: String,
        displayName: String? = null,
        phoneAddress: String? = null
    ): String? = synchronized(lock) {
        if (context != null && (selectedPhone == null || phoneAddress?.uppercase() != selectedPhone)) {
            return@synchronized null
        }
        if (!isValidBundleId(bundleId)) return@synchronized null
        val app = mutableRules.value.apps.firstOrNull { it.bundleId == bundleId }
        val name = normalizedName(displayName) ?: app?.displayName
        updateApp(AncsNotificationApp(bundleId, name, app?.allowed ?: true))
        name
    }

    private fun updateApp(app: AncsNotificationApp): Boolean {
        val rules = mutableRules.value
        val index = rules.apps.indexOfFirst { it.bundleId == app.bundleId }
        if (index >= 0 && rules.apps[index] == app) return true
        val apps = rules.apps.toMutableList()
        if (index >= 0) {
            apps[index] = app
        } else {
            if (apps.size == MAX_APPS) {
                val oldestAllowed = apps.indexOfFirst { it.allowed }
                if (oldestAllowed == -1) return false
                apps.removeAt(oldestAllowed)
            }
            apps.add(app)
        }
        return save(rules.copy(apps = apps.toList()))
    }

    private fun load(preferences: SharedPreferences): AncsNotificationRules {
        val categoryMask = preferences.getInt(KEY_BLOCKED_CATEGORIES, 0)
        val options = AncsNotificationFilterOptions(
            showSilent = preferences.getBoolean(KEY_SHOW_SILENT, true),
            showPreexisting = preferences.getBoolean(KEY_SHOW_PREEXISTING, true),
            blockedCategoryIds = AncsNotificationFilterOptions.FILTERABLE_CATEGORY_IDS.filterTo(mutableSetOf()) {
                categoryMask and (1 shl it) != 0
            },
            respectWatchDnd = preferences.getBoolean(KEY_RESPECT_DND, false)
        )
        val catalog = try {
            JSONArray(preferences.getString(KEY_APPS, "[]"))
        } catch (_: JSONException) {
            JSONArray()
        }
        val apps = LinkedHashMap<String, AncsNotificationApp>()
        for (index in 0 until minOf(catalog.length(), MAX_APPS)) {
            val entry = catalog.optJSONObject(index) ?: continue
            val bundleId = entry.optString("bundleId")
            if (isValidBundleId(bundleId)) {
                apps[bundleId] = AncsNotificationApp(
                    bundleId, normalizedName(entry.optString("displayName")), entry.optBoolean("allowed", true)
                )
            }
        }
        return AncsNotificationRules(options, apps.values.toList())
    }

    private fun save(rules: AncsNotificationRules): Boolean {
        val preferences = preferences ?: return false
        if (rules == mutableRules.value) return true
        val catalog = JSONArray()
        for (app in rules.apps) {
            catalog.put(JSONObject()
                .put("bundleId", app.bundleId)
                .put("displayName", app.displayName)
                .put("allowed", app.allowed))
        }
        val categoryMask = rules.options.blockedCategoryIds.fold(0) { mask, id -> mask or (1 shl id) }
        val nextGeneration = if (generation == Long.MAX_VALUE) 1L else generation + 1L
        val committed = preferences.edit()
            .putLong(KEY_GENERATION, nextGeneration)
            .putString(KEY_APPS, catalog.toString())
            .putBoolean(KEY_SHOW_SILENT, rules.options.showSilent)
            .putBoolean(KEY_SHOW_PREEXISTING, rules.options.showPreexisting)
            .putBoolean(KEY_RESPECT_DND, rules.options.respectWatchDnd)
            .putInt(KEY_BLOCKED_CATEGORIES, categoryMask)
            .commit()
        if (committed) {
            generation = nextGeneration
            // Prune historical (not just currently active) rows, including while disconnected.
            if (context != null && selectedPhone != null &&
                (rules.options != mutableRules.value.options || rules.blockedBundleIds != mutableRules.value.blockedBundleIds)) {
                WearNotificationHistory.prunePolicy(context, selectedPhone!!) { app, category, flags ->
                    rules.allows(category, AncsEventFlags(flags), app)
                }
            }
            mutableRules.value = rules
        }
        return committed
    }

    companion object {
        internal const val MAX_APPS = 256
        private const val MAX_BUNDLE_ID_BYTES = 256
        private const val MAX_DISPLAY_NAME_BYTES = 256
        private const val KEY_GENERATION = "configuration_revision"
        private const val KEY_APPS = "apps"
        private const val KEY_SHOW_SILENT = "show_silent"
        private const val KEY_SHOW_PREEXISTING = "show_preexisting"
        private const val KEY_RESPECT_DND = "respect_watch_dnd"
        private const val KEY_BLOCKED_CATEGORIES = "blocked_categories"
        private var instance: AncsNotificationStore? = null

        private fun isValidBundleId(value: String): Boolean = value.isNotEmpty() &&
            value.none { it.isWhitespace() || it.isISOControl() } && value.encodeToByteArray().size <= MAX_BUNDLE_ID_BYTES

        private fun normalizedName(value: String?): String? = value?.trim()?.takeIf {
            it.isNotEmpty() && it.none { char -> char.isISOControl() } && it.encodeToByteArray().size <= MAX_DISPLAY_NAME_BYTES
        }

        @Synchronized
        fun get(context: Context): AncsNotificationStore =
            instance ?: AncsNotificationStore(context).also { instance = it }
    }
}
