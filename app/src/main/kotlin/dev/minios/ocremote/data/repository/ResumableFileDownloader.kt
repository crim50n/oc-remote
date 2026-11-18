package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.RawFileResponse
import dev.minios.ocremote.data.api.RawRangeSource
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.*
import java.io.IOException

internal class TransferRestartRequired : IOException("Representation changed; explicit restart required")
internal class TransferDestinationRequired : IOException("A fresh writable destination is required")

/** Raw bytes only. Weak size/mtime validators establish the server's representation identity,
 * not cryptographic content integrity. Headers are checked before any bytes may be appended. */
internal class ResumableFileDownloader(private val store: ResumableDownloadStore,
    private val onStateChanged: () -> Unit = {}) {
    suspend fun download(id: String, source: RawRangeSource, progress: (Long, Long?) -> Unit) {
        var record = store.prepare(id)
        if (record.complete) return
        if (record.restartRequired || (record.committed > 0 && !record.resumable)) changed(id)
        val offset = record.committed
        progress(offset, record.total)
        var finished = false
        try {
            source.read(offset.takeIf { it > 0 }, record.validator) { head, body ->
                identity(head, id)
                when (head.status) {
                    200 -> {
                        // If-Range fallback must NEVER append a full representation to a prefix.
                        if (offset != 0L || head.contentRange != null) changed(id)
                        if (head.length == null) changed(id)
                        if (head.length > store.maxFileBytes) throw TransferStorageLimit()
                        val etag = head.etag?.takeIf { validValidator(it) && it.trim().matches(Regex("^(W/)?\"[^\"\\r\\n]*\"$")) }
                        val modified = head.lastModified?.takeIf { validValidator(it) && validDate(it) }
                        record = store.save(record.copy(etag = etag, lastModified = modified, total = head.length,
                            mime = head.mime ?: record.mime, rangeSupported = head.acceptsRanges, stage = SpoolStage.DOWNLOADING))
                        onStateChanged()
                        copy(id, body, head.length, offset, progress)
                        store.checkpoint(id, complete = true)
                        onStateChanged()
                        finished = true
                    }
                    206 -> {
                        if (offset == 0L) changed(id)
                        val range = range(head.contentRange) ?: changed(id)
                        if (range.first != offset || range.third != record.total || range.second != range.third - 1 ||
                            !same(record, head) || (head.length != null && head.length != range.second - range.first + 1)) changed(id)
                        copy(id, body, range.second - range.first + 1, offset, progress)
                        store.checkpoint(id, complete = true)
                        onStateChanged()
                        finished = true
                    }
                    416 -> {
                        val size = head.contentRange?.let { Regex("^bytes \\*/([0-9]+)$").matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }
                        if (size == null || size != record.total || offset != size || store.part(id).length() != size) changed(id)
                        // v2.2.7's 416 omits ETag/Last-Modified. Independently revalidate with a
                        // one-byte range before treating a previously committed exact-size prefix as complete.
                        if (!same(record, head)) {
                            if (size == 0L) changed(id)
                            source.read(0, record.validator, 0) { probe, bytes ->
                                identity(probe, id)
                                val part = range(probe.contentRange)
                                if (probe.status != 206 || part != Triple(0L, 0L, size) || !same(record, probe) ||
                                    (probe.length != null && probe.length != 1L)) changed(id)
                                consumeProbe(id, bytes)
                            }
                        }
                        store.checkpoint(id, complete = true)
                        onStateChanged()
                        finished = true
                    }
                    else -> throw IOException("Unexpected raw file status")
                }
            }
        } finally {
            if (!finished && store.get(id)?.restartRequired != true) withContext(NonCancellable + Dispatchers.IO) {
                // Preserve the validated received prefix even when the socket drops or Pause cancels.
                store.checkpoint(id)
            }
            val current = store.get(id)
            if (finished && current != null) progress(current.committed, current.total)
        }
    }

    private suspend fun copy(id: String, body: ByteReadChannel, expected: Long?, offset: Long,
        progress: (Long, Long?) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var received = 0L
        var checkpointBytes = offset
        var checkpointTime = System.nanoTime()
        val writer = java.io.RandomAccessFile(store.part(id), "rw")
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = body.readAvailable(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (expected != null && received + count > expected) changed(id)
                store.append(id, buffer, count, writer)
                received += count
                val now = System.nanoTime()
                if (offset + received - checkpointBytes >= 1024 * 1024 || now - checkpointTime >= 1_000_000_000) {
                    store.checkpoint(id); checkpointBytes = offset + received; checkpointTime = now
                }
                progress(offset + received, store.get(id)?.total)
            }
        } finally { withContext(NonCancellable + Dispatchers.IO) { writer.close() } }
        if (expected != null && received != expected) throw IOException("Incomplete raw file body")
    }

    private suspend fun consumeProbe(id: String, body: ByteReadChannel) {
        val buffer = ByteArray(2)
        var count = 0
        while (true) {
            val read = body.readAvailable(buffer)
            if (read < 0) break
            count += read
            if (count > 1) changed(id)
        }
        if (count != 1) changed(id)
    }

    private fun same(record: DownloadDescriptor, head: RawFileResponse): Boolean = when {
        record.etag != null -> record.etag == head.etag
        record.lastModified != null -> record.lastModified == head.lastModified
        else -> false
    }
    private fun identity(head: RawFileResponse, id: String) {
        if (head.encoding != null && !head.encoding.equals("identity", true)) changed(id)
    }
    private fun range(value: String?): Triple<Long, Long, Long>? {
        val match = value?.let { Regex("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$").matchEntire(it) } ?: return null
        val (start, end, size) = match.groupValues.drop(1).map { it.toLongOrNull() ?: return null }
        return Triple(start, end, size).takeIf { start >= 0 && end >= start && end < size }
    }
    private fun changed(id: String): Nothing {
        store.get(id)?.let { store.save(it.copy(restartRequired = true, stage = SpoolStage.INTERRUPTED)) }
        throw TransferRestartRequired()
    }
    private fun validValidator(value: String): Boolean = value.isNotBlank() && value.length <= 512 &&
        value.all { it.code >= 0x20 && it.code != 0x7f }
    private fun validDate(value: String): Boolean = try {
        java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME); true
    } catch (_: Exception) { false }
}
