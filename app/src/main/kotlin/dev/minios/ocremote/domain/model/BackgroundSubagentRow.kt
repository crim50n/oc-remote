package dev.minios.ocremote.domain.model

/** Activity for a known descendant, not the identity of a cancellable job. */
data class BackgroundSubagentRow(
    val sessionId: String,
    val agent: String?,
    val title: String?,
    val waiting: Boolean = false,
)
