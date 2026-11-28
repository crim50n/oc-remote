package dev.minios.ocremote.terminal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SessionLogPage
import dev.minios.ocremote.ui.screens.terminal.PersistentPanel
import dev.minios.ocremote.ui.screens.terminal.PersistentTerminalUiState
import dev.minios.ocremote.ui.screens.terminal.TerminalDiagnosticsContent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TerminalDiagnosticsTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test fun secondaryEventListPauseRetainsReadableEventsAndCopyUsesOnlySelectedDetails() {
        val details = "{\"title\":\"Renamed session\"}"
        val entry = SessionLogPage.Entry("event-one", "session.renamed", 40, 0, details, false)
        val state = mutableStateOf(PersistentTerminalUiState(visible = true, mode = PersistentPanel.LOG,
            log = SessionLogPage(listOf(entry), 400, false), liveLog = true, logFollowing = true))
        var follow: Boolean? = null
        var copied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun getText() = copied
            override fun setText(annotatedString: AnnotatedString) { copied = annotatedString }
        }
        compose.setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) { MaterialTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    TerminalDiagnosticsContent(state.value, true, {}, {}, {
                        follow = it; state.value = state.value.copy(liveLog = it, logFollowing = false)
                    }, {}, {})
                }
            } }
        }
        compose.onNodeWithText("session.renamed").assertIsDisplayed()
        val log = compose.onNodeWithTag("persistentLogEntries").getUnclippedBoundsInRoot()
        assertTrue(compose.onNodeWithText(label(R.string.usage_refresh)).assertIsDisplayed().getUnclippedBoundsInRoot().top >= log.bottom)
        assertTrue(compose.onNodeWithText(label(R.string.close)).assertIsDisplayed().getUnclippedBoundsInRoot().top >= log.bottom)
        compose.onNodeWithText(label(R.string.persistent_log_pause)).performClick()
        compose.runOnIdle {
            assertEquals(false, follow)
            assertEquals(400L, state.value.log?.next)
            assertEquals(listOf(entry), state.value.log?.entries)
        }
        compose.onNodeWithText(details).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.chat_copy)).performClick()
        compose.runOnIdle { assertEquals(details, copied?.text) }
        compose.onNodeWithTag("terminalViewport").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.persistent_control)).assertDoesNotExist()
    }
}
