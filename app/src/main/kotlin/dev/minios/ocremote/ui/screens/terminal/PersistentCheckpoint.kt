package dev.minios.ocremote.ui.screens.terminal

import dev.minios.ocremote.ui.screens.chat.TerminalEmulator
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

internal fun restorePersistentCheckpoint(emulator: TerminalEmulator, checkpoint: String, cols: Int, rows: Int) {
    require(cols in 1..1000 && rows in 1..1000 && cols.toLong() * rows <= 100_000)
    require(checkpoint.length <= 6 * 1024 * 1024)
    val bytes = Base64.getDecoder().decode(checkpoint)
    require(bytes.size <= 4 * 1024 * 1024)
    synchronized(emulator) {
        emulator.reset()
        emulator.resize(cols, rows)
        emulator.process(String(bytes, Charsets.UTF_8))
    }
}

internal class TerminalUtf8Decoder {
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)
    fun decode(bytes: ByteArray): String {
        val buffer = ByteBuffer.wrap(pending + bytes)
        val chars = CharBuffer.allocate(buffer.remaining() + 1)
        decoder.decode(buffer, chars, false)
        pending = ByteArray(buffer.remaining()).also(buffer::get)
        chars.flip()
        return chars.toString()
    }
}
