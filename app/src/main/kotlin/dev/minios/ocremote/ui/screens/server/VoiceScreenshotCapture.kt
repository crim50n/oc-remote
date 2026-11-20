package dev.minios.ocremote.ui.screens.server

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.text.method.PasswordTransformationMethod
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import dev.minios.ocremote.data.voice.VOICE_SCREENSHOT_MAX_BYTES
import dev.minios.ocremote.data.voice.VOICE_SCREENSHOT_MAX_SIDE
import dev.minios.ocremote.data.voice.VoiceScreenshotImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Known private Compose regions can opt in without granting any capture capability. */
internal object VoiceScreenshotPrivateAreas {
    private val regions = mutableMapOf<Any, Rect>()
    fun set(owner: Any, rect: Rect) = synchronized(regions) { regions[owner] = Rect(rect) }
    fun remove(owner: Any) = synchronized(regions) { regions.remove(owner) }
    fun snapshot(): List<Rect> = synchronized(regions) {
        if (regions.size > 256) throw VoiceScreenshotCaptureFailure("screen_not_supported")
        regions.values.map(::Rect)
    }
}

internal fun Modifier.hideInAppScreenshots(): Modifier = composed {
    val owner = remember { Any() }
    DisposableEffect(owner) { onDispose { VoiceScreenshotPrivateAreas.remove(owner) } }
    onGloballyPositioned { coordinates ->
        val area = coordinates.boundsInWindow()
        VoiceScreenshotPrivateAreas.set(owner, Rect(floor(area.left).toInt(), floor(area.top).toInt(),
            ceil(area.right).toInt(), ceil(area.bottom).toInt()))
    }
}

internal class VoiceScreenshotCaptureFailure(val reason: String) : IOException("App screenshot unavailable: $reason")

private data class CaptureScene(val content: View, val bounds: Rect, val privateAreas: List<Rect>)

