package dev.minios.ocremote.ui.screens.chat

import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.TextToolbar
import androidx.core.view.inputmethod.EditorInfoCompat
import dev.minios.ocremote.logging.AppLogger

private const val IMAGE_MIME_TYPE = "image/*"

internal typealias ReceiveChatImage = (uri: Uri, declaredMime: String?, release: () -> Unit) -> Boolean

/**
 * Exposes image support to the keyboard without replacing the BasicTextField's text input session.
 * The receiver takes ownership of release only if it accepts the URI.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ChatImagePaste(
    enabled: Boolean,
    onReceive: ReceiveChatImage,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val view = LocalView.current
    val allow = rememberUpdatedState(enabled)
    val receive = rememberUpdatedState(onReceive)
    val advertised = remember(view) { booleanArrayOf(enabled) }
    LaunchedEffect(enabled, view) {
        if (advertised[0] != enabled) {
            advertised[0] = enabled
            if (view.hasFocus() && view.hasWindowFocus()) {
                context.getSystemService(InputMethodManager::class.java)?.restartInput(view)
            }
        }
    }
    val pasteImage = remember(clipboard) {
        {
            if (!allow.value || clipboard?.primaryClipDescription?.isImageOnly() != true) {
                false
            } else {
                // Read the clipboard only in response to the explicit Paste action.
                val clip = clipboard.primaryClip
                if (clip?.description?.isImageOnly() != true) {
                    false
                } else {
                    val mime = clip.description.declaredImageType()
                    (0 until clip.itemCount).fold(false) { accepted, index ->
                        val uri = clip.getItemAt(index).uri
                        val received = uri?.scheme == "content" && receive.value(uri, mime) {}
                        accepted || received
                    }
                }
            }
        }
    }
    val interceptor = remember(pasteImage) {
        PlatformTextInputInterceptor { request, session ->
            session.startInputMethod(PlatformTextInputMethodRequest { editorInfo ->
                val connection = request.createInputConnection(editorInfo)
                if (allow.value) {
                    val types = EditorInfoCompat.getContentMimeTypes(editorInfo)
                    EditorInfoCompat.setContentMimeTypes(editorInfo, (types + IMAGE_MIME_TYPE).distinct().toTypedArray())
                }
                ImagePasteInputConnection(connection, { allow.value }, pasteImage) { uri, mime, release ->
                    receive.value(uri, mime, release)
                }
            })
        }
    }
    val systemToolbar = LocalTextToolbar.current
    val toolbar = remember(systemToolbar, clipboard, pasteImage) {
        object : TextToolbar by systemToolbar {
            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?,
            ) {
                val paste = if (allow.value && clipboard?.primaryClipDescription?.isImageOnly() == true) {
                    { if (!pasteImage()) onPasteRequested?.invoke(); Unit }
                } else onPasteRequested
                systemToolbar.showMenu(rect, onCopyRequested, paste, onCutRequested, onSelectAllRequested)
            }
        }
    }
    InterceptPlatformTextInput(interceptor) {
        CompositionLocalProvider(LocalTextToolbar provides toolbar, content = content)
    }
}

private fun ClipDescription.isImageOnly(): Boolean =
    hasMimeType(IMAGE_MIME_TYPE) && !hasMimeType("text/*")

private fun ClipDescription.declaredImageType(): String? =
    (0 until mimeTypeCount).asSequence().map(::getMimeType)
        .firstOrNull { it.startsWith("image/") && it != IMAGE_MIME_TYPE }

private class ImagePasteInputConnection(
    connection: InputConnection,
    private val enabled: () -> Boolean,
    private val pasteImage: () -> Boolean,
    private val onReceive: ReceiveChatImage,
) : InputConnectionWrapper(connection, false) {
    override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
        val uri = inputContentInfo.contentUri
        if (!enabled() || uri.scheme != "content" || !inputContentInfo.description.hasMimeType(IMAGE_MIME_TYPE)) {
            return super.commitContent(inputContentInfo, flags, opts)
        }
        val grant = flags and INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
        if (grant) {
            try {
                inputContentInfo.requestPermission()
            } catch (error: SecurityException) {
                AppLogger.w("ChatImagePaste", "Cannot obtain read permission for pasted image")
                return false
            }
        }
        val release = {
            if (grant) {
                runCatching { inputContentInfo.releasePermission() }.onFailure {
                    AppLogger.w("ChatImagePaste", "Cannot release pasted image access")
                }
            }
            Unit
        }
        var accepted = false
        try {
            accepted = onReceive(uri, inputContentInfo.description.declaredImageType(), release)
            return accepted
        } finally {
            if (!accepted) release()
        }
    }

    override fun performContextMenuAction(id: Int): Boolean =
        (id == android.R.id.paste && pasteImage()) || super.performContextMenuAction(id)
}
