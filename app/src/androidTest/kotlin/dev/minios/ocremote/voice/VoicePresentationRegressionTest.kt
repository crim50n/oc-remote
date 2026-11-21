package dev.minios.ocremote.voice

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Initial production states and actual renderer; no audio, model requests or phone actions. */
class VoicePresentationRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val setup = VoiceSetupState(sessionTitle = "OC Remote", preferredModel = "gpt-live-1",
        preferencesLoaded = true, launch = VoiceSessionLaunch("server", "session", "/repo", null, 1, 0))
    private fun settle() { compose.mainClock.advanceTimeBy(1200); compose.waitForIdle() }
    private fun capture(name: String) {
        val dir = File(compose.activity.cacheDir, "voice-point-orb").also { it.mkdirs() }
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun assertHero() {
        val orb = compose.onNodeWithTag("voiceOrbPosition").getUnclippedBoundsInRoot()
        assertTrue("Untouched initial sphere must be large: $orb", orb.right - orb.left > 200.dp)
        compose.onNodeWithTag("voiceTranscriptViewport").assertDoesNotExist()
    }

    @Test fun transientInitializationProblemCannotCollapseAnUntouchedIdleOrb() {
        compose.mainClock.autoAdvance = false
        val state = mutableStateOf(VoiceUiState(loaded = true, phase = VoicePhase.LOADING))
        compose.setContent { OpenCodeTheme(darkTheme = true) { Box(Modifier.size(360.dp, 740.dp)) {
            VoiceCallSurface(state.value, setup)
        } } }
        settle()
        compose.runOnIdle { state.value = state.value.copy(selected = "gpt-live-1", phase = VoicePhase.IDLE) }
        settle()
        capture("fresh-idle.png")
        assertHero()
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
    }

    @Test fun restoredTextCounterAndHistoryDoNotRevealAnUntouchedCall() {
        compose.mainClock.autoAdvance = false
        compose.setContent { OpenCodeTheme { Box(Modifier.size(360.dp, 740.dp)) {
            VoiceCallSurface(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.ACTIVE, textSentCount = 3,
                transcript = listOf(VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Previous typed question", VoiceTranscriptOrigin.TEXT))), setup)
        } } }
        settle()
        assertHero()
    }

    @Test fun idleOrbAnimatesWithoutStartingAudio() {
        compose.mainClock.autoAdvance = false
        compose.setContent { OpenCodeTheme(darkTheme = true) {
            VoiceCallOrb(VoicePhase.IDLE, false, Modifier.size(240.dp).testTag("idleOrb"))
        } }
        settle()
        fun points(): List<Color> {
            val pixels = compose.onNodeWithTag("idleOrb", useUnmergedTree = true).captureToImage().toPixelMap()
            return buildList { for (y in 10..40) for (x in 10..40)
                add(pixels[pixels.width * x / 50, pixels.height * y / 50]) }
        }
        // Compare actual pixels, not Bitmap identity/configuration.
        points()
        compose.mainClock.advanceTimeBy(300)
        val first = points()
        compose.mainClock.advanceTimeBy(1600)
        assertNotEquals("The visible sphere must keep a quiet internal animation before Start", first, points())
    }

    @Test fun newSessionCannotInheritAnotherSessionsExpandedOrb() {
        compose.mainClock.autoAdvance = false
        val scope = mutableStateOf(setup)
        val state = mutableStateOf(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.ACTIVE,
            textSentCount = 1, transcript = listOf(VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "first"))))
        compose.setContent { OpenCodeTheme { Box(Modifier.size(360.dp, 740.dp)) {
            VoiceCallSurface(state.value, scope.value)
        } } }
        settle(); assertHero()
        compose.onNodeWithTag("voiceOrbPosition").performClick(); settle()
        compose.onNodeWithTag("voiceTranscriptViewport").assertIsDisplayed()
        compose.runOnIdle {
            scope.value = setup.copy(launch = setup.launch!!.copy(sessionId = "second"))
            state.value = VoiceUiState(selected = "gpt-live-1")
        }
        settle()
        assertHero()
    }
    @Test fun downwardHeroDragIsBlockedAndSmallOrbCannotDescendBelowHeroCenter() {
        compose.mainClock.autoAdvance = false
        compose.setContent { OpenCodeTheme(darkTheme = true) { Box(Modifier.size(360.dp, 740.dp)) {
            VoiceCallSurface(VoiceUiState(selected = "gpt-live-1"), setup)
        } } }
        settle()
        val orb = compose.onNodeWithTag("voiceOrbPosition")
        val original = orb.getUnclippedBoundsInRoot()
        val surface = compose.onNodeWithTag("voiceOrbGestureSurface")
        fun center() = orb.fetchSemanticsNode().boundsInRoot.center - surface.fetchSemanticsNode().boundsInRoot.topLeft
        surface.performTouchInput { down(center()); moveBy(Offset(0f, 100f), 80) }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("No downward travel even while held", original, orb.getUnclippedBoundsInRoot())
        surface.performTouchInput { moveBy(Offset(0f, 600f), 300); up() }; settle()
        assertEquals(original, orb.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("voiceTranscriptViewport").assertDoesNotExist()
        surface.performTouchInput { down(center()); moveBy(Offset(0f, -600f), 400); up() }; settle()
        assertTrue(orb.getUnclippedBoundsInRoot().right - orb.getUnclippedBoundsInRoot().left <= 81.dp)
        surface.performTouchInput { down(center()); moveBy(Offset(0f, 800f), 450); up() }; settle()
        val moved = orb.getUnclippedBoundsInRoot()
        assertTrue("Free small orb remains small", moved.right - moved.left <= 81.dp)
        assertTrue("Free placement cannot descend below the original hero center",
            (moved.top + moved.bottom) / 2f <= (original.top + original.bottom) / 2f + 1.dp)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(); assertHero()
        capture("no-downward-dock.png")
    }

    @Test fun voiceTurnsPreservePlacementAndOnlySentTextRevealsAutomatically() {
        compose.mainClock.autoAdvance = false
        val state = mutableStateOf(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.ACTIVE))
        compose.setContent { OpenCodeTheme(darkTheme = true) { Box(Modifier.size(360.dp, 740.dp)) {
            VoiceCallSurface(state.value, setup)
        } } }
        settle(); assertHero()
        compose.runOnIdle { state.value = state.value.copy(transcript = listOf(
            VoiceTranscriptMessage(1, VoiceTranscriptRole.ASSISTANT, "Private reasoning", VoiceTranscriptOrigin.TEXT))) }
        settle(); assertHero()
        compose.runOnIdle { state.value = state.value.copy(transcript = state.value.transcript +
            VoiceTranscriptMessage(2, VoiceTranscriptRole.USER, "Проверь проект")) }
        settle(); assertHero()
        compose.runOnIdle { state.value = state.value.copy(transcript = state.value.transcript +
            VoiceTranscriptMessage(3, VoiceTranscriptRole.ASSISTANT, "Проверяю текущую сессию.")) }
        settle(); assertHero()
        compose.onNodeWithTag("voiceOrbPosition").performClick(); settle()
        compose.onAllNodesWithTag("voiceTranscriptViewport").assertCountEquals(1)
        compose.onNodeWithText("Private reasoning").assertDoesNotExist()
        compose.onNodeWithText("Проверь проект").assertIsDisplayed()
        val orb = compose.onNodeWithTag("voiceOrbPosition")
        val expanded = orb.getUnclippedBoundsInRoot()
        compose.runOnIdle { state.value = state.value.copy(transcript = state.value.transcript +
            VoiceTranscriptMessage(4, VoiceTranscriptRole.ASSISTANT, "Готово.")) }
        settle(); assertEquals(expanded, orb.getUnclippedBoundsInRoot())
        capture("voice-manually-revealed.png")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(); assertHero()
        compose.runOnIdle { state.value = state.value.copy(transcript = state.value.transcript +
            VoiceTranscriptMessage(5, VoiceTranscriptRole.USER, "Продолжим голосом")) }
        settle(); assertHero()
        compose.runOnIdle { state.value = state.value.copy(textSentCount = 1, transcript = state.value.transcript +
            VoiceTranscriptMessage(6, VoiceTranscriptRole.USER, "Теперь текстом", VoiceTranscriptOrigin.TEXT)) }
        settle()
        compose.onAllNodesWithTag("voiceTranscriptViewport").assertCountEquals(1)
        compose.onNodeWithText("Теперь текстом").performScrollTo().assertIsDisplayed()
        capture("text-send-revealed.png")
    }

    @Test fun newCallGenerationResetsPreviousPresentationWithoutChangingInputPermissions() {
        compose.mainClock.autoAdvance = false
        val state = mutableStateOf(VoiceUiState(selected = "gpt-live-1"))
        compose.setContent { OpenCodeTheme { Box(Modifier.size(360.dp, 740.dp)) {
            VoiceCallSurface(state.value, setup)
        } } }
        settle()
        compose.onNodeWithTag("voiceOrbPosition").performClick(); settle()
        compose.onNodeWithTag("voiceTranscriptViewport").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.CONNECTING, callGeneration = 1) }
        settle(); assertHero()
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.ACTIVE) }
        settle(); assertHero()
        compose.onNodeWithTag("voiceTextInput").assertIsEnabled()
    }

    @Test fun visibleErrorDoesNotReplaceTheHeroWithAnEmptyConversation() {
        compose.mainClock.autoAdvance = false
        val state = mutableStateOf(VoiceUiState(selected = "gpt-live-1", error = VoiceFailure.Reason.CONNECTION))
        compose.setContent { OpenCodeTheme { Box(Modifier.size(360.dp, 740.dp)) {
            VoiceCallSurface(state.value, setup)
        } } }
        settle()
        assertHero()
        compose.onNodeWithTag("voiceCallNotice").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(error = null) }
        settle(); assertHero()
        compose.onNodeWithTag("voiceCallNotice").assertDoesNotExist()
    }

}
