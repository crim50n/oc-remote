package dev.minios.ocremote.voice

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import android.view.KeyEvent
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceCatalogOrigin
import dev.minios.ocremote.data.voice.VoiceTranscriptMessage
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.data.voice.VoiceTranscriptOrigin
import dev.minios.ocremote.ui.screens.server.VoiceCallSurface
import dev.minios.ocremote.ui.screens.server.VoiceModelPicker
import dev.minios.ocremote.ui.screens.server.VoiceTextComposer
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import dev.minios.ocremote.ui.screens.server.VoiceSetupState
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Actual call composables, synthetic state; never starts capture or uses a provider account. */
@OptIn(ExperimentalTestApi::class)
class VoiceComposerDesktopTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = context.getString(id)
    private val setup = VoiceSetupState(sessionTitle = "OC Remote", preferredModel = "gpt-live-1",
        launch = VoiceSessionLaunch("server", "session", "/repo", null, 1, 0), preferencesLoaded = true,
        sessionNavigationAvailable = true)
    private val active = VoiceUiState(phase = VoicePhase.ACTIVE, selected = "gpt-live-1", muted = true,
        speakerAvailable = true, headphones = true)
    private fun capture(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.cacheDir, "voice-composer-desktop").also { it.mkdirs() }
        File(dir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun composerReplacesSessionButtonAndHeaderStillOpensOnlyTheLinkedChat() {
        var opens = 0
        var calls = 0
        compose.setContent { MaterialTheme { VoiceCallSurface(active, setup,
            onOpenSession = { opens++ }, onStart = { calls++ }, onEnd = { calls++ }) } }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithText(text(R.string.voice_message_session)).assertDoesNotExist()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
        compose.onNodeWithTag("voiceTextSend").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("voiceOpenCodingSession").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, opens); assertEquals(0, calls) }
        compose.onNodeWithTag("voiceCallElapsed").assertIsDisplayed()
    }

    @Test fun exactTypedMessageUsesAssistantSendOnlyAndSecondClickCannotDuplicateIt() {
        val state = mutableStateOf(active)
        val sent = mutableListOf<String>()
        var otherActions = 0
        compose.setContent { MaterialTheme { VoiceCallSurface(state.value, setup,
            onTextChanged = { state.value = state.value.copy(textDraft = it) },
            onSendText = {
                if (!state.value.textSending) {
                    sent += state.value.textDraft
                    state.value = state.value.copy(textDraft = "", textSending = true)
                }
            }, onOpenSession = { otherActions++ }, onMute = { otherActions++ }, onStart = { otherActions++ }) } }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        val exact = "Inspect A0042. Do not edit."
        compose.onNodeWithTag("voiceTextInput").performTextInput(exact)
        compose.onNodeWithTag("voiceTextSend").assertIsEnabled().performClick()
        compose.onNodeWithTag("voiceTextSend").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf(exact), sent)
            assertEquals(0, otherActions)
            assertTrue(state.value.muted)
            assertTrue(state.value.headphones)
        }
    }

    @Test fun explicitIdleSendStartsWithDraftButEditingAndTransitionsNeverSendByThemselves() {
        val state = mutableStateOf(VoiceUiState(credentialReady = true))
        val requestingPermission = mutableStateOf(false)
        var starts = 0
        var sends = 0
        val draftStarts = mutableListOf<String>()
        compose.setContent { MaterialTheme { VoiceCallSurface(state.value, setup,
            canStart = state.value.phase == VoicePhase.IDLE && !requestingPermission.value,
            pendingStart = requestingPermission.value,
            onTextChanged = { state.value = state.value.copy(textDraft = it) },
            onSendText = { sends++ }, onStart = { starts++ }, onStartWithText = {
                draftStarts += state.value.textDraft
                requestingPermission.value = true
            }) } }
        val input = compose.onNodeWithTag("voiceTextInput")
        val send = compose.onNodeWithTag("voiceTextSend")
        val messages = compose.onNodeWithTag("voiceCompactOpenConversation")
        input.assertDoesNotExist()
        messages.assertIsEnabled().performClick()
        compose.onNodeWithText(text(R.string.voice_text_start_hint), substring = true).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_text_start_standby_hint), substring = true).assertDoesNotExist()
        send.assertIsDisplayed().assertIsNotEnabled()
        input.assertIsEnabled().performTextInput("First draft")
        compose.runOnIdle { assertTrue(draftStarts.isEmpty()); assertEquals(0, starts + sends) }
        send.assertContentDescriptionEquals(text(R.string.voice_text_start_send)).assertIsEnabled().performClick()
        send.assertIsNotEnabled()
        input.assertIsNotEnabled().assertTextContains("First draft")
        compose.runOnIdle {
            assertEquals(listOf("First draft"), draftStarts)
            requestingPermission.value = false
            state.value = state.value.copy(phase = VoicePhase.LOADING)
        }
        input.assertIsDisplayed().assertIsNotEnabled()
        send.assertIsNotEnabled()
        for (phase in listOf(VoicePhase.CONNECTING, VoicePhase.STOPPING)) {
            compose.runOnIdle { state.value = state.value.copy(phase = phase) }
            compose.onNodeWithTag("voiceTextComposer").assertDoesNotExist()
            input.assertDoesNotExist()
            send.assertDoesNotExist()
            compose.onNodeWithTag("voiceCallControls").assertIsDisplayed()
        }
        compose.onNodeWithText(text(R.string.voice_text_start_hint), substring = true).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, starts); assertEquals(0, sends)
            state.value = state.value.copy(phase = VoicePhase.ACTIVE)
        }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        input.assertIsEnabled().performTextReplacement("Active draft")
        send.assertContentDescriptionEquals(text(R.string.voice_text_send)).assertIsEnabled()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.STOPPING) }
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
        compose.onNodeWithTag("voiceTextSend").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("Active draft", state.value.textDraft)
            assertEquals(0, starts); assertEquals(0, sends)
            state.value = state.value.copy(phase = VoicePhase.IDLE)
        }
        input.assertDoesNotExist()
        messages.performClick()
        input.assertIsEnabled().assertTextContains("Active draft")
        send.assertContentDescriptionEquals(text(R.string.voice_text_start_send)).assertIsEnabled()
    }

    @Test fun textModeReservesNoSpaceUntilExplicitExpansionAndReleasesItOnCollapse() {
        val state = mutableStateOf(VoiceUiState())
        compose.setContent { MaterialTheme { Box(Modifier.size(360.dp, 640.dp)) {
            VoiceCallSurface(state.value, setup)
        } } }
        val panel = compose.onNodeWithTag("voiceCompactCallPanel")
        val compact = panel.getUnclippedBoundsInRoot()
        compose.onNodeWithTag("voiceTextComposer").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.ACTIVE) }
        compose.onNodeWithTag("voiceTextComposer").assertDoesNotExist()
        assertEquals(compact, panel.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed().assertIsEnabled()
        assertTrue(panel.getUnclippedBoundsInRoot().bottom > compact.bottom)
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceTextComposer").assertDoesNotExist()
        assertEquals(compact, panel.getUnclippedBoundsInRoot())
    }

    @Test fun wideConfiguredPreCallShowsOneComposerAndSelectedAudioControlsInAmoled() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                OpenCodeTheme(darkTheme = true, amoledDark = true) { Surface {
                    Box(Modifier.widthIn(max = 560.dp).fillMaxWidth()) {
                        VoiceCallSurface(VoiceUiState(credentialReady = true, muted = true, speaker = true,
                            textDraft = "Check the latest test result."), setup, canStart = true)
                    }
                } }
            }
        }
        compose.onAllNodesWithTag("voiceTextComposer").assertCountEquals(0)
        compose.onNodeWithTag("voiceCompactMute").assertIsDisplayed().assertIsEnabled().assertIsOn()
        compose.onNodeWithTag("voiceCompactSpeaker").assertIsDisplayed().assertIsEnabled().assertIsOn()
        capture("pre-call-compact-amoled.png")
        compose.onNodeWithTag("voiceCompactOpenConversation").assertIsEnabled().performClick()
        compose.onAllNodesWithTag("voiceTextComposer").assertCountEquals(1)
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("voiceTextSend").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(text(R.string.voice_text_start_hint), substring = true).assertDoesNotExist()
        val panel = compose.onNodeWithTag("voiceCompactCallPanel").getUnclippedBoundsInRoot()
        val controls = compose.onNodeWithTag("voiceCallControls").getUnclippedBoundsInRoot()
        assertEquals((panel.left + panel.right) / 2f, (controls.left + controls.right) / 2f)
        capture("pre-call-controls-amoled.png")
        compose.onNodeWithTag("voiceCompactOpenConversation")
            .assertContentDescriptionEquals(text(R.string.chat_collapse)).performClick()
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
    }

    @Test fun enterSendsOnceWhileShiftEnterKeepsMultilineDraft() {
        val state = mutableStateOf(active)
        val sent = mutableListOf<String>()
        compose.setContent { MaterialTheme { Surface { VoiceTextComposer(state.value,
            { state.value = state.value.copy(textDraft = it) }, {
                sent += state.value.textDraft
                state.value = state.value.copy(textDraft = "", textSending = true)
            }) } } }
        val input = compose.onNodeWithTag("voiceTextInput")
        // Use native typing throughout this physical-keyboard test. Mixing semantic IME
        // input with hardware keys lets Gboard recompose the final word asynchronously.
        hardwareFocus(input)
        nativeType("First line")
        compose.runOnIdle { assertEquals("First line", state.value.textDraft) }
        nativeKey(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN, modifiers = KeyEvent.META_SHIFT_ON)
        nativeKey(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP, modifiers = KeyEvent.META_SHIFT_ON)
        compose.runOnIdle {
            assertEquals("Shift+Enter inserts one newline at the caret", "First line\n", state.value.textDraft)
            assertTrue("Shift+Enter must not send", sent.isEmpty())
        }
        nativeType("Second line")
        input.assertIsFocused()
        nativeKey(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        nativeKey(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals("Native Enter; remaining draft=" + state.value.textDraft.replace("\n", "\\n"),
                listOf("First line\nSecond line"), sent)
        }
        nativeKey(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN, repeat = 1)
        nativeKey(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals(1, sent.size)
            state.value = state.value.copy(textSending = false)
        }
        nativeType("Explicit IME send")
        input.performImeAction()
        compose.runOnIdle { assertEquals(listOf("First line\nSecond line", "Explicit IME send"), sent) }
    }

    private fun nativeType(text: String) {
        val events = requireNotNull(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray()))
        for (event in events) {
            compose.runOnUiThread {
                assertTrue(compose.activity.window.decorView.hasWindowFocus())
                compose.activity.window.decorView.dispatchKeyEvent(event)
            }
            compose.waitForIdle()
        }
    }

    private fun hardwareFocus(input: SemanticsNodeInteraction) {
        input.performClick()
        val view = compose.activity.window.decorView
        var hiddenSince = 0L
        compose.waitUntil(15_000) {
            compose.runOnUiThread {
                val now = SystemClock.uptimeMillis()
                if (ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
                    hiddenSince = 0L
                    ViewCompat.getWindowInsetsController(view)?.hide(WindowInsetsCompat.Type.ime())
                    false
                } else if (!view.hasWindowFocus()) { hiddenSince = 0L; false }
                else {
                    if (hiddenSince == 0L) hiddenSince = now
                    now - hiddenSince >= 600
                }
            }
        }
        compose.runOnUiThread {
            val focused = requireNotNull(view.findFocus())
            assertTrue(requireNotNull(focused.onCreateInputConnection(EditorInfo())).finishComposingText())
        }
        compose.waitForIdle()
        input.assertIsFocused()
    }

    private val keyDownTimes = mutableMapOf<Int, Long>()
    private fun nativeKey(code: Int, action: Int, repeat: Int = 0, modifiers: Int = 0) {
        val now = SystemClock.uptimeMillis()
        val down = if (action == KeyEvent.ACTION_DOWN && repeat == 0) now.also { keyDownTimes[code] = it }
            else keyDownTimes[code] ?: now
        assertTrue(compose.runOnUiThread { compose.activity.window.decorView.hasWindowFocus() })
        // Dispatch at the native app boundary, as the existing HardwareSubmit tests do.
        // The system IME may consume hardware Enter to commit a candidate before the app.
        compose.runOnUiThread {
            compose.activity.window.decorView.dispatchKeyEvent(KeyEvent(down, now, action, code, repeat,
                modifiers, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        }
        if (action == KeyEvent.ACTION_UP) keyDownTimes.remove(code)
        compose.waitForIdle()
    }

    @Test fun wideShortLayoutKeepsConversationBetweenCompactControlsAndComposer() {
        compose.mainClock.autoAdvance = false
        val messages = listOf(VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Inspect the selected session", VoiceTranscriptOrigin.TEXT),
            VoiceTranscriptMessage(2, VoiceTranscriptRole.ASSISTANT, "Hidden backend result", VoiceTranscriptOrigin.TEXT),
            VoiceTranscriptMessage(3, VoiceTranscriptRole.ASSISTANT, "The conversational assistant replies."))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Box(Modifier.fillMaxWidth().height(400.dp)) {
                        VoiceCallSurface(active.copy(transcript = messages, textSentCount = 1), setup)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1200)
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.mainClock.advanceTimeBy(1200)
        val orb = compose.onNodeWithTag("voiceCallOrb", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val transcript = compose.onNodeWithTag("voiceTranscriptViewport").getUnclippedBoundsInRoot()
        val composer = compose.onNodeWithTag("voiceTextComposer").getUnclippedBoundsInRoot()
        assertEquals("The call keeps its compact orb", 56.dp, orb.right - orb.left)
        assertTrue("The transcript has its own bounded region below the controls", transcript.top >= orb.bottom &&
            transcript.bottom <= composer.top)
        compose.onNodeWithText("The conversational assistant replies.").performScrollTo().assertIsDisplayed()
        val reply = compose.onNodeWithText("The conversational assistant replies.").getUnclippedBoundsInRoot()
        assertTrue("Scrollable bottom inset keeps actual messages above the composer", reply.bottom <= composer.top)
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.voice_end)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_transcript_text_assistant)).assertDoesNotExist()
        compose.onNodeWithText("Hidden backend result").assertDoesNotExist()
        capture("wide-short-dark.png")
    }

    @Test fun typedReplyIsVisibleInTheSameRoleTranscriptWithoutASecondSession() {
        val messages = listOf(VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Exact typed question", VoiceTranscriptOrigin.TEXT),
            VoiceTranscriptMessage(2, VoiceTranscriptRole.ASSISTANT, "Hidden backend answer", VoiceTranscriptOrigin.TEXT),
            VoiceTranscriptMessage(3, VoiceTranscriptRole.ASSISTANT, "Actual conversational answer"))
        compose.setContent { MaterialTheme { VoiceCallSurface(active.copy(transcript = messages, textSentCount = 1), setup) } }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithText("Exact typed question").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Hidden backend answer").assertDoesNotExist()
        compose.onNodeWithText("Actual conversational answer").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
        capture("typed-conversation.png")
    }

    @Test fun modelPickerKeepsAccessStatusWithoutHelpActionOrDialog() {
        var changes = 0
        val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true,
            catalogOrigin = VoiceCatalogOrigin.IMPLEMENTED_PHONE_ROUTE)
        compose.setContent { MaterialTheme { Column {
            VoiceModelPicker(VoiceUiState(loaded = true, selected = model.model, models = listOf(model)), { changes++ })
        } } }
        compose.onNodeWithText("gpt-live-1").performClick()
        compose.onNodeWithText(text(R.string.voice_model_eligibility_unknown)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_model_check_help)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_model_check_instructions)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.close)).performClick()
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.onNodeWithText("gpt-live-1").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, changes) }
    }
}
