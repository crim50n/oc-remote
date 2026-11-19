package dev.minios.ocremote.data.api

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@Singleton
class MessageImageCache @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val directory = File(context.cacheDir, "message-images")
    private val mediaSlots = Semaphore(2)

    suspend fun cacheMedia(uri: String, download: suspend (java.io.OutputStream) -> Unit): String = mediaSlots.withPermit {
        withContext(Dispatchers.IO) {
            val hash = requireNotNull(mediaReferenceHash(uri)) { "Invalid media reference" }
            check(directory.exists() || directory.mkdirs()) { "Cannot create media cache" }
            val target = File(directory, "$hash.img")
            if (target.isFile) { target.setLastModified(System.currentTimeMillis()); return@withContext target.toURI().toString() }
            pruneCache()
            val temporary = File.createTempFile("media-", ".part", directory)
            try {
                FileOutputStream(temporary).use { output ->
                    download(diskGuard(output))
                }
                check(temporary.renameTo(target)) { "Cannot finalize media cache" }
                target.toURI().toString()
            } finally { temporary.delete() }
        }
    }

    @Synchronized
    fun cacheDataUrl(value: String): String? {
        if (!value.startsWith("data:image/", ignoreCase = true)) return null
        val separator = value.indexOf(',')
        if (separator <= 0 || !value.substring(0, separator).contains(";base64", ignoreCase = true)) return null

        if (!directory.exists() && !directory.mkdirs()) return null
        pruneCache()
        val base64Length = value.length - separator - 1L
        // The MIME decoder accepts whitespace; this is an upper bound, not a cache quota.
        val estimated = (base64Length / 4 + 1) * 3
        if (estimated > (directory.usableSpace - FREE_RESERVE_BYTES)) return null
        val mime = value.substringAfter("data:").substringBefore(';').lowercase()
        val extension = when (mime) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "img"
        }
        val temporary = File.createTempFile("image-", ".tmp", directory)
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(FileOutputStream(temporary), digest).use { output ->
                decodeBase64InChunks(value, separator + 1, output)
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val cached = File(directory, "$hash.$extension")
            if (cached.exists()) {
                temporary.delete()
            } else if (!temporary.renameTo(cached)) {
                temporary.copyTo(cached, overwrite = true)
                temporary.delete()
            }
            cached.setLastModified(System.currentTimeMillis())
            cached.toURI().toString()
        } catch (_: Exception) {
            temporary.delete()
            null
        }
    }

    /** Keep a device free-space floor for unknown-length media streams, without a cache cap. */
    private fun diskGuard(output: OutputStream): OutputStream = object : FilterOutputStream(output) {
        override fun write(value: Int) {
            if (directory.usableSpace <= FREE_RESERVE_BYTES) {
                throw IOException("Insufficient free space for media cache")
            }
            out.write(value)
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > directory.usableSpace - FREE_RESERVE_BYTES) {
                throw IOException("Insufficient free space for media cache")
            }
            out.write(bytes, offset, length)
        }
    }

    private fun decodeBase64InChunks(value: String, start: Int, output: DigestOutputStream) {
        val decoder = Base64.getMimeDecoder()
        var offset = start
        while (offset < value.length) {
            var end = (offset + BASE64_CHUNK_CHARS).coerceAtMost(value.length)
            if (end < value.length) end -= (end - offset) % 4
            val encoded = value.substring(offset, end).toByteArray(Charsets.US_ASCII)
            output.write(decoder.decode(encoded))
            offset = end
        }
    }

    /** No fixed byte limit or expiry: all payloads live inside Context.cacheDir so Android
     * Storage > Clear cache can remove them. Only recover space under device pressure.
     * In-flight .part/.tmp files are never pruned; orphaned ones are cleaned after a day.
     */
    private fun pruneCache() {
        val files = directory.listFiles().orEmpty().filter { it.isFile }
        val orphanBefore = System.currentTimeMillis() - ORPHAN_TEMP_AGE_MS
        files.filter { it.name.endsWith(".part") || it.name.endsWith(".tmp") }
            .filter { it.lastModified() < orphanBefore }.forEach(File::delete)
        if (directory.usableSpace >= FREE_RESERVE_BYTES) return
        files.asSequence().filter { it.isFile &&
            !it.name.endsWith(".part") && !it.name.endsWith(".tmp") }
            .sortedBy(File::lastModified).forEach { file ->
                if (directory.usableSpace >= FREE_RESERVE_BYTES) return
                file.delete()
            }
    }

    private companion object {
        const val BASE64_CHUNK_CHARS = 8 * 1024
        const val FREE_RESERVE_BYTES = 256L * 1024 * 1024
        const val ORPHAN_TEMP_AGE_MS = 24L * 60 * 60 * 1000
    }
}
