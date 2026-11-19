package dev.minios.ocremote.data.repository

import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

/** Completed, exported cache files only. Private resumable .part files and SAF documents are never
 * candidates. Admission reserves space before writes; active files and sharing grace are protected. */
internal class TransferFileCache(
    private val root: File,
    // No app-defined aggregate size/count/age cap: Android owns cacheDir and may reclaim
    // it at any time (including through the system Clear cache button).
    // Explicit budgets remain injectable for tests and constrained deployments.
    private val maxBytes: Long = Long.MAX_VALUE,
    private val maxAgeMs: Long = Long.MAX_VALUE,
    private val sharingGraceMs: Long = 5 * 60_000,
    private val maxFiles: Int = Int.MAX_VALUE,
    private val freeReserveBytes: Long = 256L * 1024 * 1024,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val reportError: (Exception) -> Unit = {},
    private val onEvicted: () -> Unit = {},
) {
    private data class Reservation(val file: File, var bytes: Long)
    private val active = mutableMapOf<String, Reservation>()
    private val uuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    init { require(maxBytes > 0 && maxAgeMs >= sharingGraceMs && sharingGraceMs >= 0 &&
        maxFiles > 0 && freeReserveBytes >= 0) }

    fun file(id: String, name: String): File {
        require(uuid.matches(id))
        val safe = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").take(120)
            .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "download"
        return File(File(root, id), safe)
    }

    @Synchronized fun acquire(id: String, name: String, expectedBytes: Long? = null,
        replaceOwnUnpublished: Boolean = false): Lease {
        require(id !in active)
        val target = file(id, name)
        require(expectedBytes == null || expectedBytes >= 0)
        // An impossible reservation must not evict otherwise usable completed files.
        if (expectedBytes != null && expectedBytes > maxBytes) throw TransferCacheLimit()
        check(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(target.parentFile!!.toPath()) &&
            !Files.isSymbolicLink(target.toPath()))
        check(root.isDirectory || root.mkdirs())
        // An explicit retry may replace its own failed, unpublished cache copy.
        if (target.exists() && (!target.isFile || !replaceOwnUnpublished || !target.delete())) throw IOException("Cannot replace cache copy")
        active[id] = Reservation(target, 0)
        try {
            pruneFor(0)
            if (candidates().size + active.size > maxFiles) throw TransferCacheLimit()
            reserve(id, expectedBytes ?: 0)
            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
            return Lease(id, target)
        } catch (e: Exception) { active.remove(id); throw e }
    }

    inner class Lease internal constructor(private val id: String, val file: File) {
        private var released = false
        fun output(stream: OutputStream): OutputStream = object : FilterOutputStream(stream) {
            private var written = 0L
            override fun write(value: Int) {
                reserve(id, written + 1); out.write(value); written++
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                reserve(id, written + length); out.write(bytes, offset, length); written += length
            }
        }
        fun complete() = synchronized(this@TransferFileCache) {
            if (!released) {
                if (!file.setLastModified(clockMs())) reportError(IOException("Cannot stamp completed cache copy"))
                released = true; active.remove(id)
                prune()
            }
        }
        fun abort(): Boolean = synchronized(this@TransferFileCache) {
            if (released) return@synchronized true
            val removed = !file.exists() || file.delete()
            file.parentFile?.delete()
            released = true; active.remove(id)
            prune()
            removed
        }
    }

    @Synchronized fun retainForSharing(id: String): Boolean {
        require(uuid.matches(id))
        if (id in active) return true
        val files = candidates().filter { it.parentFile?.name == id }
        if (files.isEmpty()) return false
        val now = clockMs()
        return files.all { it.setLastModified(now) }
    }

    @Synchronized fun prune() { pruneFor(0) }

    @Synchronized private fun reserve(id: String, bytes: Long) {
        val reservation = requireNotNull(active[id])
        require(bytes >= 0)
        if (bytes > maxBytes) throw TransferCacheLimit()
        if (bytes <= reservation.bytes) return
        val extra = bytes - reservation.bytes
        pruneFor(extra)
        val files = candidates()
        val used = files.sumOf { it.length() } + active.values.sumOf { it.bytes }
        if (used > maxBytes - extra || files.size + active.size > maxFiles ||
            !hasDiskReserve(extra)) throw TransferCacheLimit()
        reservation.bytes = bytes
    }

    private fun pruneFor(extra: Long) {
        val now = clockMs()
        val files = candidates().sortedBy { it.lastModified() }
        var bytes = files.sumOf { it.length() } + active.values.sumOf { it.bytes }
        var count = files.size + active.size
        var evicted = false
        for (file in files) {
            val age = (now - file.lastModified()).coerceAtLeast(0)
            if (age < sharingGraceMs) continue
            if (age <= maxAgeMs && bytes <= maxBytes - extra && count <= maxFiles &&
                hasDiskReserve(extra)) continue
            val size = file.length()
            if (file.delete()) { bytes -= size; count--; file.parentFile?.delete(); evicted = true }
            else reportError(IOException("Cannot evict completed transfer cache file"))
        }
        // Observers schedule catalogue reconciliation; never do I/O or await under this cache lock.
        if (evicted) try { onEvicted() } catch (e: Exception) { reportError(e) }
    }

    /** Reserve real device free space for Android and other apps, not an app cache quota.
     * Outstanding reservations are counted once even before a transfer writes its bytes. */
    private fun hasDiskReserve(extra: Long): Boolean {
        val volume = root.takeIf { it.exists() } ?: root.parentFile ?: return false
        val free = volume.usableSpace - freeReserveBytes
        if (free < extra) return false
        val promised = active.values.sumOf { (it.bytes - it.file.length()).coerceAtLeast(0) }
        return free - extra >= promised
    }

    private fun candidates(): List<File> {
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return emptyList()
        return root.listFiles().orEmpty().flatMap { folder ->
            if (!uuid.matches(folder.name) || folder.name in active || !folder.isDirectory || Files.isSymbolicLink(folder.toPath())) emptyList()
            else folder.listFiles().orEmpty().filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
        }
    }
}
