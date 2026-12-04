package dev.minios.ocremote.ui.screens.chat

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Base64
import dev.minios.ocremote.data.repository.LocalAttachmentValidation
import dev.minios.ocremote.data.repository.MAX_DOCUMENT_ATTACHMENT_BYTES
import dev.minios.ocremote.data.repository.MAX_TEXT_ATTACHMENT_BYTES
import dev.minios.ocremote.data.repository.attachmentMetadata
import dev.minios.ocremote.data.repository.imageExtensionForMime
import dev.minios.ocremote.data.repository.isTextAttachment
import dev.minios.ocremote.data.repository.readBytesLimited
import dev.minios.ocremote.data.repository.validateLocalAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Prepared draft chip and prompt part; the ViewModel still persists the URI. */
internal data class ImageAttachment(
    val uri: Uri,
    val mime: String,
    val filename: String,
    val dataUrl: String,
    val sizeBytes: Int = 0,
    val source: kotlinx.serialization.json.JsonElement? = null,
) {
    val isImage: Boolean get() = mime.startsWith("image/", ignoreCase = true)
}

internal data class ChatImageOptimization(
    val enabled: Boolean,
    val maxLongSidePx: Int,
    val webpQuality: Int,
)

internal data class PreparedAttachment(
    val attachment: ImageAttachment,
    val comparison: AttachmentComparison? = null,
)

internal data class AttachmentComparison(
    val originalBytes: Int,
    val optimizedBytes: Int,
    val originalEstimatedTokens: Int,
    val optimizedEstimatedTokens: Int,
)

internal fun formatFileSize(bytes: Int): String = when {
    bytes >= 1024 * 1024 -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

internal suspend fun prepareChatAttachment(
    resolver: ContentResolver,
    uri: Uri,
    optimization: ChatImageOptimization,
    pastedImage: Boolean = false,
    declaredImageMime: String? = null,
    cameraCapture: Boolean = false,
): PreparedAttachment? = withContext(Dispatchers.IO) {
    var mime = resolver.getType(uri) ?: declaredImageMime ?: "application/octet-stream"
    if (pastedImage && mime in setOf("application/octet-stream", "image/*")) {
        mime = declaredImageMime ?: return@withContext null
    }
    if (pastedImage && !mime.startsWith("image/")) return@withContext null
    val (originalFilename, declaredSize) = if (pastedImage) {
        // Some keyboard clipboard providers expose a stream but not OpenableColumns.
        runCatching { attachmentMetadata(resolver, uri) }
            .getOrElse { "image.${mime.substringAfter('/')}" to null }
    } else {
        attachmentMetadata(resolver, uri)
    }
    if (mime == "application/octet-stream" && isTextAttachment(mime, originalFilename)) mime = "text/plain"
    if (validateLocalAttachment(mime, originalFilename, declaredSize ?: 0) != LocalAttachmentValidation.ACCEPTED) {
        return@withContext null
    }
    val byteLimit = if (isTextAttachment(mime, originalFilename)) MAX_TEXT_ATTACHMENT_BYTES
        else MAX_DOCUMENT_ATTACHMENT_BYTES
    val bytes = resolver.openInputStream(uri)?.use { readBytesLimited(it, byteLimit) } ?: return@withContext null
    if (pastedImage && bytes.isEmpty()) return@withContext null

    val captureBounds = if (cameraCapture) {
        BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
            if (outWidth <= 0 || outHeight <= 0) return@withContext null
            mime = outMimeType?.takeIf { it.startsWith("image/") } ?: return@withContext null
        }
    } else null
    val filename = if (cameraCapture && mime != "image/jpeg") {
        originalFilename.substringBeforeLast('.') + "." + imageExtensionForMime(mime)
    } else originalFilename
    fun original() = PreparedAttachment(attachment(uri, mime, filename, bytes))
    if (!optimization.enabled || (mime != "image/png" && mime != "image/jpeg")) return@withContext original()

    val maxLongSidePx = optimization.maxLongSidePx
    val decodeOptions = captureBounds?.let { bounds ->
        BitmapFactory.Options().apply {
            // Avoid allocating the full-resolution camera bitmap for a resized attachment.
            val longSide = maxOf(bounds.outWidth, bounds.outHeight)
            inSampleSize = 1
            if (maxLongSidePx > 0) {
                while (longSide / inSampleSize / 2 >= maxLongSidePx) inSampleSize *= 2
            }
        }
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        ?: return@withContext if (cameraCapture) null else original()
    val srcWidth = captureBounds?.outWidth ?: bitmap.width
    val srcHeight = captureBounds?.outHeight ?: bitmap.height
    val longSide = maxOf(srcWidth, srcHeight)
    val scale = if (maxLongSidePx > 0 && longSide > maxLongSidePx) {
        maxLongSidePx.toFloat() / longSide.toFloat()
    } else 1f
    val outWidth = (srcWidth * scale).toInt().coerceAtLeast(1)
    val outHeight = (srcHeight * scale).toInt().coerceAtLeast(1)
    val resized = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, outWidth, outHeight, true) else bitmap
    val outputBitmap = if (cameraCapture && mime == "image/jpeg") orientChatCameraBitmap(resized, bytes) else resized
    val output = ByteArrayOutputStream()
    @Suppress("DEPRECATION")
    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
        else Bitmap.CompressFormat.WEBP
    val compressed = outputBitmap.compress(format, optimization.webpQuality.coerceIn(1, 100), output)
    if (outputBitmap !== resized) outputBitmap.recycle()
    if (resized !== bitmap) resized.recycle()
    bitmap.recycle()
    if (!compressed || (scale >= 0.999f && output.size() >= bytes.size)) return@withContext original()
    PreparedAttachment(
        attachment = attachment(uri, "image/webp", filename.substringBeforeLast('.', filename) + ".webp", output.toByteArray()),
        comparison = AttachmentComparison(
            originalBytes = bytes.size,
            optimizedBytes = output.size(),
            originalEstimatedTokens = estimateVisionTokens(srcWidth, srcHeight),
            optimizedEstimatedTokens = estimateVisionTokens(outWidth, outHeight),
        ),
    )
}

private fun estimateVisionTokens(width: Int, height: Int): Int =
    if (width <= 0 || height <= 0) 0 else ((width.toLong() * height.toLong()) / 750.0).toInt()

private fun attachment(uri: Uri, mime: String, filename: String, bytes: ByteArray): ImageAttachment =
    ImageAttachment(uri, mime, filename, "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}", bytes.size)
