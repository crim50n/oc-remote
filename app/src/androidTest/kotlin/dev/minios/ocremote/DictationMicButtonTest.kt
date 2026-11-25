package dev.minios.ocremote

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.ui.screens.chat.ComposerDictation
import dev.minios.ocremote.ui.screens.chat.composerAction
import dev.minios.ocremote.ui.screens.chat.composerSendEnabled
import dev.minios.ocremote.ui.screens.chat.DictationBackend
import dev.minios.ocremote.ui.screens.chat.DictationMicButton
import dev.minios.ocremote.ui.screens.chat.DictationPhase
import dev.minios.ocremote.ui.screens.chat.insertDictation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.SendHorizontal

/** Real pointer/semantics wiring, fake recognition only: no permission/service/microphone use. */
class DictationMicButtonTest {
    @get:Rule val compose = createComposeRule()
    private fun text(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
    private fun mic() = compose.onNodeWithContentDescription(text(R.string.dictation_hold_to_record))
    private fun toggleMic() = compose.onNodeWithContentDescription(text(R.string.dictation_tap_to_record))

    private class Fixture {
        class Backend : DictationBackend {
            lateinit var listener: DictationBackend.Listener
            var stops = 0
            var closes = 0
            var listenImmediately = true
            override fun start(listener: DictationBackend.Listener) {
                this.listener = listener
                if (listenImmediately) listener.listening()
            }
            override fun stop() { stops++ }
            override fun close() { closes++ }
        }
        val backends = mutableListOf<Backend>()
        var listenImmediately = true
        var draft by mutableStateOf(TextFieldValue("before after", TextRange(7)))
        var commits = 0
        var sends = 0
        val controller = ComposerDictation(
            "session", { true },
            { Backend().also { it.listenImmediately = listenImmediately; backends += it } }, { true },
            { commits++; draft = insertDictation(draft, it) },
            { throw AssertionError(it) },
        )
        fun start(): Long? {
            val ticket = controller.requestPermission() ?: return null
            controller.permissionResult(ticket, true)
            return ticket
        }
    }

    private fun content(
        f: Fixture,
        enabled: () -> Boolean = { true },
        visible: () -> Boolean = { true },
        showPrimaryAction: Boolean = false,
        hasAttachments: () -> Boolean = { false },
        toggleMode: Boolean = false,
        moveMicDuringHold: Boolean = false,
    ) {
        compose.setContent {
            MaterialTheme {
                if (visible()) {
                    val state by f.controller.state.collectAsState()
                    var held by remember { mutableStateOf(false) }
                    val action = composerAction(false, false, f.draft.text.isNotBlank() || hasAttachments(), false)
                    Row(Modifier.offset(y = if (moveMicDuringHold && held) 144.dp else 0.dp)) {
                        DictationMicButton(
                            state = state,
                            enabled = enabled(),
                            toggleMode = toggleMode,
                            readState = { f.controller.state.value },
                            onStart = f::start,
                            onRelease = {
                                if (it == f.controller.state.value.generation) f.controller.stop()
                            },
                            onCancel = {
                                if (it == f.controller.state.value.generation) f.controller.cancel()
                            },
                            onActivate = {
                                if (f.controller.state.value.phase == DictationPhase.IDLE) f.start() != null
                                else { f.controller.stop(); true }
                            },
                            onAccessibilityCancel = { f.controller.cancel(); true },
                            onHoldChange = { held = it },
                        )
                        if (showPrimaryAction) {
                            IconButton(
                                onClick = { f.sends++ },
                                enabled = composerSendEnabled(action, state.phase, held),
                            ) {
                                Icon(Lucide.SendHorizontal, text(R.string.chat_send))
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun downStartsWithoutLongPressDelayAndUpFinalizesWithoutSending() {
        val f = Fixture()
        content(f)
        mic().performTouchInput { down(center) }
        compose.runOnIdle {
            assertEquals(1, f.backends.size)
            assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase)
            assertEquals("before after", f.draft.text)
        }
        mic().performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(1, f.backends.single().stops)
            assertEquals(DictationPhase.FINISHING, f.controller.state.value.phase)
            f.backends.single().listener.final("hello")
            f.backends.single().listener.final("duplicate")
            assertEquals("before helloafter", f.draft.text)
            assertEquals(1, f.commits)
        }
        compose.onNodeWithText(text(R.string.dictation_start)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.dictation_cancel)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.dictation_disclosure)).assertDoesNotExist()
    }

    @Test fun cancellationDiscardsLateFinalRatherThanStoppingForInsertion() {
        val f = Fixture()
        content(f)
        mic().performTouchInput { down(center); cancel() }
        compose.runOnIdle {
            assertEquals(0, f.backends.single().stops)
            assertEquals(1, f.backends.single().closes)
            f.backends.single().listener.final("cancelled")
            assertEquals(0, f.commits)
        }
    }

    @Test fun stationaryFingerKeepsRecordingWhenButtonMovesAwayLikeAfterImeDismissal() {
        val f = Fixture()
        content(f, moveMicDuringHold = true)
        val originalPoint = mic().fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput { down(originalPoint) }
        assertFalse(mic().fetchSemanticsNode().boundsInRoot.contains(originalPoint))
        compose.onRoot().performTouchInput { moveTo(originalPoint + Offset(1f, 0f)) }
        compose.runOnIdle {
            assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase)
            assertEquals(0, f.backends.single().closes)
        }
        compose.onRoot().performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(1, f.backends.single().stops)
            f.backends.single().listener.final("speech")
            assertEquals(1, f.commits)
            assertEquals(0, f.sends)
        }
    }

    @Test fun releaseWhilePreparingRetiresLateSupportReadiness() {
        val f = Fixture().also { it.listenImmediately = false }
        content(f)
        mic().performTouchInput { down(center) }
        compose.runOnIdle { assertEquals(DictationPhase.PREPARING, f.controller.state.value.phase) }
        mic().performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(1, f.backends.single().closes)
            assertEquals(0, f.backends.single().stops)
            f.backends.single().listener.listening()
            f.backends.single().listener.final("late ready")
            assertEquals(DictationPhase.IDLE, f.controller.state.value.phase)
            assertEquals(0, f.commits)
        }
    }

    @Test fun draggingOutOfTheButtonCancelsTheHold() {
        val f = Fixture()
        content(f)
        mic().performTouchInput {
            down(center)
            moveTo(Offset(-100f, -100f))
            up()
        }
        compose.runOnIdle {
            assertEquals(0, f.backends.single().stops)
            assertEquals(1, f.backends.single().closes)
        }
    }

    @Test fun rapidReholdWhileFinalizingDoesNotCancelOrRestartRecognition() {
        val f = Fixture()
        content(f)
        mic().performTouchInput { down(center); up() }
        mic().performTouchInput { down(center); up() }
        compose.runOnIdle {
            assertEquals(1, f.backends.size)
            assertEquals(1, f.backends.single().stops)
            assertEquals(0, f.backends.single().closes)
            f.backends.single().listener.final("first")
        }
        mic().performTouchInput { down(center); up() }
        compose.runOnIdle {
            assertEquals(2, f.backends.size)
            f.backends.last().listener.final("second")
            assertEquals(2, f.commits)
        }
    }

    @Test fun disablingWhileHeldCancelsAndCannotDeliverAfterResume() {
        val f = Fixture()
        var enabled by mutableStateOf(true)
        content(f, enabled = { enabled })
        mic().performTouchInput { down(center) }
        compose.runOnIdle { enabled = false }
        mic().assertIsNotEnabled()
        mic().performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(1, f.backends.single().closes)
            enabled = true
            f.backends.single().listener.final("after resume")
            assertEquals(0, f.commits)
        }
    }

