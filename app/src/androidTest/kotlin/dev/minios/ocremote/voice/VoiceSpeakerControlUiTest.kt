package dev.minios.ocremote.voice

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.screens.server.VoiceCallSurface
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceSetupState
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Synthetic observed routes only; never opens audio, grants permission or contacts providers. */
class VoiceSpeakerControlUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val setup = VoiceSetupState(preferencesLoaded = true, preferredModel = "gpt-live-1")
    private fun speaker(id: Int) = compose.onNodeWithContentDescription(context.getString(id))

    @Test fun iconOnlySpeakerUsesObservedCheckedAndSelectedStateWithoutTouchingOtherControls() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, speakerAvailable = true))
        var speakers = 0
        var mutes = 0
        var ends = 0
        compose.setContent {
            MaterialTheme {
                VoiceCallSurface(state.value, setup, onSpeaker = { speakers++ },
                    onMute = { mutes++ }, onEnd = { ends++ })
            }
        }
        speaker(R.string.voice_speaker_on).assertIsDisplayed().assertIsEnabled()
            .assertIsOff().assertIsNotSelected().assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
            .performClick()
        compose.runOnIdle { assertEquals(1, speakers) }
        // Clicking requests a route. Only the platform observation changes the selected state.
        speaker(R.string.voice_speaker_on).assertIsOff().assertIsNotSelected()
        compose.onNodeWithText(context.getString(R.string.voice_speaker_on)).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(speaker = true) }
        speaker(R.string.voice_speaker_off).assertIsOn().assertIsSelected().performClick()
        compose.runOnIdle {
            assertEquals(2, speakers)
            assertEquals(0, mutes)
            assertEquals(0, ends)
        }
        compose.onNodeWithContentDescription(context.getString(R.string.voice_mute)).assertIsEnabled().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.voice_end)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, mutes); assertEquals(1, ends) }
    }

    @Test fun unavailableTabletOrLegacyExternalRouteKeepsObservedStateButDisablesSwitching() {
        compose.setContent {
            MaterialTheme {
                VoiceCallSurface(VoiceUiState(phase = VoicePhase.ACTIVE, speaker = true,
                    speakerAvailable = false), setup)
            }
        }
        speaker(R.string.voice_speaker_unavailable).assertIsDisplayed().assertIsNotEnabled()
            .assertIsOn().assertIsSelected()
    }

    @Test fun preCallSelectionIsEnabledButConnectingAndStoppingCannotSwitchLiveRoutes() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.CONNECTING, speakerAvailable = true))
        compose.setContent { MaterialTheme { VoiceCallSurface(state.value, setup) } }
        speaker(R.string.voice_speaker_on).assertIsNotEnabled()
        compose.onNodeWithTag("voiceCompactMute").assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.ACTIVE) }
        speaker(R.string.voice_speaker_on).assertIsEnabled()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.STOPPING) }
        speaker(R.string.voice_speaker_on).assertIsNotEnabled()
        compose.onNodeWithTag("voiceCompactMute").assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.IDLE, speakerAvailable = false) }
        speaker(R.string.voice_speaker_on).assertIsEnabled()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.LOADING) }
        speaker(R.string.voice_speaker_on).assertIsEnabled()
        compose.onNodeWithTag("voiceCompactMute").assertIsEnabled()
    }
    @Test fun idleSpeakerCanBeSelectedBeforeStartWithoutTriggeringAnyCallAction() {
        val state = mutableStateOf(VoiceUiState())
        var starts = 0
        var otherActions = 0
        var startWithSpeaker: Boolean? = null
        compose.setContent { MaterialTheme { Surface {
            VoiceCallSurface(state.value, setup, canStart = true,
                onSpeaker = { state.value = state.value.copy(speaker = !state.value.speaker) },
                onStart = { starts++; startWithSpeaker = state.value.speaker },
                onMute = { otherActions++ }, onEnd = { otherActions++ })
        } } }
        speaker(R.string.voice_speaker_on).assertIsDisplayed().assertIsEnabled().assertIsOff().performClick()
        speaker(R.string.voice_speaker_off).assertIsEnabled().assertIsOn().assertIsSelected()
        compose.runOnIdle { assertEquals(0, starts); assertEquals(0, otherActions) }
        capture("speaker-before-call.png")
        compose.onNodeWithContentDescription(context.getString(R.string.voice_start)).performClick()
        compose.runOnIdle { assertEquals(1, starts); assertEquals(true, startWithSpeaker) }
    }

    @Test fun compactStatusShowsListeningMuteAndErrorsWithoutLosingAccessibility() {
        val config = android.content.res.Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale.forLanguageTag("ru"))
        }
        val localized = context.createConfigurationContext(config)
        fun label(id: Int) = localized.getString(id)
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, selected = "gpt-live-1"))
        val dark = mutableStateOf(false)
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalContext provides localized,
                androidx.compose.ui.platform.LocalConfiguration provides config,
            ) { MaterialTheme(colorScheme = if (dark.value) darkColorScheme() else lightColorScheme()) { Surface {
                VoiceCallSurface(state.value, setup.copy(sessionTitle = "OC Remote"))
            } } }
        }
        compose.onNodeWithText(label(R.string.voice_active)).assertDoesNotExist()
        compose.onNodeWithTag("voiceCallElapsed").assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.voice_mute)).assertIsEnabled()
        compose.runOnIdle { state.value = state.value.copy(muted = true) }
        compose.onNodeWithText(label(R.string.voice_muted)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.voice_unmute)).assertIsEnabled()
        compose.onNodeWithContentDescription(label(R.string.voice_end)).assert(
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
                label(R.string.voice_muted)))
        capture("muted-light.png")
        compose.runOnIdle { dark.value = true }
        capture("muted-dark.png")
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.CONNECTING) }
        compose.onNodeWithText(label(R.string.voice_connecting)).assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactEnd").assert(
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
                label(R.string.voice_connecting)))
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.ACTIVE, playbackLimited = true) }
        compose.onNodeWithText(label(R.string.voice_playback_limited_short)).assertIsDisplayed()
        compose.onNodeWithTag("voiceCallElapsed").assertIsDisplayed()
        compose.onNodeWithTag("voiceCallErrorSummary").performClick()
        compose.onNodeWithText(label(R.string.voice_playback_limited)).assertIsDisplayed()
    }

    private fun capture(name: String) {
        val folder = java.io.File(context.cacheDir, "voice-call-controls").also { it.mkdirs() }
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File(folder, name).outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun headsetRouteIsVisibleAndSpeakerToggleDoesNotAffectMicrophoneOrCall() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, speakerAvailable = true,
            headphones = true, muted = true))
        var requests = 0
        var other = 0
        compose.setContent { MaterialTheme { Surface {
            VoiceCallSurface(state.value, setup, onSpeaker = { requests++ },
                onMute = { other++ }, onEnd = { other++ })
        } } }
        speaker(R.string.voice_speaker_on).assertIsEnabled().assertIsOff().assert(
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
                context.getString(R.string.voice_audio_headphones)))
        speaker(R.string.voice_speaker_on).performClick()
        compose.runOnIdle { state.value = state.value.copy(headphones = false, speaker = true) }
        speaker(R.string.voice_speaker_off).assertIsOn().performClick()
        compose.runOnIdle { state.value = state.value.copy(headphones = true, speaker = false) }
        speaker(R.string.voice_speaker_on).assertIsOff()
        compose.onNodeWithContentDescription(context.getString(R.string.voice_unmute)).assertIsEnabled()
        compose.runOnIdle { assertEquals(2, requests); assertEquals(0, other) }
        capture("headphones-active.png")
    }

}
