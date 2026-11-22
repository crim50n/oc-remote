package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceOptions
import dev.minios.ocremote.data.voice.VoiceOption
import dev.minios.ocremote.ui.screens.server.VoicePreviewPicker
import dev.minios.ocremote.ui.screens.server.VoiceSamplePlayback
import dev.minios.ocremote.ui.screens.server.VoiceSampleStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Tests clicks and lifecycle with a fake audio output: no network, microphone or API key. */
@RunWith(AndroidJUnit4::class)
class VoicePreviewPickerUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class FakePlayer : VoiceSamplePlayback {
        private val mutable = MutableStateFlow(VoiceSampleStatus())
        override val status: StateFlow<VoiceSampleStatus> = mutable
        val started = mutableListOf<String>()
        var stopped = 0
        var closed = 0
        override fun toggle(voice: VoiceOption) {
            if (mutable.value.voiceId == voice.id) {
                stop()
            } else {
                started += voice.id
                mutable.value = VoiceSampleStatus(voiceId = voice.id)
            }
        }
        override fun stop() {
            stopped++
            mutable.value = VoiceSampleStatus()
        }
        override fun close() {
            closed++
            stop()
        }
    }

    @Test fun previewAndSelectionAreIndependentAndClosingReleasesPlayback() {
        val fake = FakePlayer()
        val choices = VoiceOptions.SUPPORTED_VOICES
        val selected = mutableStateOf("marin")
        val visible = mutableStateOf(true)
        var selections = 0
        compose.setContent { MaterialTheme {
            if (visible.value) VoicePreviewPicker(selected.value, choices,
                onSelect = { selections++; selected.value = it; visible.value = false },
                onDismiss = { visible.value = false }, playback = fake)
        } }
        compose.onNodeWithTag("voicePreview_marin").assertIsNotEnabled()
        compose.onNodeWithTag("voiceSettingsChoices").performScrollToNode(hasTestTag("voicePreview_gleam"))
        compose.onNodeWithTag("voicePreview_gleam").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("gleam"), fake.started)
            assertEquals("marin", selected.value)
            assertEquals(0, selections)
        }
        compose.onNodeWithTag("voicePreview_gleam").performClick()
        compose.runOnIdle {
            assertNull(fake.status.value.voiceId)
            assertEquals(0, selections)
        }
        compose.onNodeWithTag("voicePreview_gleam").performClick()
        compose.onNodeWithTag("voiceChoice_gleam").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals("gleam", selected.value)
            assertEquals(1, selections)
            assertTrue(fake.stopped >= 2)
            assertEquals(1, fake.closed)
        }
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
    }

    @Test fun rowsShowPublishedMetadataAndUnavailableSamplesAreDisabled() {
        val fake = FakePlayer()
        compose.setContent { MaterialTheme {
            VoicePreviewPicker("gleam", VoiceOptions.SUPPORTED_VOICES,
                onSelect = {}, onDismiss = {}, playback = fake)
        } }
        compose.onNodeWithTag("voiceChoice_gleam").assertIsSelected()
        compose.onNodeWithText(compose.activity.getString(R.string.voice_sample_warm_conversational))
            .assertExists()
        compose.onNodeWithTag("voicePreview_gleam").assertIsEnabled()
        compose.onNodeWithTag("voiceSettingsChoices").performScrollToNode(hasTestTag("voicePreview_marin"))
        compose.onNodeWithTag("voicePreview_marin").assertIsNotEnabled()
        compose.onNodeWithTag("voiceChoice_marin")
            .assertTextContains(compose.activity.getString(R.string.voice_sample_details_missing))
        compose.runOnIdle { assertTrue(fake.started.isEmpty()) }
    }
}
