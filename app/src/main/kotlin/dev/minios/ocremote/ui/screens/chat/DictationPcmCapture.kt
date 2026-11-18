package dev.minios.ocremote.ui.screens.chat

import java.io.IOException
import java.util.ArrayDeque

internal interface DictationPcmSource : AutoCloseable {
    val bufferSamples: Int
    /** Nonblocking read while recording. Never called after stop(). */
    fun read(samples: ShortArray, count: Int): Int
    fun stop()
}

/**
 * Interleave nonblocking capture and pipe writes so backpressure cannot strand the native tail.
 * On Stop, harvest at most one native-buffer capacity while still recording (<=100 ms), stop the
 * microphone, then drain the bounded Java queue (<=2 s) before returning/producer EOF.
 * AudioRecord's public contract does not promise preservation of unread audio after stop().
 */
internal class DictationPcmCapture(
    private val source: DictationPcmSource,
    private val write: (ByteArray, Int, Int) -> Int,
    private val stopping: () -> Boolean,
    private val cancelled: () -> Boolean,
    private val nowMillis: () -> Long,
    private val idle: () -> Unit,
    private val level: (Float) -> Unit = {},
) {
    fun run() {
        val pending = ArrayDeque<ByteArray>()
        val samples = ShortArray(1024)
        var queuedBytes = 0
        var offset = 0
        var stopped = false
        var lastProgress = nowMillis()
        var flushDeadline = Long.MAX_VALUE
        fun capture(count: Int): Int {
            val read = source.read(samples, count)
            if (read < 0 || read > count) throw IOException("Microphone read failed ($read)")
            if (read > 0) {
                val bytes = dictationPcm16Bytes(samples, read)
                level(dev.minios.ocremote.data.voice.normalizedVoiceLevel(dev.minios.ocremote.data.voice.pcm16Rms(bytes)))
                if (queuedBytes + bytes.size > MAX_QUEUED_BYTES) throw IOException("Dictation audio queue full")
                pending.addLast(bytes)
                queuedBytes += bytes.size
            }
            return read
        }
        try {
            if (source.bufferSamples !in 1..MAX_NATIVE_SAMPLES) {
                throw IOException("Unsupported native microphone buffer capacity")
            }
            while (!cancelled()) {
                if (stopping() && !stopped) {
                    val drainDeadline = nowMillis() + 100
                    var remaining = source.bufferSamples
                    // Read before stop(), not after it. One native capacity covers the audio
                    // already captured at the stop boundary without chasing newly arriving audio.
                    while (remaining > 0 && !cancelled()) {
                        if (nowMillis() >= drainDeadline) throw IOException("Microphone tail drain timed out")
                        val read = capture(minOf(samples.size, remaining))
                        if (read == 0) break
                        remaining -= read
                    }
                    if (cancelled()) break
                    source.stop()
                    stopped = true
                    flushDeadline = nowMillis() + 2_000
                }
                if (stopped && pending.isEmpty()) return
                if (stopped && nowMillis() >= flushDeadline) throw IOException("Speech audio finalization timed out")
                val read = if (!stopped) capture(samples.size) else 0
                var written = 0
                if (!pending.isEmpty() && !cancelled()) {
                    val frame = requireNotNull(pending.peekFirst())
                    written = write(frame, offset, frame.size - offset)
                    if (written < 0 || written > frame.size - offset) throw IOException("Invalid PCM pipe write")
                    if (written > 0) {
                        offset += written
                        queuedBytes -= written
                        lastProgress = nowMillis()
                        if (offset == frame.size) { pending.removeFirst(); offset = 0 }
                    } else if (nowMillis() - lastProgress >= 2_000) {
                        throw IOException("Speech service stopped consuming audio")
                    }
                }
                if (read == 0 && written == 0) idle()
            }
        } finally {
            pending.clear() // Cancellation discards all pending audio immediately.
            source.close()
        }
    }

    companion object {
        private const val MAX_QUEUED_BYTES = 16_000 * 2 * 8
        private const val MAX_NATIVE_SAMPLES = 16_000 * 4
    }
}
