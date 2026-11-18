package dev.minios.ocremote.domain.model

/** Server job identity; never reconstructed from tool output, prose, or a local process ID. */
data class BackgroundCommand(
    val id: String,
    val sessionId: String,
    val shellId: String,
    val command: String,
    val title: String?,
    val status: String,
    val started: Long,
    val completed: Long? = null,
)
