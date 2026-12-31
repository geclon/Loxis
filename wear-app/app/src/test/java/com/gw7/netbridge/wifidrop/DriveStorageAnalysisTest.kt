package com.gw7.netbridge.wifidrop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveStorageAnalysisTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun duplicateDetectionRequiresContentAndRespectsStorageScope() {
        val root = temp.newFolder("storage")
        val received = temp.newFolder("received")
        root.resolve("one.png").writeText("abc")
        root.resolve("equal-size.png").writeText("xyz")
        root.resolve("old.apk").writeText("pkg")
        root.resolve("empty").mkdir()
        root.resolve(".loxisdrop-temp").writeText("abc")
        received.resolve("two.png").writeText("abc")
        val report = DriveStorageAnalysis(null, root, received, true).report(true)
        assertEquals(4, report.getInt("files"))
        assertEquals(9L, report.getJSONObject("totals").getLong("photos"))
        assertEquals(1, report.getJSONArray("archives").length())
        assertEquals("empty", report.getJSONArray("emptyFolders").getJSONObject(0).getString("path"))
        val groups = report.getJSONArray("duplicates")
        assertEquals(1, groups.length())
        assertEquals(2, groups.getJSONArray(0).length())
        val restricted = DriveStorageAnalysis(null, root, received, false).report(true)
        assertTrue(restricted.getBoolean("partial"))
        assertEquals(1, restricted.getInt("files"))
        assertEquals(0, restricted.getJSONArray("duplicates").length())
    }
}
