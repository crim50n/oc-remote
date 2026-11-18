package dev.minios.ocremote.ui.components

import android.view.KeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent

/**
 * Opt in on a text field, not a form/container: multiline inputs and focused controls keep
 * their own keys. The caller shares validation and a synchronous busy guard with its button.
 */
fun Modifier.hardwareSubmit(
    singleLine: Boolean,
    enabled: Boolean = true,
    isComposing: Boolean = false,
    onSubmit: () -> Unit,
): Modifier = onPreviewKeyEvent { event ->
    val key = event.nativeKeyEvent
    if (!singleLine || isComposing ||
        (key.keyCode != KeyEvent.KEYCODE_ENTER && key.keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) ||
        key.isShiftPressed || key.isCtrlPressed || key.isAltPressed || key.isMetaPressed ||
        key.isSymPressed || key.isFunctionPressed) {
        false
    } else {
        when (key.action) {
            KeyEvent.ACTION_DOWN -> {
                if (enabled && key.repeatCount == 0 && !key.isCanceled) onSubmit()
                true
            }
            // Consume the matching key-up too, so TextField's default IME action cannot also run.
            KeyEvent.ACTION_UP -> true
            else -> false
        }
    }
}
