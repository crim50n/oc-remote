package dev.minios.ocremote.data.repository

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.api.ServerConnection
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

internal open class TransferStorageLimit(message: String = "Download storage limit reached") : IOException(message)
internal class TransferCacheLimit : TransferStorageLimit("Completed download cache limit reached")

@Serializable
internal enum class SpoolStage { DOWNLOADING, PAUSED, INTERRUPTED, READY, COPYING }

@Serializable
internal data class DownloadDescriptor(
    val version: Int = 1,
    val id: String,
    val ownerId: String,
    val serverId: String,
    val exactUrl: String,
    val configurationFingerprint: String,
    val savedServer: Boolean,
    val directory: String,
    val workspaceId: String?,
    val path: String,
    val name: String,
    val destination: String?,
    val mime: String?,
    val etag: String? = null,
    val lastModified: String? = null,
    val total: Long? = null,
    val committed: Long = 0,
    val complete: Boolean = false,
    val restartRequired: Boolean = false,
    val destinationTouched: Boolean = false,
    val destinationNeedsReplacement: Boolean = false,
    val rangeSupported: Boolean = false,
    val deliveredUri: String? = null,
    val stage: SpoolStage = SpoolStage.DOWNLOADING,
    val editorOnly: Boolean = false,
) {
    val validator: String? get() = etag ?: lastModified
    val resumable: Boolean get() = deliveredUri == null && !restartRequired &&
        (complete || (rangeSupported && committed > 0 && validator != null && total != null))
}

/** Private no-backup storage; descriptor commits always follow fsync of the corresponding prefix.
 * Capacity fails closed rather than evicting paused user transfers. Only UUID-owned files are removed. */
