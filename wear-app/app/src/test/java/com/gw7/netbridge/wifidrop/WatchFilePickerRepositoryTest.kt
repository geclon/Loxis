package com.gw7.netbridge.wifidrop

import android.Manifest.permission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WatchFilePickerRepositoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun unrestrictedPickerBrowsesNestedFoldersInsideSelectedCategory() {
        val context = RuntimeEnvironment.getApplication()
        val root = temp.newFolder("external")
        val folder = File(root, "DCIM/camera").apply { mkdirs() }
        val photo = File(folder, "photo.jpg").apply { writeText("photo") }
        val repo = WatchFilePickerRepository(context, root) { true }
        assertEquals(folder, repo.list(WatchPickerCategory.PHOTOS).single().directory)
        assertEquals(PickedWatchSource.LocalFile(photo), repo.list(WatchPickerCategory.PHOTOS, folder).single().source)
        assertTrue(repo.list(WatchPickerCategory.DOWNLOADS, folder).isEmpty())
    }

    @Test
    fun limitedPickerShowsPrivateFilesOwnedMediaAndGrantedCollections() {
        val context = RuntimeEnvironment.getApplication()
        val provider = registerTestMediaProvider(context, temp.newFolder())
        val owned = provider.add(MediaStoreCollection.IMAGES, "received.jpg", byteArrayOf(1), "Pictures/LoxisDrop/")
        provider.add(MediaStoreCollection.IMAGES, "camera.jpg", byteArrayOf(2), "DCIM/Camera/", "camera.app")
        for ((folder, name) in listOf("received" to "private.txt", "outbox" to "outgoing.txt")) {
            File(context.filesDir, "loxisdrop/$folder").apply { mkdirs() }.resolve(name).writeText(name)
        }
        val repo = WatchFilePickerRepository(context, temp.root) { false }
        assertEquals(listOf("outgoing.txt", "private.txt", "received.jpg"), repo.list(WatchPickerCategory.LOXIS_DROP).map { it.name })
        assertEquals(owned, (repo.receivedEntries().last().source as PickedWatchSource.ContentUri).uri)
        assertEquals(listOf("received.jpg"), repo.list(WatchPickerCategory.PHOTOS).map { it.name })
        shadowOf(context).grantPermissions(permission.READ_MEDIA_IMAGES)
        assertEquals(listOf("camera.jpg", "received.jpg"), repo.list(WatchPickerCategory.PHOTOS).map { it.name })
        assertTrue(repo.list(WatchPickerCategory.ALL_FILES).isEmpty())
    }
}
