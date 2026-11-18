package dev.minios.ocremote.domain.model

/** This identity is never a globally unique remote session ID. */
data class SubagentSessionTarget(val serverId: String, val parentSessionId: String, val sessionId: String)

enum class SubagentLifecycle { RUNNING, WAITING, COMPLETED, FAILED, CANCELLED, UNKNOWN }

data class SubagentActivity(
    val target: SubagentSessionTarget?,
    val agent: String?,
    val title: String?,
    val model: Session.Model?,
    val lifecycle: SubagentLifecycle,
)

data class SubagentJob(
    val id: String,
    val parentSessionId: String,
    val childSessionId: String,
    val agent: String,
    val description: String,
    val title: String?,
    val status: String,
    val started: Long,
    val completed: Long?,
)
