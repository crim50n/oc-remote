package dev.minios.ocremote.data.repository

import org.junit.Assert.*
import org.junit.Test

/** Pure quoting remains shared; generation of executable runtime commands is Full-only. */
class LocalRuntimeQuotingTest {
    @Test fun `clipboard quoting round trips through bash without evaluating user text`() {
        val values = listOf("", "a'b", "\"\$HOME\"", "\$(exit 17); `exit 18`", "line1\nline2", "C:\\x ", "☃", "--channel=v2")
        val command = "printf '%s\\0' " + values.joinToString(" ", transform = LocalRuntimeCommands::quote)
        val process = ProcessBuilder("bash", "-c", command).start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, process.waitFor())
        assertEquals(values, output.split('\u0000').dropLast(1))
    }

    @Test fun `nul is rejected rather than silently truncating a quoted argument`() {
        assertThrows(IllegalArgumentException::class.java) { LocalRuntimeCommands.quote("a\u0000b") }
    }
}
