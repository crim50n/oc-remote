package dev.minios.ocremote.data.repository

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import dev.minios.ocremote.distribution.DistributionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection

internal const val MAX_DOCUMENT_ATTACHMENT_BYTES = 10 * 1024 * 1024
internal const val MAX_TEXT_ATTACHMENT_BYTES = 2 * 1024 * 1024
private const val MAX_REDIRECTS = 5

private val textExtensions = setOf(
    "txt", "md", "markdown", "json", "jsonl", "xml", "yaml", "yml", "toml", "csv", "tsv",
    "kt", "kts", "java", "js", "jsx", "ts", "tsx", "py", "rb", "go", "rs", "c", "h", "cpp", "hpp",
    "cs", "swift", "sh", "bash", "zsh", "fish", "sql", "html", "css", "scss", "gradle", "properties",
    "ini", "conf", "config", "log", "env", "gitignore",
)

internal enum class LocalAttachmentValidation { ACCEPTED, UNSUPPORTED, TOO_LARGE }

internal fun isTextAttachment(mime: String, filename: String): Boolean =
    mime.startsWith("text/") || filename.substringAfterLast('.', "").lowercase() in textExtensions || mime in setOf(
        "application/json", "application/xml", "application/javascript", "application/x-yaml", "application/yaml",
    )

internal fun validateLocalAttachment(mime: String, filename: String, sizeBytes: Long): LocalAttachmentValidation {
    val isText = isTextAttachment(mime, filename)
    if (!mime.startsWith("image/") && mime != "application/pdf" && !isText) return LocalAttachmentValidation.UNSUPPORTED
    val limit = if (isText) MAX_TEXT_ATTACHMENT_BYTES else MAX_DOCUMENT_ATTACHMENT_BYTES
    return if (sizeBytes > limit) LocalAttachmentValidation.TOO_LARGE else LocalAttachmentValidation.ACCEPTED
}

internal fun attachmentMetadata(resolver: ContentResolver, uri: Uri): Pair<String, Long?> {
    var name: String? = null
    var size: Long? = null
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex >= 0) name = cursor.getString(nameIndex)
            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
        }
    }
    return (name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "attachment") to size
}

internal fun readBytesLimited(input: InputStream, limit: Int): ByteArray? {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count > limit - output.size()) return null
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

internal data class DownloadedMarkdownImage(val bytes: ByteArray, val mime: String, val filename: String)

internal fun imageExtensionForMime(mime: String): String = when (mime.lowercase()) {
    "image/jpeg", "image/jpg" -> "jpg"
    "image/png" -> "png"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    else -> "img"
}

/** External images never use the OpenCode client or its authorization. Check every redirect. */
internal suspend fun downloadMarkdownImage(url: String): DownloadedMarkdownImage? = withContext(Dispatchers.IO) {
    try {
        if (url.startsWith("data:", ignoreCase = true)) {
            val mime = url.substring(5).substringBefore(';').takeIf { it.startsWith("image/") } ?: "image/png"
            val encoded = url.substringAfter(',', missingDelimiterValue = "")
            val limit = MAX_DOCUMENT_ATTACHMENT_BYTES
            if (encoded.isBlank() || encoded.length > ((limit + 2) / 3) * 4) return@withContext null
            val bytes = Base64.decode(encoded, Base64.DEFAULT)
            if (bytes.size > limit) return@withContext null
            return@withContext DownloadedMarkdownImage(bytes, mime, "image.${imageExtensionForMime(mime)}")
        }
        var target = URL(url)
        repeat(MAX_REDIRECTS + 1) { hop ->
            if (target.protocol !in setOf("http", "https") || target.userInfo != null) return@withContext null
            DistributionPolicy.requireTransport(target.toString())
            val connection = (target.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "image/*")
            }
            try {
                val status = connection.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    val next = connection.getHeaderField("Location") ?: return@withContext null
                    if (hop == MAX_REDIRECTS) return@withContext null
                    val redirected = URL(target, next)
                    if (target.protocol == "https" && redirected.protocol != "https") return@withContext null
                    target = redirected
                } else {
                    if (status !in 200..299 || connection.contentLengthLong > MAX_DOCUMENT_ATTACHMENT_BYTES) return@withContext null
                    val bytes = connection.inputStream.use { readBytesLimited(it, MAX_DOCUMENT_ATTACHMENT_BYTES) }
                        ?: return@withContext null
                    val mime = connection.contentType?.substringBefore(';')?.takeIf { it.startsWith("image/") }
                        ?: URLConnection.guessContentTypeFromName(target.path) ?: "image/png"
                    val filename = target.path.substringAfterLast('/').takeIf(String::isNotBlank)
                        ?: "image.${imageExtensionForMime(mime)}"
                    return@withContext DownloadedMarkdownImage(bytes, mime, filename)
                }
            } finally {
                connection.disconnect()
            }
        }
        null
    } catch (_: java.io.IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
