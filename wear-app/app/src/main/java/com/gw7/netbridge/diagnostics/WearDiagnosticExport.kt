package com.gw7.netbridge.diagnostics

import android.content.Context
import com.gw7.netbridge.wifidrop.MediaStoreExportResult
import com.gw7.netbridge.wifidrop.MediaStoreExporter
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Called off the UI thread, only on explicit Save logs action. */
internal object WearDiagnosticExport {
    fun save(context: Context, text: String): String? {
        var source: File? = null
        return try {
            val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
                .withZone(ZoneOffset.UTC).format(Instant.now())
            val file = File.createTempFile("Loxis-Watch-logs-$stamp-", ".txt", context.cacheDir)
            source = file
            file.writeText(text, Charsets.UTF_8)
            when (MediaStoreExporter.exportToMediaStore(context, file, "text/plain")) {
                is MediaStoreExportResult.Success -> file.name
                is MediaStoreExportResult.Failure -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            // The private staging file is unnecessary after a download attempt.
            source?.let { runCatching { it.delete() } }
        }
    }
}
