package dev.minios.ocremote.data.repository

import java.io.File
import java.util.Properties
import java.util.UUID

data class LocalDownload(
    val id: String,
    val name: String,
    val uri: String,
    val mime: String,
    val available: Boolean = true,
    val originalPath: String? = null,
    val modified: Boolean = false,
    val original: DownloadOriginal? = null,
    val saveFailed: Boolean = false,
    val editorOnly: Boolean = false,
    /** Observed local payload length, never a remote estimate; null means unknown. */
    val sizeBytes: Long? = null,
    /** Recorded completion time, not a file/cache modification or restoration time. */
    val completedAtMillis: Long? = null,
)

/** Credential-free original identity. Only explicitly created edit copies may upload back to it. */
data class DownloadOriginal(
    val serverId: String,
    val fingerprint: String,
    val directory: String,
    val workspaceId: String?,
    val path: String,
)

/** Small local catalogue, not a transfer replay journal. No remote credentials are persisted. */
internal class LocalDownloadStore(private val root: File) {
    @Synchronized fun load(): List<LocalDownload> = root.listFiles().orEmpty()
        .filter { it.extension == "properties" }.mapNotNull { file ->
            runCatching {
                val p = Properties().apply { file.inputStream().use(::load) }
                val original = p.getProperty("serverId")?.let {
                    DownloadOriginal(it, p.getProperty("fingerprint"), p.getProperty("directory"),
                        p.getProperty("workspaceId")?.ifEmpty { null }, p.getProperty("path"))
                }
                LocalDownload(file.nameWithoutExtension, p.getProperty("name"), p.getProperty("uri"),
                    p.getProperty("mime"), original = original,
                    editorOnly = p.getProperty("editorOnly", "false").toBooleanStrict(),
                    sizeBytes = p.getProperty("sizeBytes")?.toLongOrNull()?.takeIf { it >= 0 },
                    completedAtMillis = p.getProperty("completedAtMillis")?.toLongOrNull()?.takeIf { it > 0 })
            }.getOrNull()
        }

    @Synchronized fun save(item: LocalDownload) {
        require(UUID.fromString(item.id).toString() == item.id)
        check(root.isDirectory || root.mkdirs())
        val p = Properties().apply {
            setProperty("name", item.name); setProperty("uri", item.uri); setProperty("mime", item.mime)
            setProperty("editorOnly", item.editorOnly.toString())
            item.sizeBytes?.takeIf { it >= 0 }?.let { setProperty("sizeBytes", it.toString()) }
            item.completedAtMillis?.takeIf { it > 0 }?.let { setProperty("completedAtMillis", it.toString()) }
            item.original?.let {
                setProperty("serverId", it.serverId); setProperty("fingerprint", it.fingerprint)
                setProperty("directory", it.directory); setProperty("workspaceId", it.workspaceId.orEmpty())
                setProperty("path", it.path)
            }
        }
        val file = File(root, "${item.id}.properties")
        val staging = File(root, "${item.id}.new")
        staging.outputStream().use { p.store(it, null) }
        check(staging.renameTo(file))
    }

    @Synchronized fun remove(id: String) {
        require(UUID.fromString(id).toString() == id)
        val file = File(root, "$id.properties")
        check(!file.exists() || file.delete())
    }
}
