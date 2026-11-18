package dev.minios.ocremote.ui.screens.chat

/** Segments are final for their portion, but the composer receives one commit only at session EOF. */
internal class DictationTranscript {
    private val segments = mutableListOf<String>()
    fun segment(text: String) { text.takeIf { it.isNotBlank() }?.let(segments::add) }
    fun preview(partial: String): String = (segments + partial).filter { it.isNotBlank() }.joinToString(" ")
    fun final(result: String = ""): String = result.ifBlank { segments.joinToString(" ") }
}