    @Test fun disposalWhileHeldCancelsWithoutAReleaseOrFinalInsertion() {
        val f = Fixture()
        var visible by mutableStateOf(true)
        content(f, visible = { visible })
        mic().performTouchInput { down(center) }
        compose.runOnIdle { visible = false }
        mic().assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, f.backends.single().closes)
            f.backends.single().listener.final("disposed")
            assertEquals(0, f.commits)
        }
    }

    @Test fun semanticActivationOffersExplicitStartAndStopWithoutPhysicalHold() {
        val f = Fixture()
        content(f)
        mic().assertHasClickAction().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { it() }
        compose.runOnIdle { assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase) }
        mic().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { it() }
        compose.runOnIdle {
            assertEquals(1, f.backends.single().stops)
            assertEquals(DictationPhase.FINISHING, f.controller.state.value.phase)
        }
    }

    @Test fun heldMicStaysVisibleAndBlocksSendUntilFinalization() {
        val f = Fixture().also { it.draft = TextFieldValue("") }
        content(f, showPrimaryAction = true)
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsNotEnabled()
        mic().performTouchInput { down(center) }
        compose.runOnIdle { f.draft = TextFieldValue("typed ", TextRange(6)) }
        mic().assertIsDisplayed().performTouchInput { up() }
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, f.backends.single().stops)
            f.backends.single().listener.final("spoken")
            assertEquals("typed spoken", f.draft.text)
            assertEquals(1, f.commits)
            assertEquals(0, f.sends)
        }
        mic().assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, f.sends) }
    }

    @Test fun synchronousEarlyFinalCannotDisposeThePhysicalHoldOrBecomeAnAccidentalSend() {
        val f = Fixture().also { it.draft = TextFieldValue("") }
        content(f, showPrimaryAction = true)
        mic().performTouchInput { down(center) }
        compose.runOnIdle { f.backends.single().listener.final("early final") }
        mic().assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsNotEnabled()
        mic().performTouchInput { up() }
        mic().assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, f.sends)
            assertEquals(1, f.commits)
            assertEquals(0, f.backends.single().stops)
        }
    }

    @Test fun micStaysVisibleWithTextAndAttachmentOnlyDrafts() {
        val f = Fixture().also { it.draft = TextFieldValue("") }
        var attachments by mutableStateOf(false)
        content(f, showPrimaryAction = true, hasAttachments = { attachments })
        mic().assertIsDisplayed()
        compose.runOnIdle { f.draft = TextFieldValue("message") }
        mic().assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsEnabled()
        compose.runOnIdle { f.draft = TextFieldValue("") }
        mic().assertIsDisplayed()
        compose.runOnIdle { attachments = true }
        mic().assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsEnabled()
    }

    @Test fun toggleTapStartsThenStopsWithoutSendingAndKeepsMicThroughPartialAndDraftChanges() {
        val f = Fixture().also { it.draft = TextFieldValue("") }
        content(f, showPrimaryAction = true, toggleMode = true)
        toggleMic().performTouchInput { down(center) }
        compose.runOnIdle { assertTrue(f.backends.isEmpty()) }
        toggleMic().performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase)
            assertEquals(0, f.backends.single().stops)
            f.backends.single().listener.partial("preview")
            f.draft = TextFieldValue("typed ", TextRange(6))
        }
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsNotEnabled()
        toggleMic().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, f.backends.single().stops)
            assertEquals(DictationPhase.FINISHING, f.controller.state.value.phase)
            assertEquals("typed ", f.draft.text)
        }
        toggleMic().assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsNotEnabled()
        compose.runOnIdle {
            f.backends.single().listener.final("spoken")
            assertEquals("typed spoken", f.draft.text)
            assertEquals(1, f.commits)
            assertEquals(0, f.sends)
        }
        toggleMic().assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsDisplayed()
    }

    @Test fun toggleCancelledTapCannotStartAndCannotStopAnAlreadyDeliberateRecording() {
        val f = Fixture()
        content(f, toggleMode = true)
        toggleMic().performTouchInput { down(center); cancel() }
        compose.runOnIdle { assertTrue(f.backends.isEmpty()) }
        toggleMic().performTouchInput { click() }
        toggleMic().performTouchInput { down(center); moveTo(Offset(-100f, -100f)); up() }
        compose.runOnIdle {
            assertEquals(1, f.backends.size)
            assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase)
            assertEquals(0, f.backends.single().stops)
            assertEquals(0, f.backends.single().closes)
        }
        toggleMic().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, f.backends.single().stops) }
    }

    @Test fun toggleFinalBetweenSecondDownAndUpDoesNotRestartOrSend() {
        val f = Fixture().also { it.draft = TextFieldValue("") }
        content(f, showPrimaryAction = true, toggleMode = true)
        toggleMic().performTouchInput { click() }
        toggleMic().performTouchInput { down(center) }
        compose.runOnIdle { f.backends.single().listener.final("early") }
        toggleMic().assertIsDisplayed().performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(1, f.backends.size)
            assertEquals(0, f.backends.single().stops)
            assertEquals(1, f.commits)
            assertEquals(0, f.sends)
        }
        compose.onNodeWithContentDescription(text(R.string.chat_send)).assertIsDisplayed()
    }

    @Test fun toggleSecondTapWhilePreparingCancelsAndLateReadinessCannotStart() {
        val f = Fixture().also { it.listenImmediately = false }
        content(f, toggleMode = true)
        toggleMic().performTouchInput { click() }
        compose.runOnIdle { assertEquals(DictationPhase.PREPARING, f.controller.state.value.phase) }
        toggleMic().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, f.backends.single().closes)
            assertEquals(0, f.backends.single().stops)
            f.backends.single().listener.listening()
            f.backends.single().listener.final("late")
            assertEquals(DictationPhase.IDLE, f.controller.state.value.phase)
            assertEquals(0, f.commits)
        }
    }

    @Test fun toggleSemanticsRetainExplicitAccessibleStartStopAndNoActionWhileFinishing() {
        val f = Fixture()
        content(f, toggleMode = true)
        toggleMic().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase) }
        toggleMic().performClick()
        compose.runOnIdle {
            assertEquals(1, f.backends.single().stops)
            assertEquals(DictationPhase.FINISHING, f.controller.state.value.phase)
            assertEquals(0, f.sends)
        }
        toggleMic().assertHasNoClickAction()
    }
}
