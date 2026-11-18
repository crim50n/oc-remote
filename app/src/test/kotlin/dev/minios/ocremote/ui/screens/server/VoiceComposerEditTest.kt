package dev.minios.ocremote.ui.screens.server

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class VoiceComposerEditTest {
    @Test fun newlineReplacesSelectionAndKeepsCaretAfterInsertedBreak() {
        for (selection in listOf(TextRange(1, 4), TextRange(4, 1))) {
            val result = voiceComposerNewline(TextFieldValue("ABCDE", selection))
            assertEquals("A\nE", result.text)
            assertEquals(TextRange(2), result.selection)
        }
    }
    @Test fun newlineHonorsMaximumLengthButMayReplaceSelectionAtTheLimit() {
        val original = TextFieldValue("a".repeat(4096), TextRange(4096))
        assertEquals(original, voiceComposerNewline(original))
        val result = voiceComposerNewline(original.copy(selection = TextRange(4095, 4096)))
        assertEquals(4096, result.text.length)
        assertTrue(result.text.endsWith("\n"))
    }
}
