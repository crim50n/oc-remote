package dev.minios.ocremote.voice

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Real pointer hit paths over an application sibling; no call, network or microphone is created. */
class VoiceOrbDragUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun settle() { compose.mainClock.advanceTimeBy(1200); compose.waitForIdle() }
    private fun rootPoint(point: Offset) = point - compose.onRoot().fetchSemanticsNode().boundsInRoot.topLeft
    private fun orbCenter(tag: String = "voiceInAppOverlay") =
        rootPoint(compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.center)
    private fun dragTo(target: Offset, tag: String = "voiceInAppOverlay") {
        val start = orbCenter(tag)
        compose.onRoot().performTouchInput { down(start); moveTo(target, 300); up() }
        settle()
    }
    private fun capture(name: String) {
        val directory = File(compose.activity.cacheDir, "voice-orb-drag").also { it.mkdirs() }
        File(directory, name).outputStream().use {
            assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun floatingDragDoesNotClickAndOutsideCircleKeepsApplicationTapAndScroll() {
        compose.mainClock.autoAdvance = false
        val position = VoiceOrbPlacement().apply { bind("call-a") }
        val scroll = ScrollState(0)
        var appTaps = 0
        var opens = 0
        compose.setContent { OpenCodeTheme { Box(Modifier.size(400.dp, 740.dp)) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll).testTag("underlyingApp")) {
                repeat(40) { row ->
                    Box(Modifier.fillMaxWidth().height(56.dp).clickable { appTaps++ }) { Text("Application row $row") }
                }
            }
            VoiceFloatingOrb(VoiceUiState(phase = VoicePhase.ACTIVE), position, null, { opens++ })
        } } }
        settle()
        compose.onNodeWithTag("underlyingApp").performTouchInput { click(Offset(12f, 100f)) }
        compose.runOnIdle { assertEquals(1, appTaps); assertEquals(0, opens) }
        compose.onNodeWithTag("underlyingApp").performTouchInput {
            swipe(Offset(12f, height * 0.7f), Offset(12f, height * 0.3f), 400)
        }
        settle()
        compose.runOnIdle { assertTrue(scroll.value > 0) }
        val before = compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot
        val start = orbCenter()
        compose.onRoot().performTouchInput { down(start); moveBy(Offset(-60f, -70f), 140) }
        compose.mainClock.advanceTimeByFrame(); compose.waitForIdle()
        compose.onRoot().performTouchInput { moveBy(Offset(-30f, -40f), 140); up() }
        settle()
        val after = compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot
        assertEquals(before.center.x - 90f, after.center.x, 3f)
        assertEquals(before.center.y - 110f, after.center.y, 3f)
        compose.runOnIdle { assertEquals(1, appTaps); assertEquals(0, opens) }
        val movedCenter = orbCenter()
        compose.onRoot().performTouchInput { click(movedCenter) }
        compose.runOnIdle { assertEquals(1, opens); assertEquals(1, appTaps) }
        val outsideCircle = rootPoint(after.topLeft + Offset(2f, 2f))
        compose.onRoot().performTouchInput { click(outsideCircle) }
        compose.runOnIdle { assertEquals("The clipped square corner belongs to the app", 2, appTaps); assertEquals(1, opens) }
        capture("floating-drag-over-app.png")
    }

    @Test fun floatingPositionSurvivesReattachmentAndWindowShrinkInsideSafeBounds() {
        compose.mainClock.autoAdvance = false
        val position = VoiceOrbPlacement().apply { bind("call-a") }
        val compact = mutableStateOf(false)
        val visible = mutableStateOf(true)
        compose.setContent { OpenCodeTheme { Box(Modifier.size(
            if (compact.value) 320.dp else 400.dp, if (compact.value) 420.dp else 740.dp)) {
            if (visible.value) VoiceFloatingOrb(VoiceUiState(phase = VoicePhase.ACTIVE), position, null, {})
        } } }
        settle()
        dragTo(Offset(1f, 1f))
        compose.runOnIdle { assertEquals(Offset.Zero, position.normalized) }
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        dragTo(Offset(root.width - 1f, root.height - 1f))
        compose.runOnIdle { assertEquals(Offset(1f, 1f), position.normalized) }
        dragTo(orbCenter() + Offset(-100f, -150f))
        val stored = position.normalized
        val before = compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { visible.value = false }
        settle()
        compose.onNodeWithTag("voiceInAppOverlay").assertDoesNotExist()
        compose.runOnIdle { visible.value = true }
        settle()
        assertEquals(before, compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { compact.value = true }
        settle()
        val shrunk = compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot
        val surface = compose.onNodeWithTag("voiceFloatingOrbSurface").fetchSemanticsNode().boundsInRoot
        assertTrue(shrunk.left >= surface.left - 1f && shrunk.right <= surface.right + 1f)
        assertTrue(shrunk.top >= surface.top - 1f && shrunk.bottom <= surface.bottom + 1f)
        assertTrue(shrunk.center.y < before.center.y)
        compose.runOnIdle { assertEquals(stored, position.normalized); compact.value = false }
        settle()
        val restored = compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(restored.center.x - before.center.x) <= 1f)
        assertTrue(abs(restored.center.y - before.center.y) <= 1f)
        capture("floating-position-restored.png")
    }

    @Test fun floatingPositionSurvivesOpeningAndClosingExpandedTextControls() {
        compose.mainClock.autoAdvance = false
        val position = VoiceOrbPlacement().apply { bind("call-a") }
        val expanded = mutableStateOf(false)
        val state = mutableStateOf(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.ACTIVE))
        val setup = VoiceSetupState(preferencesLoaded = true, preferredModel = "gpt-live-1")
        compose.setContent { OpenCodeTheme(darkTheme = true) { Box(Modifier.size(400.dp, 740.dp)) {
            if (!expanded.value) VoiceFloatingOrb(state.value, position, null, { expanded.value = true })
            if (expanded.value) Dialog(onDismissRequest = { expanded.value = false }) {
                VoiceModalFrame { VoiceCallSurface(state.value, setup, onClose = { expanded.value = false }) }
            }
        } } }
        settle()
        dragTo(orbCenter() + Offset(-110f, -160f))
        val moved = compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("voiceInAppOverlay").performTouchInput { click(center) }
        settle()
        compose.onNodeWithTag("voiceModalPanel").assertIsDisplayed()
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick(); settle()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(transcript = listOf(
                VoiceTranscriptMessage(1, VoiceTranscriptRole.ASSISTANT, "The conversation continues.")))
        }
        settle()
        compose.onNodeWithTag("voiceCompactCollapse").performClick(); settle()
        assertEquals(moved, compose.onNodeWithTag("voiceInAppOverlay").fetchSemanticsNode().boundsInRoot)
        capture("floating-after-text-modal.png")
    }

    @Test fun floatingOrbExposesCallStateWithoutMovingOrLosingItsAccessibleAction() {
        compose.mainClock.autoAdvance = false
        val position = VoiceOrbPlacement().apply { bind("call-a") }
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE))
        val sound = MutableStateFlow(VoiceAudioLevels())
        var opened = 0
        compose.setContent { OpenCodeTheme(darkTheme = true, amoledDark = true) {
            androidx.compose.material3.Surface(Modifier.size(360.dp, 620.dp)) {
                VoiceFloatingOrb(state.value, position, sound, { opened++ })
            }
        } }
        settle()
        val orb = compose.onNodeWithTag("voiceInAppOverlay")
        val bounds = orb.fetchSemanticsNode().boundsInRoot
        fun check(label: Int, name: String) {
            settle()
            orb.assertHasClickAction().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                compose.activity.getString(label)))
            assertEquals(bounds, orb.fetchSemanticsNode().boundsInRoot)
            capture("floating-$name-amoled.png")
        }
        check(R.string.voice_listening_short, "listening")
        compose.runOnIdle { sound.value = VoiceAudioLevels(user = 0.72f) }
        check(R.string.voice_listening_short, "mic")
        compose.runOnIdle { sound.value = VoiceAudioLevels(user = 0.72f, assistant = 0.72f) }
        check(R.string.voice_speaking_short, "overlap")
        compose.runOnIdle { sound.value = VoiceAudioLevels(assistant = 0.72f) }
        check(R.string.voice_speaking_short, "speaking")
        compose.runOnIdle { state.value = state.value.copy(muted = true) }
        check(R.string.voice_speaking_short, "speaking-while-muted")
        compose.runOnIdle { sound.value = VoiceAudioLevels() }
        check(R.string.voice_muted, "muted")
        // Stale playout telemetry must not make standby look like an active response.
        compose.runOnIdle {
            state.value = state.value.copy(muted = false, liveStandby = true)
            sound.value = VoiceAudioLevels(assistant = 0.72f)
        }
        check(R.string.voice_standby_short, "standby")
        orb.performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }
}
