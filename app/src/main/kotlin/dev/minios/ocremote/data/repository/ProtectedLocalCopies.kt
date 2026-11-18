package dev.minios.ocremote.data.repository

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Locally edited user data is not a cache candidate. It survives until explicit deletion. */
internal open class ProtectedLocalCopies(private val root: File) {
    fun file(id: String, name: String): File {
        require(UUID.fromString(id).toString() == id)
        val safe = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").take(120)
            .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "download"
        return File(File(root, id), safe)
    }

    @Synchronized open fun saveText(id: String, name: String, text: String): File {
        val target = file(id, name)
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
        val staging = File(target.parentFile, ".save-${UUID.randomUUID()}")
        try {
            FileOutputStream(staging).use { output -> output.write(text.toByteArray(Charsets.UTF_8)); output.fd.sync() }
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally { staging.delete() }
    }
}
