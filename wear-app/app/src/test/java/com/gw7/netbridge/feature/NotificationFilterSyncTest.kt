package com.gw7.netbridge.feature

import com.gw7.netbridge.ancs.AncsNotificationApp
import com.gw7.netbridge.ancs.AncsNotificationFilterOptions
import com.gw7.netbridge.ancs.AncsNotificationRules
import org.junit.Assert.*
import org.junit.Test

class NotificationFilterSyncTest {
    private var options = AncsNotificationFilterOptions()
    private var apps = listOf(AncsNotificationApp("org.example.Mail", "Mail", true))
    private val sync = NotificationFilterSync({ AncsNotificationRules(options, apps) }, { options = it; true },
        { id, allowed ->
            apps = apps.map { if (it.bundleId == id) it.copy(allowed = allowed) else it }
            true
        })

    private fun command(op: Int, token: Long, value: Int) =
        byteArrayOf(op.toByte()) + littleEndian(token, 4) + littleEndian(value.toLong(), 2)

    @Test fun pageCarriesOnlyLabelsAndSessionIdsAndNewEntriesCannotRedirectWrites() {
        val page = sync.handle(command(0, 0, 0))
        val revision = page.le(1, 4)
        assertTrue(revision != 0L)
        assertEquals(0x3fffL, page.le(5, 2))
        assertEquals(65535L, page.le(7, 2))
        assertEquals("Mail", page.decodeToString(11))
        val block = command(2, revision, 0) + byteArrayOf(0)
        apps = listOf(AncsNotificationApp("org.A", "A", true)) + apps
        assertArrayEquals(FeatureStatus.OK.encode(), sync.handle(block))
        assertTrue(apps.first().allowed)
        assertFalse(apps.last().allowed)
        sync.clear()
        assertArrayEquals(FeatureStatus.NOT_FOUND.encode(), sync.handle(block))
        assertArrayEquals(FeatureStatus.INVALID.encode(), sync.handle(command(1, 0, 0)))
    }

    @Test fun optionChangesPreserveCallExceptionsAndRejectMalformedWrites() {
        val token = sync.handle(command(0, 0, 0)).le(1, 4)
        assertArrayEquals(FeatureStatus.OK.encode(), sync.handle(command(1, token, 0x4000)))
        assertTrue(options.respectWatchDnd)
        assertFalse(options.showSilent || options.showPreexisting)
        assertEquals((0..11).toSet() - setOf(1, 2), options.blockedCategoryIds)
        for (bad in listOf(command(2, token, 0), command(2, token, 0) + byteArrayOf(2),
            command(1, token, 32768), command(0, 0, 1), command(3, token, 0))) {
            assertArrayEquals(FeatureStatus.INVALID.encode(), sync.handle(bad))
        }
        assertArrayEquals(FeatureStatus.NOT_FOUND.encode(), sync.handle(command(1, token xor 0x1000000L, 0x3fff)))
        assertTrue(options.respectWatchDnd)
    }

    @Test fun largeCatalogFitsBoundedPagesWithValidUtf8AndNoMissingRows() {
        apps = List(256) { AncsNotificationApp("app.$it", "ї" + "🍏".repeat(27), true) }
        var offset = 0
        var revision = 0L
        var count = 0
        do {
            val page = sync.handle(command(0, revision, offset))
            NotificationFilterSync.validateReply(page)
            assertTrue(page.size <= 128)
            assertEquals(count, page.u8(9))
            assertEquals("ї" + "🍏".repeat(23), page.decodeToString(11))
            revision = page.le(1, 4)
            offset = page.le(7, 2).toInt()
            count++
            assertTrue(count <= 256)
        } while (offset != 65535)
        assertEquals(256, count)
    }

    @Test fun oldPeersCannotSendOrAcceptNotificationFilters() {
        for (type in listOf(FeatureFrameType.FILTER_REQUEST, FeatureFrameType.FILTER_REPLY)) {
            for (watch in listOf(true, false)) {
                assertFalse(type.allows(watch, 0x3ffL))
                assertEquals(watch == type.response, type.allows(watch, FeatureMask.ALL))
            }
        }
    }

    @Test fun emptyCatalogAndFailedPersistenceDoNotReportSuccess() {
        val failing = NotificationFilterSync(
            { AncsNotificationRules(options, emptyList()) }, { false }, { _, _ -> false })
        val page = failing.handle(command(0, 0, 0))
        assertEquals(9, page.size)
        assertEquals(65535L, page.le(7, 2))
        assertArrayEquals(FeatureStatus.FAILED.encode(),
            failing.handle(command(1, page.le(1, 4), 0x3fff)))
    }

    @Test fun interveningWatchEditsInvalidateEvenWhenValuesChangeBack() {
        var generation = 1L
        val versioned = NotificationFilterSync({ AncsNotificationRules(options, apps) },
            { options = it; true }, { _, _ -> true }, { generation })
        val token = versioned.handle(command(0, 0, 0)).le(1, 4)
        generation += 2
        assertArrayEquals(FeatureStatus.NOT_FOUND.encode(), versioned.handle(command(1, token, 0x3fff)))
    }

    @Test fun watchEditsInvalidateSnapshot() {
        val token = sync.handle(command(0, 0, 0)).le(1, 4)
        options = options.copy(showSilent = false)
        assertArrayEquals(FeatureStatus.NOT_FOUND.encode(), sync.handle(command(1, token, 0x3fff)))
        assertFalse(options.showSilent)
    }
}
