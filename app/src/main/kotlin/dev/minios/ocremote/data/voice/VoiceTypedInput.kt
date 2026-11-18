package dev.minios.ocremote.data.voice

/** A typed user turn belongs to an existing call, never directly to a coding prompt. */
enum class VoiceTextProblem { UNAVAILABLE, FAILED, SUPERSEDED, UNCERTAIN }

internal sealed interface VoiceTextResult {
    val id: String
    class Answer(override val id: String, val text: String) : VoiceTextResult
    class Accepted(override val id: String) : VoiceTextResult
    class Failed(override val id: String, val problem: VoiceTextProblem) : VoiceTextResult
}

internal fun validVoiceText(text: String): Boolean = text.isNotBlank() &&
    text.length <= VoiceLiveClientProtocol.MAX_UTTERANCE && text.none { it == '\u0000' }
