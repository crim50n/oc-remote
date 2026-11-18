package dev.minios.ocremote.data.repository

import java.io.File
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

/** Exact original association; unlike ordinary downloads, these copies may be written back. */
internal data class ExternalEdit(
    val id: String,
    val serverId: String,
    val fingerprint: String,
    val directory: String,
    val workspaceId: String?,
    val path: String,
    val name: String,
    val mime: String,
    val uploadedHash: String,
    val uploadAttempted: Boolean = false,
    val externalSaveFailed: Boolean = false,
)

internal class ExternalEditStore(private val root: File) {
    fun file(edit: ExternalEdit): File = File(folder(edit.id), edit.name)
    private fun folder(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(root, id)
    }

    @Synchronized fun load(): List<ExternalEdit> = root.listFiles().orEmpty().mapNotNull { folder ->
        runCatching {
            val p = Properties().apply { File(folder, "original.properties").inputStream().use(::load) }
            ExternalEdit(folder.name, p.getProperty("serverId"), p.getProperty("fingerprint"),
                p.getProperty("directory"), p.getProperty("workspaceId")?.ifEmpty { null }, p.getProperty("path"),
                p.getProperty("name"), p.getProperty("mime"), p.getProperty("uploadedHash"),
                p.getProperty("uploadAttempted", "false").toBooleanStrict(),
                p.getProperty("externalSaveFailed", "false").toBooleanStrict()).also {
                require(it.name == File(it.name).name && it.name !in RESERVED_NAMES)
            }
        }.getOrNull()
    }

    @Synchronized fun create(serverId: String, fingerprint: String, directory: String, workspaceId: String?,
        path: String, name: String, mime: String, copy: (File) -> Unit): ExternalEdit {
        val safe = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").take(120)
            .takeUnless { it.isBlank() || it in RESERVED_NAMES } ?: "edit"
        val edit = ExternalEdit(UUID.randomUUID().toString(), serverId, fingerprint, directory, workspaceId, path, safe, mime, "")
        check(folder(edit.id).mkdirs())
        copy(file(edit))
        return edit.copy(uploadedHash = hash(file(edit))).also(::save)
    }

    @Synchronized fun save(edit: ExternalEdit) {
        val p = Properties().apply {
            setProperty("serverId", edit.serverId); setProperty("fingerprint", edit.fingerprint)
            setProperty("directory", edit.directory); setProperty("workspaceId", edit.workspaceId.orEmpty())
            setProperty("path", edit.path); setProperty("name", edit.name); setProperty("mime", edit.mime)
            setProperty("uploadedHash", edit.uploadedHash)
            setProperty("uploadAttempted", edit.uploadAttempted.toString())
            setProperty("externalSaveFailed", edit.externalSaveFailed.toString())
        }
        val staging = File(folder(edit.id), "original.new")
        staging.outputStream().use { p.store(it, null) }
        check(staging.renameTo(File(folder(edit.id), "original.properties")))
    }

    fun changed(edit: ExternalEdit): Boolean = file(edit).isFile && hash(file(edit)) != edit.uploadedHash

    @Synchronized fun delete(edit: ExternalEdit): Boolean {
        val content = file(edit)
        if (content.exists() && !content.delete()) return false
        for (name in listOf("original.properties", "original.new")) {
            val metadata = File(folder(edit.id), name)
            if (metadata.exists() && !metadata.delete()) return false
        }
        folder(edit.id).delete()
        return true
    }

    companion object {
        private val RESERVED_NAMES = setOf(".", "..", "original.properties", "original.new")
        fun hash(file: File): String = file.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        fun fingerprint(remote: FileTransferScope): String {
            val digest = MessageDigest.getInstance("SHA-256")
            // ServerConnection contains the resolved authorization header, not username/password.
            // Persist only its digest as part of the exact configuration association.
            listOf(remote.connection.baseUrl, remote.connection.authHeader).forEach {
                val bytes = it?.toByteArray()
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
                if (bytes != null) digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
