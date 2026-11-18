package dev.minios.ocremote.data.voice

import kotlin.math.log10
import kotlin.math.sqrt

/** Ephemeral visual telemetry only: never records, persists or sends microphone samples. */
data class VoiceAudioLevels(val user: Float = 0f, val assistant: Float = 0f)

internal fun normalizedVoiceLevel(rms: Float): Float {
    if (!rms.isFinite() || rms <= 0.0032f) return 0f
    // A fixed noise floor avoids amplifying silence as an AGC-style visual normalizer would.
    return ((20f * log10(rms.coerceAtMost(1f)) + 50f) / 38f).coerceIn(0f, 1f)
}

internal fun pcm16Rms(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset): Float {
    if (offset < 0 || count < 2 || offset > bytes.size - count || count % 2 != 0) return 0f
    var sum = 0.0
    var samples = 0
    // Bound visual work even for a large provider frame; never change the audio itself.
    val step = (count / 2 / 512).coerceAtLeast(1) * 2
    var i = offset
    while (i + 1 < offset + count) {
        val value = (((bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)).toShort().toInt()) / 32768.0
        sum += value * value
        samples++
        i += step
    }
    return if (samples == 0) 0f else sqrt(sum / samples).toFloat()
}

/** Bounded sample-rate-independent meter. Missing/retired callbacks decay to silence. */
internal class VoiceAudioMeter(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var user = 0f
    private var assistant = 0f
    private var userAt = Long.MIN_VALUE
    private var assistantAt = Long.MIN_VALUE
    @Synchronized fun input(rms: Float) { user = normalizedVoiceLevel(rms); userAt = now() }
    @Synchronized fun output(rms: Float) { assistant = normalizedVoiceLevel(rms); assistantAt = now() }
    @Synchronized fun read(muted: Boolean = false): VoiceAudioLevels {
        val time = now()
        fun fresh(value: Float, at: Long) = if (at != Long.MIN_VALUE && time >= at && time - at < 160) value else 0f
        return VoiceAudioLevels(if (muted) 0f else fresh(user, userAt), fresh(assistant, assistantAt))
    }
    @Synchronized fun clear() { user = 0f; assistant = 0f; userAt = Long.MIN_VALUE; assistantAt = Long.MIN_VALUE }
}

/** Associates RMS with PCM actually accepted by AudioTrack, not network arrival or backlog. */
internal class VoicePlaybackLevels {
    private data class Span(val end: Long, val rms: Float)
    private val spans = java.util.ArrayDeque<Span>()
    private var written = 0L
    fun written(bytes: ByteArray, offset: Int, count: Int) {
        if (count <= 0) return
        written += count / 2
        if (spans.size >= 64) spans.removeFirst()
        spans.addLast(Span(written, pcm16Rms(bytes, offset, count)))
    }
    fun at(head: Long): Float {
        while (spans.isNotEmpty() && head >= spans.first.end) spans.removeFirst()
        return spans.firstOrNull()?.rms ?: 0f
    }
    fun clear() { spans.clear(); written = 0 }
}
