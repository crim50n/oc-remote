package dev.minios.ocremote.data.voice

/** Optional final text owned by its exact request; never proof of a matching spoken response. */
data class VoiceBackendAnswerDisplay(
    val requestId: String,
    val modelLabel: String,
    val requestText: String,
    val text: String,
    val requestMessageId: Long? = null,
) {
    override fun toString() = "VoiceBackendAnswerDisplay(redacted)"
}

/** Captured final text and original input, before transcript metadata is projected away. */
internal class VoiceBackendAnswer(
    val requestId: String,
    val modelLabel: String,
    val requestText: String,
    val text: String,
    val typedItemId: String? = null,
    val inputStartMs: Long? = null,
    val inputEndMs: Long? = null,
) {
    override fun toString() = "VoiceBackendAnswer(redacted)"
}
