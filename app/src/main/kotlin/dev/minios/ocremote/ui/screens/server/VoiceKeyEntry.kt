package dev.minios.ocremote.ui.screens.server

import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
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
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.R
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
    submit: (CharArray, Boolean) -> Unit,
    clipboardRead: (() -> CharSequence?)? = null,
) {
    val editor = remember { VoiceKeyEditor() }
    var hasInput by remember { mutableStateOf(false) } // Metadata only, never key text.
    var revealed by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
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
                        setPadding(24, 16, 24, 16)
                        doAfterTextChanged { hasInput = !it.isNullOrEmpty() }
                        editor.attach(this)
                    }
                },
                update = {
                    it.isEnabled = enabled
                    it.hint = hint
                    it.contentDescription = hint
                    it.setTextColor(textColor); it.setHintTextColor(hintColor)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { editor.paste(clipboardRead ?: { clipboard.getText()?.text }) }, enabled = enabled,
                modifier = Modifier.testTag("voice_key_paste")) { Text(stringResource(R.string.voice_paste_key)) }
            TextButton(onClick = { revealed = !revealed; editor.reveal(revealed) }, enabled = enabled) {
                Text(stringResource(if (revealed) R.string.voice_hide_key else R.string.voice_show_key))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { submit(editor.take(), false) }, enabled = enabled && hasInput,
                modifier = Modifier.weight(1f).testTag("voice_key_once")) { Text(stringResource(R.string.voice_key_once)) }
            OutlinedButton(onClick = { submit(editor.take(), true) }, enabled = enabled && hasInput,
                modifier = Modifier.weight(1f).testTag("voice_key_save")) {
                Text(stringResource(if (hasSavedKey) R.string.voice_replace_key else R.string.voice_save_key))
            }
        }
    }
}
