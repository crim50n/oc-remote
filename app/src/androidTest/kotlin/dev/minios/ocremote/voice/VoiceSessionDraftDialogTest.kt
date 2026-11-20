package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAppDraft
import dev.minios.ocremote.ui.screens.server.VoiceSessionDraftDialog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Native editor with synthetic state; no server, provider, key, microphone or device dependency. */
class VoiceSessionDraftDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun failedCreationPreservesExactNativeInputAndOffersNoSecondSubmission() {
        val draft = mutableStateOf(VoiceAppDraft("draft_fixture", "server_fixture", "/project/selected", ""))
        var shown = 0
        var submitted = 0
        var dismissed = 0
        var requested: Pair<String, String?>? = null
        compose.setContent {
            MaterialTheme {
                VoiceSessionDraftDialog(draft.value, "Fixture server",
                    onShown = { shown++ },
                    onDismiss = { dismissed++ },
                    onSubmit = { title, text ->
                        submitted++
                        requested = title to text
                        draft.value = draft.value.copy(attempted = true, failed = true)
                    })
            }
        }
        compose.onNodeWithTag("voiceSessionDraftDialog").assertIsDisplayed()
        compose.onNodeWithTag("voiceDraftDirectory").assertTextContains("/project/selected")
        compose.onNodeWithTag("voiceDraftTitle").performTextReplacement("User title")
        compose.onNodeWithTag("voiceDraftText").performTextReplacement("Keep the complete request.")
        val create = compose.activity.getString(R.string.sessions_create_folder_create)
        compose.onNodeWithText(create).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, shown)
            assertEquals(1, submitted)
            assertEquals("User title" to "Keep the complete request.", requested)
        }
        compose.onNodeWithText(compose.activity.getString(R.string.chat_session_create_failed))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("voiceDraftTitle").assertTextContains("User title").assertIsNotEnabled()
        compose.onNodeWithTag("voiceDraftText").assertTextContains("Keep the complete request.").assertIsNotEnabled()
        compose.onNodeWithText(create).assertIsNotEnabled()
        compose.onNodeWithText(compose.activity.getString(R.string.close)).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, submitted)
            assertEquals(1, dismissed)
        }
    }
}
