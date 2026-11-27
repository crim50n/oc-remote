package dev.minios.ocremote.ui.screens.server

import android.graphics.drawable.Drawable
import android.os.Build
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.composables.icons.lucide.*
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppPrimaryButton
import java.lang.ref.WeakReference

/**
 * Native Editable owns the entry, not Compose/SavedState/StateFlow. Normal selection/paste remains
 * platform-native. No copy of the raw key is retained by this helper; submit transfers a CharArray.
 */
internal class VoiceKeyEditor {
    private var view = WeakReference<EditText>(null)
    fun attach(editor: EditText) { view = WeakReference(editor) }
    fun clear() { view.get()?.text?.clear() }
    fun reveal(value: Boolean) {
        view.get()?.let {
            it.transformationMethod = if (value) null else PasswordTransformationMethod.getInstance()
            it.setSelection(it.text.length)
        }
    }
    fun paste(read: () -> CharSequence?) {
        val value = read() ?: return
        if (value.length <= 16_384) view.get()?.setText(value)
    }
    fun take(): CharArray {
        val value = view.get()?.text ?: return charArrayOf()
        val result = CharArray(value.length) { value[it] }
        value.clear()
        return result
    }
}

@Composable
internal fun VoiceKeyEntry(
    enabled: Boolean,
    hasSavedKey: Boolean,
    submit: (CharArray) -> Unit,
    clipboardRead: (() -> CharSequence?)? = null,
) {
    val editor = remember { VoiceKeyEditor() }
    var hasInput by remember { mutableStateOf(false) } // Metadata only, never key text.
    var revealed by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val cursorColor = MaterialTheme.colorScheme.primary.toArgb()
    val selectionColors = LocalTextSelectionColors.current
    val selectionHandleColor = selectionColors.handleColor.toArgb()
    val highlightColor = selectionColors.backgroundColor.toArgb()
    val hint = stringResource(R.string.voice_phone_key)
    DisposableEffect(editor, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { editor.clear(); editor.reveal(false); revealed = false }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); editor.clear() }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Surface(shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
            Box(Modifier.fillMaxWidth()) {
                AndroidView(
                    factory = { context ->
                        EditText(context).apply {
                            tag = "voice_native_key"
                            isSaveEnabled = false
                            isSaveFromParentEnabled = false
                            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
                            setSingleLine(true)
                            filters = arrayOf(android.text.InputFilter.LengthFilter(16_384))
                            transformationMethod = PasswordTransformationMethod.getInstance()
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)
                            // Reserve the right side of the native editor for both 48dp buttons.
                            val density = resources.displayMetrics.density
                            setPadding((24 * density).toInt(), (16 * density).toInt(),
                                (112 * density).toInt(), (16 * density).toInt())
                            doAfterTextChanged { hasInput = !it.isNullOrEmpty() }
                            editor.attach(this)
                        }
                    },
                    update = {
                        it.isEnabled = enabled
                        it.hint = hint
                        it.contentDescription = hint
                        it.setTextColor(textColor); it.setHintTextColor(hintColor)
                        it.highlightColor = highlightColor
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            it.textCursorDrawable = it.textCursorDrawable.tinted(cursorColor)
                            it.textSelectHandle.tinted(selectionHandleColor)?.let(it::setTextSelectHandle)
                            it.textSelectHandleLeft.tinted(selectionHandleColor)?.let(it::setTextSelectHandleLeft)
                            it.textSelectHandleRight.tinted(selectionHandleColor)?.let(it::setTextSelectHandleRight)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                )
                Row(
                    Modifier.align(androidx.compose.ui.Alignment.CenterEnd).padding(end = 4.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { editor.paste(clipboardRead ?: { clipboard.getText()?.text }) },
                        enabled = enabled,
                        modifier = Modifier.testTag("voice_key_paste"),
                    ) {
                        Icon(Lucide.ClipboardPaste,
                            contentDescription = stringResource(R.string.voice_paste_key),
                            modifier = Modifier.size(20.dp))
                    }
                    IconButton(
                        onClick = { revealed = !revealed; editor.reveal(revealed) },
                        enabled = enabled,
                        modifier = Modifier.testTag("voice_key_visibility"),
                    ) {
                        Icon(if (revealed) Lucide.EyeOff else Lucide.Eye,
                            contentDescription = stringResource(
                                if (revealed) R.string.voice_hide_key else R.string.voice_show_key),
                            modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
        AppPrimaryButton(
            onClick = { submit(editor.take()) },
            enabled = enabled && hasInput,
            modifier = Modifier.fillMaxWidth().testTag("voice_key_save"),
        ) {
            Text(stringResource(if (hasSavedKey) R.string.voice_replace_key else R.string.voice_save_key))
        }
    }
}

private fun Drawable?.tinted(color: Int): Drawable? = this?.mutate()?.apply { setTint(color) }
