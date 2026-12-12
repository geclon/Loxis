package com.gw7.netbridge.storage

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// Callers serialize writes to the same file.
internal fun File.writeAtomically(bytes: ByteArray) {
    val staging = File(parentFile, "$name.new")
    try {
        FileOutputStream(staging).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(staging.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        staging.delete()
    }
}
