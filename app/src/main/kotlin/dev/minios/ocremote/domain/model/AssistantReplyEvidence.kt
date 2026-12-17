package dev.minios.ocremote.domain.model

private val nonReplyFinishes = setOf(
    "tool-calls", "tool_calls", "function_call", "error", "abort", "aborted", "canceled", "cancelled", "interrupted",
)

/** Successful terminal assistant text, not internal reasoning, tools, or synthetic context. */
internal fun Message.Assistant.replyTime(parts: List<Part>): Long? = time.completed?.takeIf {
    it > 0 && it >= time.created && error == null && summary != true && finish?.lowercase() !in nonReplyFinishes &&
        parts.any { part -> part is Part.Text && part.sessionId == sessionId && part.messageId == id &&
            part.synthetic != true && part.ignored != true && part.text.isNotBlank() }
}
