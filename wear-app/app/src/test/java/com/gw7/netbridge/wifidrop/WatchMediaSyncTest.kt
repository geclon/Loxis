package com.gw7.netbridge.wifidrop

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchMediaSyncTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun deletedScreenshotScansOnlyItsExactPublicPath() {
        val root = temp.newFolder("shared").canonicalFile
        val scanned = mutableListOf<String>()
        val sync = WatchMediaSync(root) { scanned.addAll(it) }
        val screenshot = root.resolve("Pictures/Screenshots/a_100%.png")
        checkNotNull(screenshot.parentFile).mkdirs()
        screenshot.writeText("data")
        check(screenshot.delete())
        sync.removed(screenshot)
        sync.removed(temp.newFolder("shared-private").canonicalFile.resolve(screenshot.name))
        sync.removed(root.resolve("../private.png"))
        assertEquals(listOf(screenshot.path), scanned)
    }

    @Test fun movedTreeScansBothPathsForEveryFileAndSkipsPrivateCopies() {
        val root = temp.newFolder("shared").canonicalFile
        val scanned = mutableListOf<String>()
        val sync = WatchMediaSync(root) { scanned.addAll(it) }
        val old = root.resolve("Pictures")
        val target = root.resolve("DCIM")
        val names = listOf("first.png", "nested/first.png")
        names.forEach { name ->
            old.resolve(name).apply { checkNotNull(parentFile).mkdirs(); writeText("image") }
        }
        check(old.renameTo(target))
        sync.moved(old, target)
        assertEquals(names.flatMap { listOf(old.resolve(it).path, target.resolve(it).path) }.sorted(), scanned.sorted())
        scanned.clear()
        sync.created(target)
        assertEquals(names.map { target.resolve(it).path }.sorted(), scanned.sorted())
        scanned.clear()
        val single = target.resolve("first.png")
        val renamed = target.resolve("new.png")
        check(single.renameTo(renamed))
        sync.moved(single, renamed)
        assertEquals(listOf(single.path, renamed.path), scanned)
        scanned.clear()
        val privateCopy = temp.newFolder("private").canonicalFile.resolve("new.png")
        check(renamed.renameTo(privateCopy))
        sync.moved(renamed, privateCopy)
        assertEquals(listOf(renamed.path), scanned)
        scanned.clear()
        val trashPayload = root.resolve(".loxisdrop-trash/item")
        checkNotNull(trashPayload.parentFile).mkdirs()
        check(privateCopy.renameTo(trashPayload))
        sync.moved(renamed, trashPayload)
        assertEquals(listOf(renamed.path), scanned)
        scanned.clear()
        check(trashPayload.renameTo(renamed))
        sync.moved(trashPayload, renamed)
        assertEquals(listOf(renamed.path), scanned)
    }
}
