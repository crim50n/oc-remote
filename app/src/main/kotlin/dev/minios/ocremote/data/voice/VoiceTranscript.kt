package dev.minios.ocremote.data.voice

/** Roles come from provider event types, never from guessing who wrote a piece of text. */
enum class VoiceTranscriptRole { USER, ASSISTANT }
enum class VoiceTranscriptOrigin { VOICE, TEXT }
enum class VoiceTranscriptChange { DELTA, SNAPSHOT, FINAL, START, END }

/** Ephemeral display data only: it cannot authorize tools or replace the delegation ledger. */
data class VoiceTranscriptUpdate(
    val role: VoiceTranscriptRole,
    val text: String = "",
    val change: VoiceTranscriptChange = VoiceTranscriptChange.DELTA,
    val itemId: String? = null,
    val partIndex: Int = 0,
    val eventId: String? = null,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val origin: VoiceTranscriptOrigin = VoiceTranscriptOrigin.VOICE,
) {
    override fun toString() = "VoiceTranscriptUpdate(role=$role, change=$change, redacted)"
}

data class VoiceTranscriptMessage(val id: Long, val role: VoiceTranscriptRole, val text: String,
    val origin: VoiceTranscriptOrigin = VoiceTranscriptOrigin.VOICE) {
    override fun toString() = "VoiceTranscriptMessage(id=$id, role=$role, redacted)"
}

/**
 * Bounded, call-owned transcript projection. Realtime item IDs allow late/final user transcripts
 * to update their original position even after an assistant reply. Live has no turn IDs/finals:
 * adjacent same-role deltas are display segments, not an assertion that an ASR turn is complete.
 * The time-gap heuristic affects layout ONLY, never task selection or permission decisions.
 */
internal class VoiceTranscript(private val maxCharacters: Int = 32 * 1024, private val maxMessages: Int = 128) {
    private data class Key(val role: VoiceTranscriptRole, val id: String, val part: Int)
    private data class EventKey(val role: VoiceTranscriptRole, val id: String, val change: VoiceTranscriptChange, val part: Int)
    private class Entry(val id: Long, val role: VoiceTranscriptRole, val key: Key?, val origin: VoiceTranscriptOrigin) {
        var text = ""
        var finished = false
        var startMs: Long? = null
        var endMs: Long? = null
    }
    private val entries = ArrayDeque<Entry>()
    private val seen = linkedSetOf<EventKey>()
    private val retired = linkedSetOf<Key>()
    private var nextId = 0L
    init { require(maxCharacters > 1 && maxMessages > 0) }

    fun accept(update: VoiceTranscriptUpdate): List<VoiceTranscriptMessage> {
        val key = update.itemId?.let { Key(update.role, it, update.partIndex) }
        if (key != null && key in retired) return snapshot()
        update.eventId?.let {
            if (!seen.add(EventKey(update.role, it, update.change, update.partIndex))) return snapshot()
            while (seen.size > 2048) seen.remove(seen.first())
        }
        if (update.change == VoiceTranscriptChange.END) {
            entries.filter { if (key != null) it.key == key else it.role == update.role && it.key == null }
                .forEach { it.finished = true }
            return snapshot()
        }
        if (update.change == VoiceTranscriptChange.START && key == null) return snapshot()
        if (update.change == VoiceTranscriptChange.DELTA && update.text.isEmpty()) return snapshot()
        val previous = entries.lastOrNull { it.key == null && it.role == update.role && !it.finished }
        val existing = if (key != null) entries.firstOrNull { it.key == key } else previous?.takeIf { entry ->
            val start = update.startMs
            val end = entry.endMs
            if (start == null || end == null) entries.lastOrNull() === entry
            else start - end < 2000 && entries.none { other ->
                // Interleaved overlapping full-duplex deltas still belong to their original
                // speaker segment. A separate opposite-speaker interval starts a new bubble.
                other.role != entry.role && other.startMs != null && other.endMs != null &&
                    other.startMs!! >= end && other.endMs!! <= start
            }
        }
        // Typed messages have an explicit boundary but no provider audio timestamp. Keep
        // later unkeyed voice deltas after that boundary, not appended into an older bubble.
        // Keyed ASR messages still accept their late final snapshot at the original position.
        if (existing == null && update.origin == VoiceTranscriptOrigin.TEXT)
            entries.filter { it.key == null }.forEach { it.finished = true }
        val entry = existing ?: Entry(++nextId, update.role, key, update.origin).also { entries += it }
        // A final snapshot replaces partial text. Late deltas must not repeat the final sentence.
        if (!entry.finished || update.change == VoiceTranscriptChange.FINAL) {
            when (update.change) {
                VoiceTranscriptChange.DELTA -> entry.text += update.text
                VoiceTranscriptChange.SNAPSHOT, VoiceTranscriptChange.FINAL -> entry.text = update.text
                else -> Unit
            }
            if (update.change == VoiceTranscriptChange.FINAL) entry.finished = true
            update.startMs?.let { entry.startMs = minOf(entry.startMs ?: it, it) }
            update.endMs?.let { entry.endMs = maxOf(entry.endMs ?: it, it) }
        }
        while (entries.size > maxMessages) removeFirst()
        while (entries.size > 1 && entries.sumOf { it.text.length } > maxCharacters) removeFirst()
        entries.firstOrNull()?.let { if (it.text.length > maxCharacters) it.text = tail(it.text) }
        return snapshot()
    }

    private fun removeFirst() {
        entries.removeFirst().key?.let { retired += it }
        while (retired.size > 256) retired.remove(retired.first())
    }
    private fun snapshot() = entries.filter { it.text.isNotBlank() }
        .map { VoiceTranscriptMessage(it.id, it.role, it.text, it.origin) }
    private fun tail(value: String): String {
        var start = (value.length - maxCharacters).coerceAtLeast(0)
        if (start > 0 && value[start].isLowSurrogate() && value[start - 1].isHighSurrogate()) start++
        return value.substring(start)
    }
}

/** Display projection only. Never use a hidden reasoning response as the voice model's reply. */
internal fun visibleVoiceTranscript(messages: List<VoiceTranscriptMessage>): List<VoiceTranscriptMessage> =
    messages.filterNot { it.role == VoiceTranscriptRole.ASSISTANT && it.origin == VoiceTranscriptOrigin.TEXT }