private fun captureScene(activity: ComponentActivity, current: () -> Boolean): CaptureScene {
    if (!current()) throw VoiceScreenshotCaptureFailure("screen_changed")
    if (!activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
        !activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed)
        throw VoiceScreenshotCaptureFailure("capture_failed")
    if (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        throw VoiceScreenshotCaptureFailure("screen_not_supported")
    val content = activity.findViewById<View>(android.R.id.content)
        ?: throw VoiceScreenshotCaptureFailure("capture_failed")
    if (!content.isShown || content.width <= 0 || content.height <= 0)
        throw VoiceScreenshotCaptureFailure("capture_failed")
    val location = IntArray(2).also(content::getLocationInWindow)
    val bounds = Rect(location[0], location[1], location[0] + content.width, location[1] + content.height)
    val decor = activity.window.decorView
    if (bounds.left < 0 || bounds.top < 0 || bounds.right > decor.width || bounds.bottom > decor.height)
        throw VoiceScreenshotCaptureFailure("capture_failed")
    val onScreen = IntArray(2).also(content::getLocationOnScreen)
    val screenOffsetX = onScreen[0] - location[0]
    val screenOffsetY = onScreen[1] - location[1]
    val privateAreas = VoiceScreenshotPrivateAreas.snapshot().toMutableList()
    var visited = 0
    fun inspect(view: View) {
        if (++visited > 4000) throw VoiceScreenshotCaptureFailure("screen_not_supported")
        if (!view.isShown) return
        // Embedded browser/surface content has its own privacy and rendering lifetime.
        if (view is WebView || view is SurfaceView || view is TextureView)
            throw VoiceScreenshotCaptureFailure("screen_not_supported")
        if (view is EditText || view is TextView && view.transformationMethod is PasswordTransformationMethod) {
            val visible = Rect()
            if (view.getGlobalVisibleRect(visible)) {
                visible.offset(-screenOffsetX, -screenOffsetY)
                privateAreas += visible
            }
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) inspect(view.getChildAt(index))
    }
    inspect(content)
    return CaptureScene(content, bounds, privateAreas)
}

/** PixelCopy is restricted to this Activity's own content rect; no screen or MediaProjection API is used. */
internal suspend fun captureVoiceAppWindow(activity: ComponentActivity,
    current: () -> Boolean): VoiceScreenshotImage = withContext(Dispatchers.Main.immediate) {
    val before = captureScene(activity, current)
    val longest = maxOf(before.bounds.width(), before.bounds.height())
    val scale = minOf(1.0, VOICE_SCREENSHOT_MAX_SIDE.toDouble() / longest)
    val width = (before.bounds.width() * scale).roundToInt().coerceIn(1, VOICE_SCREENSHOT_MAX_SIDE)
    val height = (before.bounds.height() * scale).roundToInt().coerceIn(1, VOICE_SCREENSHOT_MAX_SIDE)
    val bitmap = copyOwnWindow(activity, before.bounds, width, height)
    try {
        val after = captureScene(activity, current)
        if (after.content !== before.content || after.bounds != before.bounds ||
            after.privateAreas != before.privateAreas)
            throw VoiceScreenshotCaptureFailure("screen_changed")
        // Layout or privacy-region movement invalidates capture rather than risking an obsolete mask.
        maskVoiceScreenshot(bitmap, before.bounds, before.privateAreas)
        val bytes = withContext(Dispatchers.Default) {
            val output = BoundedScreenshotOutput()
            try {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    throw VoiceScreenshotCaptureFailure("capture_failed")
                output.toByteArray()
            } finally { output.erase() }
        }
        if (!current()) {
            bytes.fill(0)
            throw VoiceScreenshotCaptureFailure("screen_changed")
        }
        VoiceScreenshotImage(bytes, bitmap.width, bitmap.height)
    } finally { bitmap.recycle() }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun copyOwnWindow(activity: ComponentActivity, source: Rect, width: Int, height: Int): Bitmap =
    suspendCancellableCoroutine { continuation ->
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(activity.window, source, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) {
                    continuation.resume(bitmap) { bitmap.recycle() }
                } else {
                    bitmap.recycle()
                    if (continuation.isActive) continuation.resumeWithException(VoiceScreenshotCaptureFailure("capture_failed"))
                }
            }, Handler(Looper.getMainLooper()))
        } catch (error: Exception) {
            bitmap.recycle()
            if (continuation.isActive) continuation.resumeWithException(VoiceScreenshotCaptureFailure("capture_failed"))
        }
    }

/** All coordinates are in the captured app window, never screen coordinates from another app. */
internal fun maskVoiceScreenshot(bitmap: Bitmap, source: Rect, privateAreas: List<Rect>) {
    val canvas = Canvas(bitmap)
    val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL; isAntiAlias = false }
    val sx = bitmap.width.toFloat() / source.width()
    val sy = bitmap.height.toFloat() / source.height()
    for (region in privateAreas) {
        val clipped = Rect(region)
        if (!clipped.intersect(source)) continue
        canvas.drawRect(
            floor((clipped.left - source.left) * sx).coerceAtLeast(0f),
            floor((clipped.top - source.top) * sy).coerceAtLeast(0f),
            ceil((clipped.right - source.left) * sx).coerceAtMost(bitmap.width.toFloat()),
            ceil((clipped.bottom - source.top) * sy).coerceAtMost(bitmap.height.toFloat()),
            paint,
        )
    }
}

private class BoundedScreenshotOutput : ByteArrayOutputStream() {
    override fun write(value: Int) {
        if (size() >= VOICE_SCREENSHOT_MAX_BYTES) throw IOException("App screenshot exceeds size limit")
        super.write(value)
    }
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > VOICE_SCREENSHOT_MAX_BYTES - size()) throw IOException("App screenshot exceeds size limit")
        super.write(bytes, offset, length)
    }
    fun erase() { buf.fill(0); reset() }
}
