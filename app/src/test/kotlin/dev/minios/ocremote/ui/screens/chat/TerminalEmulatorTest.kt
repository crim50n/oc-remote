package dev.minios.ocremote.ui.screens.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalEmulatorTest {
    @Test
    fun `DEC private modes control cursor visibility and blinking`() {
        val emulator = TerminalEmulator()

        emulator.process("\u001B[?25l\u001B[?12l")
        assertFalse(emulator.cursorVisible)
        assertFalse(emulator.cursorBlinkEnabled)

        emulator.process("\u001B[?25h\u001B[?12h")
        assertTrue(emulator.cursorVisible)
        assertTrue(emulator.cursorBlinkEnabled)
    }

    @Test
    fun `DECSCUSR controls cursor shape and blink mode`() {
        val emulator = TerminalEmulator()

        emulator.process("\u001B[4 q")
        assertEquals(TerminalCursorStyle.UNDERLINE, emulator.cursorStyle)
        assertFalse(emulator.cursorBlinkEnabled)

        emulator.process("\u001B[5 q")
        assertEquals(TerminalCursorStyle.BAR, emulator.cursorStyle)
        assertTrue(emulator.cursorBlinkEnabled)

        emulator.process("\u001B[2 q")
        assertEquals(TerminalCursorStyle.BLOCK, emulator.cursorStyle)
        assertFalse(emulator.cursorBlinkEnabled)
    }

    @Test
    fun `reset restores default cursor state`() {
        val emulator = TerminalEmulator()
        emulator.process("\u001B[?25l\u001B[4 q")

        emulator.reset()

        assertTrue(emulator.cursorVisible)
        assertTrue(emulator.cursorBlinkEnabled)
        assertEquals(TerminalCursorStyle.BLOCK, emulator.cursorStyle)
    }

    @Test
    fun `render runs keep complete glyphs at grid columns independently of UTF16 length`() {
        val emulator = TerminalEmulator(12, 1)
        emulator.process("A\uD83D")
        assertEquals(0 to 1, emulator.getCursorPosition())
        assertEquals("A", emulator.renderSelectionText())
        emulator.process("\uDE00e\u0301界𝄞Z")

        assertEquals(0 to 8, emulator.getCursorPosition())
        assertEquals("A😀e\u0301界𝄞Z", emulator.renderSelectionText())
        assertEquals("A😀e\u0301界𝄞Z    ", emulator.render().text)
        val runs = emulator.renderRuns().single()
        assertEquals(listOf("A", "😀", "e\u0301", "界", "𝄞", "Z    "), runs.map { it.text })
        assertEquals(listOf(0, 1, 3, 4, 6, 7), runs.map { it.col })
        assertEquals(listOf(1, 2, 1, 2, 1, 5), runs.map { it.columns })
        assertEquals(listOf(false, true, true, true, true, false), runs.map { it.singleGlyph })
    }

    @Test
    fun `marks keep their base style and do not consume pending wrap`() {
        val emulator = TerminalEmulator(4, 2)
        emulator.process("abc\u001B[41me\u001B[0m\u0301")
        assertEquals(0 to 3, emulator.getCursorPosition())
        assertEquals("abce\u0301\n", emulator.renderSelectionText())
        val marked = emulator.renderRuns()[0].last()
        assertEquals("e\u0301", marked.text)
        assertEquals(TerminalEmulator.ansiColor(1), marked.bg)
        emulator.process("X")
        assertEquals("abce\u0301\nX", emulator.renderSelectionText())
    }

    @Test
    fun `wide glyph wraps before the margin and combining mark stays on it after filling a row`() {
        val emulator = TerminalEmulator(4, 3)
        emulator.process("abc界界\u0301")
        assertEquals(1 to 3, emulator.getCursorPosition())
        assertEquals("abc\n界界\u0301\n", emulator.renderSelectionText())
        emulator.process("x")
        assertEquals(2 to 1, emulator.getCursorPosition())
        assertEquals("abc\n界界\u0301\nx", emulator.renderSelectionText())
    }

    @Test
    fun `emoji presentation moves a right-margin base onto the next row regardless of chunking`() {
        for (chunks in listOf(listOf("abc♥\uFE0FX"), listOf("abc♥", "\uFE0F", "X"))) {
            val emulator = TerminalEmulator(4, 2)
            chunks.forEach(emulator::process)

            assertEquals("abc\n♥️X", emulator.renderSelectionText())
            assertEquals(1 to 3, emulator.getCursorPosition())
            val newRow = emulator.renderRuns()[1]
            assertEquals("♥️", newRow[0].text)
            assertEquals(0, newRow[0].col)
            assertEquals(2, newRow[0].columns)
            assertEquals("X ", newRow[1].text)
            assertEquals(2, newRow[1].col)
        }
    }

    @Test
    fun `right-margin promotion vacates the scrollback cell and preserves the base style`() {
        val emulator = TerminalEmulator(4, 1)
        emulator.process("abc\u001B[31m♥")
        assertEquals("abc♥", emulator.renderSelectionText())
        emulator.process("\u001B[0m\uFE0FX")

        assertEquals("abc\n♥️X", emulator.renderSelectionText(windowRows = 2))
        val runs = emulator.renderRuns(windowRows = 2)
        assertEquals("abc ", runs[0].single().text)
        assertEquals(TerminalEmulator.ansiColor(1), runs[1][0].fg)
        assertEquals(2, runs[1][1].col)
    }

    @Test
    fun `right-margin promotion restores both halves of a covered wide glyph before scrolling`() {
        val emulator = TerminalEmulator(5, 1)
        emulator.process("ABC\u001B[44m界\u001B[0m\u001B[5G\u001B[31m♥")
        val provisionalVersion = emulator.version
        assertEquals("ABC ♥", emulator.renderSelectionText())

        emulator.process("\u001B[0m\uFE0FX")

        assertTrue(emulator.version > provisionalVersion)
        assertEquals("ABC界\n♥️X", emulator.renderSelectionText(windowRows = 2))
        val (history, current) = emulator.renderRuns(windowRows = 2)
        assertEquals("界", history[1].text)
        assertEquals(3, history[1].col)
        assertEquals(2, history[1].columns)
        assertEquals(TerminalEmulator.ansiColor(4), history[1].bg)
        assertEquals("♥️", current[0].text)
        assertEquals(TerminalEmulator.ansiColor(1), current[0].fg)
        assertEquals(2, current[1].col)
    }

    @Test
    fun `promotion restores an ordinary margin cell but a narrow overwrite commits`() {
        for ((suffix, text) in listOf("\uFE0FX" to "abcd\n♥️X", "X" to "abc♥\nX")) {
            val emulator = TerminalEmulator(4, 2)
            emulator.process("abcd\u001B[4G♥")
            emulator.process(suffix)
            assertEquals(text, emulator.renderSelectionText())
        }
    }

    @Test
    fun `margin promotion cannot restore a cell from the alternate screen`() {
        val emulator = TerminalEmulator(4, 2)
        emulator.process("abc♥\u001B[?1049h\rxyzQ\u001B[4G♥\u001B[?1049l")
        emulator.process("\uFE0FX")

        assertEquals("abc\n♥️X", emulator.renderSelectionText())
    }

    @Test
    fun `common emoji joins skin tones flags and emoji presentation stay in one glyph`() {
        val emulator = TerminalEmulator(14, 1)
        emulator.process("👍🏽👩")
        emulator.process("\u200D💻🇺🇸♥\uFE0F1\uFE0F\u20E3!")

        assertEquals(0 to 11, emulator.getCursorPosition())
        assertEquals("👍🏽👩‍💻🇺🇸♥️1️⃣!", emulator.renderSelectionText())
        assertEquals(
            listOf("👍🏽", "👩‍💻", "🇺🇸", "♥️", "1️⃣"),
            emulator.renderRuns().single().filter { it.singleGlyph }.map { it.text },
        )
    }

    @Test
    fun `we can overwrite or erase either half without leaving wide glyph fragments`() {
        val emulator = TerminalEmulator(6, 1)
        emulator.process("a界b\r\u001B[3GX")
        assertEquals("a Xb", emulator.renderSelectionText())
        emulator.process("\ra界b\r\u001B[2GX")
        assertEquals("aX b", emulator.renderSelectionText())
        emulator.process("\ra界b\r\u001B[3G\u001B[X")
        assertEquals("a  b", emulator.renderSelectionText())
        emulator.process("\ra界b\r\u001B[2G\u001B[1K")
        assertEquals("   b", emulator.renderSelectionText())
        emulator.process("\ra界b\r\u001B[3G\u001B[J")
        assertEquals("a", emulator.renderSelectionText())

        emulator.process("\r界界z\r\u001B[2G😀")
        assertEquals(" 😀 z", emulator.renderSelectionText())
    }

    @Test
    fun `inserting and deleting shift complete wide glyphs and clear cut glyphs`() {
        val emulator = TerminalEmulator(8, 1)
        emulator.process("A界B🧪\r\u001B[2G\u001B[@")
        assertEquals("A 界B🧪", emulator.renderSelectionText())
        emulator.process("\u001B[P")
        assertEquals("A界B🧪", emulator.renderSelectionText())
        emulator.process("\u001B[3G\u001B[P")
        assertEquals("A B🧪", emulator.renderSelectionText())
        emulator.process("\r\u001B[8GZ\r\u001B[6G界\r\u001B[2@")
        assertEquals("  A B🧪", emulator.renderSelectionText())
    }

    @Test
    fun `alternate screen and scrollback retain whole glyphs while resize does not expose half`() {
        val emulator = TerminalEmulator(5, 2)
        emulator.process("ABC界\u001B[?1049h\r😀\u001B[?1049l")
        assertEquals("ABC界\n", emulator.renderSelectionText())
        emulator.process("X\r\n")
        assertEquals("ABC界\nX\n", emulator.renderSelectionText(windowRows = 3))
        emulator.resize(4, 2)
        assertEquals("ABC\nX\n", emulator.renderSelectionText(windowRows = 3))
        assertEquals("ABC ", emulator.renderRuns(windowRows = 3)[0].single().text)
        emulator.resize(5, 2)
        assertEquals("ABC界\nX\n", emulator.renderSelectionText(windowRows = 3))

        emulator.process("\r\u001B[4G界")
        emulator.resize(4, 2)
        assertEquals("X\n", emulator.renderSelectionText())
        emulator.resize(5, 2)
        assertEquals("X\n", emulator.renderSelectionText())
    }

    @Test
    fun `reset drops an unfinished surrogate and ANSI parsing recovers from a broken pair`() {
        val emulator = TerminalEmulator(6, 1)
        emulator.process("\uD83D\u001B[31mZ")
        assertEquals("\uFFFDZ", emulator.renderSelectionText())
        assertEquals(TerminalEmulator.ansiColor(1), emulator.renderRuns().single()[1].fg)
        emulator.process("\uD83D")
        emulator.reset()
        emulator.process("\uDE00")
        assertEquals("\uFFFD", emulator.renderSelectionText())
    }

    @Test
    fun `column selection expands either half and does not copy padding or split clusters`() {
        val emulator = TerminalEmulator(12, 2)
        emulator.process("Ae\u0301界😀Z\r\n漢")
        val rows = emulator.renderSelectionRows()
        fun select(from: Int, to: Int): String =
            terminalSelectedText(rows, TerminalCellPoint(0, from), TerminalCellPoint(0, to))

        assertEquals("e\u0301", select(1, 2))
        assertEquals("界", select(2, 3))
        assertEquals("界", select(4, 3))
        assertEquals("😀", select(5, 6))
        assertEquals("Z", select(6, 12))
        assertEquals(2, rows[0].expandBoundary(3, end = false))
        assertEquals(4, rows[0].expandBoundary(3, end = true))
        assertTrue(rows[0].isTextAt(3))
        assertTrue(rows[0].isTextAt(5))
        assertFalse(rows[0].isTextAt(7))
        assertEquals(
            "Z\n漢",
            terminalSelectedText(rows, TerminalCellPoint(0, 6), TerminalCellPoint(1, 1)),
        )
    }

    @Test
    fun `dense historical output only creates native placeholders for displayed rows`() {
        val emulator = TerminalEmulator(80, 4)
        val content = "界─".repeat(20) + "e\u0301😀"
        for (row in 0 until 300) {
            emulator.process("$row:$content\r\n")
        }
        val history = emulator.renderSelectionRows(windowRows = emulator.totalRowsWithScrollback())
        val overlay = terminalSelectionOverlay(
            history,
            firstVisibleRow = 64,
            viewportHeightPx = 21,
            rowHeightPx = 10,
            charWidthPx = 7.25f,
        )

        assertEquals((64..66).joinToString("\n") { "$it:$content" }, overlay.text)
        val placeholders = overlay.getStringAnnotations(0, overlay.length)
        assertEquals(3 * 42, placeholders.size)
        assertEquals(listOf("界", "─"), placeholders.take(2).map { overlay.text.substring(it.start, it.end) })
        assertEquals(listOf("15", "7"), placeholders.take(2).map { it.item })
        // Column 4 is a wide continuation. The box-drawing character at column 5
        // doesn't need its own metadata in the full-history snapshot.
        assertEquals(22, history[64].glyphs.size)
        assertEquals(
            "界─",
            terminalSelectedText(history, TerminalCellPoint(64, 4), TerminalCellPoint(64, 6)),
        )
        assertEquals("299:$content", history[299].text)
    }
}
