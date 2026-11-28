package dev.minios.ocremote.ui.components

import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider

/** Keep actions outside the scroll area visible while a field in the floating window has focus. */
@Composable
internal fun ResizeFloatingDialogForIme() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = generateSequence(view) { it.parent as? View }
            .filterIsInstance<DialogWindowProvider>()
            .firstOrNull()?.window
        val previousMode = window?.attributes?.softInputMode
        if (window != null && previousMode != null) {
            window.setSoftInputMode(
                (previousMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            )
        }
        onDispose {
            if (window != null && previousMode != null) window.setSoftInputMode(previousMode)
        }
    }
}
