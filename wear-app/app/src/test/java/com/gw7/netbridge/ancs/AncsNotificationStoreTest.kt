package com.gw7.netbridge.ancs

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class AncsNotificationStoreTest {
    private val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("ancs_catalog_test", Context.MODE_PRIVATE)

    @Test
    fun catalogAndRulesSurviveReloadAndInvalidCategoriesAreIgnored() {
        val store = AncsNotificationStore(preferences)
        assertEquals(AncsNotificationFilterOptions(), store.notificationRules.value.options)
        store.observeApp("com.example.mail", "Пошта")
        store.observeApp("com.example.any")
        assertTrue(store.setAppAllowed("com.example.mail", false))
        store.observeApp("com.example.mail", " ")
        store.setNotificationFilters(AncsNotificationFilterOptions(true, false, setOf(0, 1, 2, 3, 11, 12), true))

        val restored = AncsNotificationStore(preferences).notificationRules.value
        assertEquals(AncsNotificationFilterOptions(true, false, setOf(0, 3, 11), true), restored.options)
        assertEquals(listOf(
            AncsNotificationApp("com.example.mail", "Пошта", false),
            AncsNotificationApp("com.example.any", null, true)
        ), restored.apps)
        assertFalse(restored.allows(4, AncsEventFlags(0), "com.example.mail"))
        assertTrue(restored.allows(4, AncsEventFlags(0), "com.example.any"))
        assertTrue(restored.allows(1, AncsEventFlags(AncsEventFlags.PRE_EXISTING), "com.example.mail"))
        assertTrue(restored.allows(2, AncsEventFlags(AncsEventFlags.PRE_EXISTING), "com.example.mail"))
    }

    @Test
    fun catalogEvictsAllowedEntryBeforeLosingAnyBlock() {
        val store = AncsNotificationStore(preferences)
        val limit = AncsNotificationStore.MAX_APPS
        assertTrue(store.setAppAllowed("com.example.blocked", false))
        repeat(limit) { store.observeApp("com.example.app$it") }

        val apps = AncsNotificationStore(preferences).notificationRules.value.apps
        assertEquals(limit, apps.size)
        assertEquals(AncsNotificationApp("com.example.blocked", null, false), apps.first())
        assertFalse(apps.any { it.bundleId == "com.example.app0" })
        assertEquals("com.example.app${limit - 1}", apps.last().bundleId)
        assertFalse(store.setAppAllowed("invalid bundle id", false))
    }

    @Test
    fun revisionAdvancesOncePerDurableLogicalChange() {
        val store = AncsNotificationStore(preferences)
        val before = store.revision()
        val options = store.notificationRules.value.options.let { it.copy(showSilent = !it.showSilent) }
        assertTrue(store.setNotificationFilters(options))
        assertEquals(before + 1L, store.revision())
        assertTrue(store.setNotificationFilters(options))
        assertEquals(before + 1L, AncsNotificationStore(preferences).revision())
    }

    @Test
    fun phonesHaveSeparateSettingsAndCatalogs() {
        val store = AncsNotificationStore(RuntimeEnvironment.getApplication())
        val first = "00:11:22:33:44:AA"
        val second = "00:11:22:33:44:BB"
        val app = AncsNotificationApp("com.example.mail", "Mail", false)
        assertFalse(store.setAppAllowed(app.bundleId, false))

        store.selectPhone(first)
        store.observeApp(app.bundleId, app.displayName, first)
        assertTrue(store.setAppAllowed(app.bundleId, false))
        store.setNotificationFilters(AncsNotificationFilterOptions(showSilent = false))

        store.selectPhone(second)
        assertEquals(null, store.forSelectedPhone(first) { store.setNotificationFilters(AncsNotificationFilterOptions()) })
        store.observeApp(app.bundleId, app.displayName, first)
        assertEquals(AncsNotificationRules(AncsNotificationFilterOptions(), emptyList()), store.notificationRules.value)
        assertEquals(null, store.rulesForPhone(first))

        store.selectPhone(first.lowercase())
        assertEquals(listOf(app), store.notificationRules.value.apps)
        assertFalse(store.notificationRules.value.options.showSilent)
    }
}
