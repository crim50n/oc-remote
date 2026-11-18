package dev.minios.ocremote.ui.screens.terminal

import dev.minios.ocremote.ui.screens.chat.TerminalEmulator
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class PersistentCheckpointTest {
    @Test fun vtCheckpointRestoresTextCursorAndModes() {
        val emulator = TerminalEmulator()
        emulator.process("old data")
        val checkpoint = "\u001b[2J\u001b[H\u001b[31mred\u001b[0m\u001b[?2004h\u001b[2;3H"
        restorePersistentCheckpoint(emulator, Base64.getEncoder().encodeToString(checkpoint.toByteArray()), 80, 24)
        assertTrue(emulator.renderSelectionText().contains("red"))
        assertFalse(emulator.renderSelectionText().contains("old data"))
        assertEquals(1 to 2, emulator.getCursorPosition())
        assertTrue(emulator.bracketedPasteEnabled)
    }
    @Test fun utf8CanCrossOutputFrameBoundaries() {
        val decoder = TerminalUtf8Decoder()
        val bytes = "Привет 🌍".toByteArray()
        val text = bytes.joinToString("") { decoder.decode(byteArrayOf(it)) }
        assertEquals("Привет 🌍", text)
    }
}
