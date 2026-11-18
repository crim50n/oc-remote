package dev.minios.ocremote.ui.screens.chat

import java.io.IOException

/** A service's support callback can ignore extras. Require evidence it actually reads the pipe. */
internal class DictationPipeGate(
    private val stopped: () -> Boolean,
    private val writeSilence: () -> Int,
    private val awaitWritable: () -> Boolean,
    private val nowMillis: () -> Long,
) {
    fun prime(): Boolean {
        var filled = 0
        while (!stopped()) {
            val count = writeSilence()
            if (count == 0) return true
            if (count < 0) throw IOException("Invalid speech pipe write")
            filled += count
            if (filled >= 1_048_576) throw IOException("Unexpected speech pipe capacity")
        }
        return false
    }

    fun consumed(): Boolean {
        val deadline = nowMillis() + 3_000
        while (!stopped()) {
            if (awaitWritable()) return !stopped()
            if (nowMillis() >= deadline) return false
        }
        return false
    }
}
