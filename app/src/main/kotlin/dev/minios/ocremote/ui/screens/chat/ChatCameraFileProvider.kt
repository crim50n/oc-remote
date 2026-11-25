package dev.minios.ocremote.ui.screens.chat

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import dev.minios.ocremote.logging.AppLogger as Log
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** The external camera can write to its own capture URI, not the workspace provider. */
class ChatCameraFileProvider : FileProvider()

private val CAPTURE_GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private const val ABANDONED_CAPTURE_MS = 24 * 60 * 60 * 1000L

internal class ChatTakePicture : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("chat-camera", input)
            addFlags(CAPTURE_GRANTS)
        }
}

internal fun createChatCameraOutput(context: Context): Uri {
    val directory = File(context.cacheDir, "chat-camera")
    directory.mkdirs()
    // Recover files left by abandoned system activities without removing a recent in-flight capture.
    val cutoff = System.currentTimeMillis() - ABANDONED_CAPTURE_MS
    directory.listFiles()?.forEach { file ->
        if (file.lastModified() < cutoff) file.delete()
    }
    val capture = File.createTempFile("capture-", ".jpg", directory)
    try {
        return FileProvider.getUriForFile(context, "${context.packageName}.chatcamera", capture)
    } catch (e: Exception) {
        capture.delete()
        throw e
    }
}

internal fun releaseChatCameraOutput(context: Context, uri: Uri) {
    try {
        context.revokeUriPermission(uri, CAPTURE_GRANTS)
    } catch (e: Exception) {
        Log.e("ChatCamera", "Could not revoke camera capture grant", e)
    } finally {
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.e("ChatCamera", "Could not remove temporary capture", e)
        }
    }
}

/** WebP optimization removes JPEG metadata, so apply the camera's orientation first. */
internal fun orientChatCameraBitmap(bitmap: Bitmap, jpeg: ByteArray): Bitmap {
    val orientation = try {
        ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
        )
    } catch (_: IOException) {
        return bitmap
    }
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                setRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                setRotate(270f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(270f)
        }
    }
    return if (matrix.isIdentity) bitmap
    else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}
