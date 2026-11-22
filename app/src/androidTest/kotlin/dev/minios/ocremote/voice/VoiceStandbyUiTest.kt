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

    @Test fun initialStandbyBlocksTextUntilFirstWakeThenAllowsTextWhilePausedAgain() {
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
        compose.onNodeWithTag("voiceCallStatus").assertTextEquals(text(R.string.voice_standby_short))
        compose.onNodeWithTag("voiceStandbyHint").assertIsDisplayed().assertTextEquals(text(R.string.voice_standby_waiting_for_speech))
        compose.onNodeWithTag("voiceCallElapsed").assertTextEquals("01:05")
        compose.onNodeWithTag("voiceCompactMute").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        captureVoiceLive11UiScreenshot(compose, "standby-initial.png")
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed().assertIsNotEnabled().assertTextContains("Retained draft")
        compose.onNodeWithTag("voiceTextSend").assertIsNotEnabled().performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, sent); assertEquals(0, ended); assertEquals(0, muted) }

        // After the first resume, a later standby keeps the command channel available.
        compose.runOnIdle { state.value = state.value.copy(liveCommandsReady = true) }
        compose.onNodeWithTag("voiceStandbyHint").assertTextEquals(text(R.string.voice_standby_ready))
        compose.onNodeWithTag("voiceTextInput").assertIsEnabled().performTextReplacement("Send while on standby")
        compose.onNodeWithTag("voiceTextSend").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("voiceStandbyHint").assertIsDisplayed()
        captureVoiceLive11UiScreenshot(compose, "standby-text.png")
        compose.onNodeWithTag("voiceTextSend").performClick()
        compose.runOnIdle {
            assertEquals(1, sent)
            assertEquals("Send while on standby", state.value.textDraft)
            assertEquals(21L, state.value.callGeneration)
            assertEquals(0, ended)
            state.value = state.value.copy(liveStandby = false)
        }
        compose.onNodeWithTag("voiceStandbyHint").assertDoesNotExist()
        compose.onNodeWithTag("voiceCallStatus").assertTextEquals(text(R.string.voice_listening_short))
        compose.onNodeWithTag("voiceTextInput").assertIsEnabled()
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, ended) }
    }

    @Test fun mutedStandbyExplainsUnmuteAndKeepsBothNativeCallControlsAvailable() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE,
            liveStandby = true, liveCommandsReady = true, muted = true))
        var muteActions = 0
        var endActions = 0
        compose.setContent { MaterialTheme {
            VoiceCallSurface(state.value, VoiceSetupState(),
                onMute = { muteActions++; state.value = state.value.copy(muted = !state.value.muted) },
                onEnd = { endActions++ }, modifier = Modifier.width(360.dp).height(420.dp))
        } }
        compose.onNodeWithTag("voiceCallStatus").assertTextEquals(text(R.string.voice_muted))
        compose.onNodeWithTag("voiceStandbyHint").assertIsDisplayed().assertTextEquals(text(R.string.voice_standby_muted))
        compose.onNodeWithTag("voiceCompactMute").assertIsDisplayed().assertIsEnabled()
            .assertContentDescriptionEquals(text(R.string.voice_unmute)).performClick()
        compose.onNodeWithTag("voiceCallStatus").assertTextEquals(text(R.string.voice_standby_short))
        compose.onNodeWithTag("voiceStandbyHint").assertTextEquals(text(R.string.voice_standby_ready))
        compose.onNodeWithTag("voiceCompactMute").assertContentDescriptionEquals(text(R.string.voice_mute))
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled()
            .assertContentDescriptionEquals(text(R.string.voice_end)).performClick()
        compose.runOnIdle { assertEquals(1, muteActions); assertEquals(1, endActions) }
    }
}
