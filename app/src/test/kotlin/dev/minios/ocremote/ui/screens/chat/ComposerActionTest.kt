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

    @Test fun attachmentOnlyDraftCanSend() {
        assertEquals(ComposerAction.SEND, composerAction(false, false, true, false))
        assertTrue(composerSendEnabled(ComposerAction.SEND, DictationPhase.IDLE, false))
    }

    @Test fun physicalHoldBlocksSendEvenIfRecognitionAlreadyReturnsIdle() {
        assertFalse(composerSendEnabled(ComposerAction.SEND, DictationPhase.IDLE, true))
        assertTrue(composerSendEnabled(ComposerAction.SEND, DictationPhase.IDLE, false))
    }

    @Test fun preparationAndFinalizationBlockSend() {
        for (phase in DictationPhase.entries.filter { it != DictationPhase.IDLE }) {
            assertFalse(composerSendEnabled(ComposerAction.SEND, phase, false))
        }
    }

    @Test fun imageImportBlocksSendEvenWithAReadyTextDraft() {
        assertFalse(composerSendEnabled(ComposerAction.SEND, DictationPhase.IDLE, false, importingImage = true))
    }
}
