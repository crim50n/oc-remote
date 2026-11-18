package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.Session

internal data class SubagentRecoveryChild(
    val sessionId: String,
    val directory: String?,
    val workspaceId: String?,
    val statusInParentScope: Boolean,
)

internal fun subagentRecoveryChildren(serverId: String, evidence: ScopedSubagentEvidence,
    candidates: List<String>, v2: Boolean, parentDirectory: String, parentWorkspace: String?): List<SubagentRecoveryChild> {
    if (evidence.serverId != serverId) return emptyList()
    return candidates.mapNotNull { id ->
        val child = evidence.sessions[id]?.takeIf { it.serverId == serverId }
        if (v2) SubagentRecoveryChild(id, null, null, true)
        else child?.takeIf { it.directory.isNotBlank() }?.let {
            SubagentRecoveryChild(id, it.directory, it.workspaceId,
                it.directory == parentDirectory && it.workspaceId == parentWorkspace)
        }
    }
}

/** Menu scope and immutable voice identity must originate from this same attributed snapshot. */
internal fun sessionMenuOriginalSnapshot(serverId: String, sessionId: String,
    evidence: ScopedSubagentEvidence?): Session? = evidence?.takeIf { it.serverId == serverId }
    ?.sessions?.get(sessionId)?.takeIf { it.serverId == serverId && !it.isArchived }
