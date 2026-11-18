package dev.minios.ocremote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.screens.chat.SessionTerminalInline
import dev.minios.ocremote.ui.screens.chat.TerminalEmulator
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TerminalPasteMenuTest {
    @get:Rule val compose = createComposeRule()

    private class Toolbar : TextToolbar {
        override var status = TextToolbarStatus.Hidden
        var paste: (() -> Unit)? = null
        override fun hide() { status = TextToolbarStatus.Hidden }
        override fun showMenu(rect: Rect, onCopyRequested: (() -> Unit)?, onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?, onSelectAllRequested: (() -> Unit)?) {
            status = TextToolbarStatus.Shown
            paste = onPasteRequested
        }
    }

    @Test fun blankTerminalLongPressOffersPasteAndDismissesAfterOnePaste() {
        val toolbar = Toolbar()
        val connected = mutableStateOf(true)
        var pasted = 0
        val clipboard = object : ClipboardManager {
            override fun getText() = AnnotatedString("fixture text")
            override fun setText(annotatedString: AnnotatedString) = Unit
        }
        val emulator = TerminalEmulator()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTextToolbar provides toolbar, LocalClipboardManager provides clipboard) {
                    Box(Modifier.size(320.dp, 240.dp)) {
                        SessionTerminalInline(emulator, emulator.version, connected.value, remember { FocusRequester() },
                            onSendInput = {}, onPaste = { pasted++ }, onResize = { _, _ -> },
                            fontSizeSp = 13f, onFontSizeChange = {}, desktopInput = true)
                    }
                }
            }
        }
        compose.onNodeWithTag("terminalViewport").performTouchInput { longClick(center) }
        compose.runOnIdle {
            assertEquals(TextToolbarStatus.Shown, toolbar.status)
            assertNotNull(toolbar.paste)
            toolbar.paste!!.invoke()
            assertEquals(1, pasted)
            assertEquals(TextToolbarStatus.Hidden, toolbar.status)
            connected.value = false
        }
        compose.onNodeWithTag("terminalViewport").performTouchInput { longClick(center) }
        compose.runOnIdle {
            assertNull("Observer must not offer input", toolbar.paste)
            assertEquals(1, pasted)
        }
    }
}
