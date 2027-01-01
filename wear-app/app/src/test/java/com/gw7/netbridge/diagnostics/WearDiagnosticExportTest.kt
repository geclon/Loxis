package com.gw7.netbridge.diagnostics

import android.provider.MediaStore.MediaColumns
import com.gw7.netbridge.wifidrop.MediaStoreExporter
import com.gw7.netbridge.wifidrop.registerTestMediaProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WearDiagnosticExportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun savesUtf8TextToOwnedDownloadsAndRemovesTemporaryFile() {
        val context = RuntimeEnvironment.getApplication()
        val provider = registerTestMediaProvider(context, temp.newFolder())
        val text = "Loxis Wear — Діагностика\nBLE controlsReady=true\n"
        val before = context.cacheDir.list().orEmpty().filter { it.startsWith("Loxis-Watch-logs-") }.toSet()
        val name = WearDiagnosticExport.save(context, text)
        assertNotNull(name)
        assertTrue(name!!.startsWith("Loxis-Watch-logs-") && name.endsWith(".txt"))
        val row = provider.rows.values.single()
        assertEquals(name, row.values.getAsString(MediaColumns.DISPLAY_NAME))
        assertEquals("text/plain", row.values.getAsString(MediaColumns.MIME_TYPE))
        assertEquals("Download/LoxisDrop", row.values.getAsString(MediaColumns.RELATIVE_PATH))
        assertEquals(listOf(1, 0), provider.pendingStates)
        assertEquals(text, row.file.readText(Charsets.UTF_8))
        assertEquals(listOf(name), MediaStoreExporter.queryOwnedLoxisDropMedia(context).map { it.displayName })
        assertEquals(before, context.cacheDir.list().orEmpty().filter { it.startsWith("Loxis-Watch-logs-") }.toSet())
    }

    @Test
    fun failedPublicationLeavesNoPartialOrPrivateFiles() {
        val context = RuntimeEnvironment.getApplication()
        val provider = registerTestMediaProvider(context, temp.newFolder()).apply { failPublish = true }
        val before = context.cacheDir.list().orEmpty().filter { it.startsWith("Loxis-Watch-logs-") }.toSet()
        assertNull(WearDiagnosticExport.save(context, "diagnostic text"))
        assertTrue(provider.rows.isEmpty())
        assertEquals(before, context.cacheDir.list().orEmpty().filter { it.startsWith("Loxis-Watch-logs-") }.toSet())
    }
}