@Singleton
class ResumableDownloadStore internal constructor(
    private val root: File,
    private val json: Json,
    private val maxRecords: Int = 20,
    internal val maxFileBytes: Long = 4L * 1024 * 1024 * 1024,
    private val maxPoolBytes: Long = 8L * 1024 * 1024 * 1024,
    private val freeReserveBytes: Long = 32L * 1024 * 1024,
    private val syncParent: (File) -> Unit = { directory ->
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    },
) {
    @Inject constructor(@ApplicationContext context: Context, json: Json) :
        this(File(context.noBackupFilesDir, "file-transfer-spools"), json, syncParent = { directory ->
            val flags = android.system.OsConstants.O_RDONLY or
                if (Build.VERSION.SDK_INT >= 27) android.system.OsConstants.O_CLOEXEC else 0
            val fd = android.system.Os.open(directory.absolutePath, flags, 0)
            try {
                // API 26 exposes neither O_CLOEXEC nor fcntlInt; close immediately after fsync.
                android.system.Os.fsync(fd)
            } finally { android.system.Os.close(fd) }
        })

    private val records = linkedMapOf<String, DownloadDescriptor>()
    private var loaded = false
    private var loadFailure: Exception? = null
    private val owned = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    @Synchronized internal fun load(): List<DownloadDescriptor> {
        loadFailure?.let { throw IOException("Resume storage unavailable", it) }
        if (loaded) return records.values.toList()
        try {
            if (!root.isDirectory) {
                check(root.mkdirs())
                root.parentFile?.let(syncParent)
            }
            val entries = root.listFiles() ?: throw IOException("Cannot list download spool directory")
            val descriptors = entries.filter { it.name.endsWith(".json") && owned.matches(it.name.removeSuffix(".json")) }
                .sortedBy { it.name }
            require(descriptors.size <= maxRecords) { "Too many download descriptors" }
            descriptors.forEach { file ->
                require(!Files.isSymbolicLink(file.toPath()) && file.length() in 1L..65_536L)
                val record = json.decodeFromString<DownloadDescriptor>(file.readText())
                validate(record)
                require(file.name == "${record.id}.json")
                val part = part(record.id)
                require(!Files.isSymbolicLink(part.toPath()))
                val damaged = record.deliveredUri == null && (!part.isFile || part.length() < record.committed ||
                    (record.complete && record.total != record.committed))
                if (part.isFile && part.length() > record.committed) RandomAccessFile(part, "rw").use {
                    it.setLength(record.committed); it.fd.sync()
                }
                records[record.id] = record.copy(restartRequired = record.restartRequired || damaged)
            }
            // A crash before the first descriptor commit can leave an unreferenced owned .part/.tmp.
            entries.forEach { file ->
                val id = file.name.removeSuffix(".json.tmp").removeSuffix(".part")
                if (owned.matches(id) && (file.name == "$id.json.tmp" || (file.name == "$id.part" && id !in records))) {
                    Files.deleteIfExists(file.toPath())
                }
            }
            loaded = true
            return records.values.toList()
        } catch (e: Exception) { loadFailure = e; throw IOException("Cannot restore download descriptors", e) }
    }

    @Synchronized internal fun get(id: String): DownloadDescriptor? = records[id]
    @Synchronized internal fun prepare(id: String): DownloadDescriptor {
        val record = requireNotNull(records[id])
        if (record.deliveredUri != null) return record
        val file = part(id)
        if (!file.isFile || file.length() < record.committed) {
            save(record.copy(restartRequired = true))
            throw TransferRestartRequired()
        }
        // Checkpoint persistence can fail without killing the process. Apply the same recovery
        // boundary before EVERY attempt, not only on a subsequent process's load().
        if (file.length() > record.committed) RandomAccessFile(file, "rw").use {
            it.setLength(record.committed); it.fd.sync()
        }
        return record
    }
    @Synchronized internal fun create(record: DownloadDescriptor): DownloadDescriptor {
        load(); validate(record)
        require(record.id !in records)
        if (records.size >= maxRecords) throw TransferStorageLimit()
        require(!part(record.id).exists())
        require(json.encodeToString(record).toByteArray(Charsets.UTF_8).size <= 65_536)
        FileOutputStream(part(record.id)).use { it.fd.sync() }
        return try { save(record) } catch (e: Exception) {
            if (!File(root, "${record.id}.json").exists()) {
                Files.deleteIfExists(part(record.id).toPath())
                Files.deleteIfExists(File(root, "${record.id}.json.tmp").toPath())
            } else records[record.id] = record
            throw e
        }
    }

    @Synchronized internal fun save(record: DownloadDescriptor): DownloadDescriptor {
        validate(record)
        val temporary = File(root, "${record.id}.json.tmp")
        require(!Files.isSymbolicLink(temporary.toPath()))
        val bytes = json.encodeToString(record).toByteArray(Charsets.UTF_8)
        require(bytes.size <= 65_536)
        FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
        Files.move(temporary.toPath(), File(root, "${record.id}.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncDirectory()
        records[record.id] = record
        return record
    }

    @Synchronized internal fun append(id: String, buffer: ByteArray, count: Int, writer: RandomAccessFile? = null) {
        val file = part(id)
        val size = file.length()
        if (size + count > maxFileBytes) throw TransferStorageLimit()
        // Queue execution is serial: all other files are at their committed boundaries.
        val used = records.values.sumOf { if (it.id == id) size + count else it.committed }
        if (used > maxPoolBytes || root.usableSpace < freeReserveBytes + count) throw TransferStorageLimit()
        if (writer != null) { writer.seek(size); writer.write(buffer, 0, count) }
        else RandomAccessFile(file, "rw").use { it.seek(size); it.write(buffer, 0, count) }
    }

    @Synchronized internal fun checkpoint(id: String, complete: Boolean = false): DownloadDescriptor {
        val record = requireNotNull(records[id])
        RandomAccessFile(part(id), "rw").use { it.fd.sync() }
        val size = part(id).length()
        require(size <= maxFileBytes && (record.total == null || size <= record.total))
        require(!complete || (record.total != null && size == record.total))
        return save(record.copy(committed = size, total = if (complete) size else record.total,
            complete = complete, stage = if (complete) SpoolStage.READY else record.stage))
    }

    @Synchronized internal fun restart(id: String): DownloadDescriptor {
        val record = requireNotNull(records[id])
        // Commit offset zero BEFORE truncating, so a crash never leaves a descriptor claiming a lost prefix.
        val reset = save(record.copy(committed = 0, complete = false, total = null, etag = null,
            lastModified = null, restartRequired = false, rangeSupported = false, deliveredUri = null,
            stage = SpoolStage.DOWNLOADING))
        RandomAccessFile(part(id), "rw").use { it.setLength(0); it.fd.sync() }
        return reset
    }

    @Synchronized internal fun delete(id: String) {
        require(owned.matches(id))
        // Remove the descriptor first. A crash leaves an owned orphan that load() may safely remove.
        Files.deleteIfExists(File(root, "$id.json").toPath()); syncDirectory()
        records.remove(id)
        Files.deleteIfExists(part(id).toPath())
        Files.deleteIfExists(File(root, "$id.json.tmp").toPath()); syncDirectory()
    }

    internal fun part(id: String): File { require(owned.matches(id)); return File(root, "$id.part") }

    @Synchronized internal fun fingerprint(conn: ServerConnection): String {
        load()
        val uri = java.net.URI(conn.baseUrl)
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "Credential-bearing server URL cannot be persisted" }
        val keyFile = File(root, "fingerprint.key")
        require(!Files.isSymbolicLink(keyFile.toPath()))
        val key = if (keyFile.exists()) { require(keyFile.length() == 32L); keyFile.readBytes() } else {
            ByteArray(32).also { key ->
                SecureRandom().nextBytes(key)
                val temp = File(root, "fingerprint.key.tmp")
                require(!Files.isSymbolicLink(temp.toPath()))
                FileOutputStream(temp).use { it.write(key); it.fd.sync() }
                Files.move(temp.toPath(), keyFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                syncDirectory()
            }
        }
        val payload = "${conn.baseUrl.length}:${conn.baseUrl}${conn.authHeader?.length ?: -1}:${conn.authHeader.orEmpty()}"
        return Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            .doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    internal fun matches(record: DownloadDescriptor, conn: ServerConnection): Boolean = record.exactUrl == conn.baseUrl &&
        MessageDigest.isEqual(record.configurationFingerprint.toByteArray(), fingerprint(conn).toByteArray())

    private fun validate(record: DownloadDescriptor) {
        require(record.version == 1 && owned.matches(record.id))
        require(record.committed in 0..maxFileBytes && (record.total == null || record.total in record.committed..maxFileBytes))
        require(!record.complete || (record.total != null && record.total == record.committed))
        require(record.deliveredUri == null || record.complete)
        require(record.exactUrl.length <= 4096 && record.path.length <= 8192 && record.directory.length <= 8192 && record.name.length <= 1024)
        val uri = java.net.URI(record.exactUrl)
        require(uri.scheme?.lowercase() in listOf("http", "https") && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
        require(record.configurationFingerprint.matches(Regex("^[0-9a-f]{64}$")))
        listOfNotNull(record.etag, record.lastModified).forEach { require(it.length <= 512 && '\r' !in it && '\n' !in it) }
    }

    private fun syncDirectory() { syncParent(root) }
}
