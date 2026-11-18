package dev.minios.ocremote.ui.screens.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerActionTest {
    @Test
    fun busyWithEmptyDraftShowsStop() {
        assertEquals(
            ComposerAction.STOP,
            composerAction(isBusy = true, isSending = false, hasDraft = false, isShellMode = false),
        )
    }

    @Test
    fun busyWithDraftShowsSend() {
        assertEquals(
            ComposerAction.SEND,
            composerAction(isBusy = true, isSending = false, hasDraft = true, isShellMode = false),
        )
    }

    @Test
    fun shellCommandCannotBeSentWhileBusy() {
        assertEquals(
            ComposerAction.DISABLED,
            composerAction(isBusy = true, isSending = false, hasDraft = true, isShellMode = true),
        )
    }

    @Test
    fun activeRequestDisablesButton() {
        assertEquals(
            ComposerAction.DISABLED,
            composerAction(isBusy = true, isSending = true, hasDraft = false, isShellMode = false),
        )
    }

    @Test fun idleEmptySlotIsMicAndEnteringOrDeletingTextSwapsTheSameAction() {
        assertTrue(mic(text = ""))
        assertFalse(mic(text = "message", action = ComposerAction.SEND))
        assertFalse(mic(text = " ")) // Actual input is nonempty, even when not sendable yet.
        assertTrue(mic(text = ""))
    }

    @Test fun attachmentOnlyDraftStillGetsSendInsteadOfMic() {
        assertEquals(ComposerAction.SEND, composerAction(false, false, true, false))
        assertFalse(mic(text = "", attachments = true, action = ComposerAction.SEND))
    }

    @Test fun busyStopSteerSendingAndShellPoliciesAreUnchangedWithoutAnAdmittedHold() {
        assertFalse(mic(action = composerAction(true, false, false, false)))
        assertFalse(mic(text = "steer", action = composerAction(true, false, true, false)))
        assertFalse(mic(sending = true))
        assertFalse(mic(shell = true))
    }

    @Test fun physicalHoldKeepsMicEvenIfTextArrivesOrRecognitionAlreadyReturnsIdle() {
        assertTrue(mic(text = "recognized early", action = ComposerAction.SEND, held = true))
        assertTrue(mic(action = ComposerAction.STOP, held = true))
        assertTrue(mic(text = "typed", attachments = true, action = ComposerAction.SEND, held = true))
        assertFalse(mic(text = "recognized early", action = ComposerAction.SEND, held = false))
    }

    @Test fun asynchronousPreparationAndFinalizationKeepMicUntilTerminalState() {
        for (phase in DictationPhase.entries.filter { it != DictationPhase.IDLE }) {
            assertTrue(mic(text = "updated draft", action = ComposerAction.SEND, phase = phase))
            assertTrue(mic(action = ComposerAction.STOP, phase = phase))
        }
        assertFalse(mic(text = "final", action = ComposerAction.SEND))
    }

    @Test fun toggleRecordingAndFinishingKeepMicWithoutAPhysicalHoldDespitePartialOrTypedText() {
        for (phase in listOf(DictationPhase.LISTENING, DictationPhase.FINISHING)) {
            assertTrue(mic(text = "partial speech", action = ComposerAction.SEND, phase = phase, held = false))
            assertTrue(mic(text = "typed", attachments = true, action = ComposerAction.SEND, phase = phase))
        }
        assertFalse(mic(text = "final speech", action = ComposerAction.SEND))
    }

    private fun mic(
        text: String = "",
        attachments: Boolean = false,
        action: ComposerAction = ComposerAction.DISABLED,
        sending: Boolean = false,
        shell: Boolean = false,
        phase: DictationPhase = DictationPhase.IDLE,
        held: Boolean = false,
    ): Boolean = composerUsesDictationAction(action, text, attachments, sending, shell, phase, held)
}
