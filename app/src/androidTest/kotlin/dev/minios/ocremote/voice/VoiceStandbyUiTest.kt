package dev.minios.ocremote.voice

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceBackendAnswerDisplay
import dev.minios.ocremote.data.voice.VoiceTranscriptMessage
import dev.minios.ocremote.data.voice.VoiceTranscriptOrigin
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.ui.screens.server.VoiceCallSurface
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceSetupState
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Native controls and composer behavior only; no service, microphone, network or provider. */
@RunWith(AndroidJUnit4::class)
class VoiceStandbyUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = context.getString(id)
    private fun assertCallStatus(id: Int) {
        compose.onNodeWithText(text(id)).assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactEnd").assert(SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, text(id)))
    }

    @Test fun initialStandbyAllowsDraftingAndOnlyExpandedComposerExplainsStandby() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, callGeneration = 21,
            liveStandby = true, liveCommandsReady = false, textDraft = "Retained draft"))
        var sent = 0
        var ended = 0
        var muted = 0
        compose.setContent { MaterialTheme {
            VoiceCallSurface(state.value, VoiceSetupState(), elapsedSeconds = 65,
                onTextChanged = { state.value = state.value.copy(textDraft = it) },
                onSendText = { sent++ }, onEnd = { ended++ }, onMute = { muted++ },
                modifier = Modifier.width(360.dp).height(560.dp))
        } }
        assertCallStatus(R.string.voice_standby_short)
        compose.onNodeWithTag("voiceTextStandbyHint").assertDoesNotExist()
        compose.onNodeWithTag("voiceCallElapsed").assertTextEquals("01:05")
        compose.onNodeWithTag("voiceCompactMute").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        captureVoiceLive11UiScreenshot(compose, "standby-initial.png")
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceTextStandbyHint").assertTextEquals(text(R.string.voice_text_standby_wait))
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed().assertIsEnabled().assertTextContains("Retained draft")
            .performTextReplacement("Edit while waiting")
        compose.onNodeWithTag("voiceTextSend").assertIsNotEnabled().performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals("Edit while waiting", state.value.textDraft)
            assertEquals(0, sent); assertEquals(0, ended); assertEquals(0, muted)
            state.value = state.value.copy(muted = true)
        }
        compose.onNodeWithTag("voiceTextStandbyHint").assertTextEquals(text(R.string.voice_text_standby_wait_muted))

        // After the first resume, a later standby keeps the command channel available.
        compose.runOnIdle { state.value = state.value.copy(liveCommandsReady = true, muted = false) }
        compose.onNodeWithTag("voiceTextStandbyHint").assertTextEquals(text(R.string.voice_text_standby_reply))
        compose.onNodeWithTag("voiceTextInput").assertIsEnabled().performTextReplacement("Send while on standby")
        compose.onNodeWithTag("voiceTextSend").assertIsDisplayed().assertIsEnabled()
        captureVoiceLive11UiScreenshot(compose, "standby-text.png")
        compose.onNodeWithTag("voiceTextSend").performClick()
        compose.runOnIdle {
            assertEquals(1, sent)
            assertEquals("Send while on standby", state.value.textDraft)
            assertEquals(21L, state.value.callGeneration)
            assertEquals(0, ended)
            state.value = state.value.copy(liveStandby = false)
        }
        assertCallStatus(R.string.voice_listening_short)
        compose.onNodeWithTag("voiceTextStandbyHint").assertDoesNotExist()
        compose.onNodeWithTag("voiceTextInput").assertIsEnabled()
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, ended) }
    }

    @Test fun standbyResponseIsOneNormalAssistantBubbleBeforeAndAfterResume() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, callGeneration = 22,
            liveStandby = true, liveCommandsReady = true, transcript = listOf(
                VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Check status", VoiceTranscriptOrigin.TEXT),
            )))
        val backendDetails = mutableStateOf(false)
        compose.setContent { MaterialTheme {
            VoiceCallSurface(state.value, VoiceSetupState(), showBackendAnswers = backendDetails.value,
                modifier = Modifier.width(360.dp).height(560.dp))
        } }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceTextReply-typed").assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(backendAnswers =
                listOf(VoiceBackendAnswerDisplay("typed", "Backend model", "Check status", "All checks passed",
                    requestMessageId = 1, replyInText = true)))
        }
        val reply = compose.onNodeWithTag("voiceTextReply-typed").assertIsDisplayed()
        reply.assertTextContains("All checks passed").assertTextContains(text(R.string.voice_transcript_assistant))
        compose.onNodeWithTag("voiceBackendAnswer-typed").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(liveStandby = false) }
        compose.onAllNodesWithText("All checks passed").assertCountEquals(1)
        compose.runOnIdle { backendDetails.value = true }
        reply.assertIsDisplayed()
        compose.onAllNodesWithText("All checks passed").assertCountEquals(1)
        compose.onNodeWithTag("voiceBackendAnswer-typed").assertDoesNotExist()
    }

    @Test fun mutedStandbyOmitsTheHintAndKeepsBothNativeCallControlsAvailable() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE,
            liveStandby = true, liveCommandsReady = true, muted = true))
        var muteActions = 0
        var endActions = 0
        compose.setContent { MaterialTheme {
            VoiceCallSurface(state.value, VoiceSetupState(),
                onMute = { muteActions++; state.value = state.value.copy(muted = !state.value.muted) },
                onEnd = { endActions++ }, modifier = Modifier.width(360.dp).height(420.dp))
        } }
        assertCallStatus(R.string.voice_muted)
        compose.onNodeWithTag("voiceTextStandbyHint").assertDoesNotExist()
        captureVoiceLive11UiScreenshot(compose, "standby-muted.png")
        compose.onNodeWithTag("voiceCompactMute").assertIsDisplayed().assertIsEnabled()
            .assertContentDescriptionEquals(text(R.string.voice_unmute)).performClick()
        assertCallStatus(R.string.voice_standby_short)
        compose.onNodeWithTag("voiceTextStandbyHint").assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactMute").assertContentDescriptionEquals(text(R.string.voice_mute))
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled()
            .assertContentDescriptionEquals(text(R.string.voice_end)).performClick()
        compose.runOnIdle { assertEquals(1, muteActions); assertEquals(1, endActions) }
    }
}
