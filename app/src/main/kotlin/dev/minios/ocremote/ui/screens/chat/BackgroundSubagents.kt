package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SubagentJob
import dev.minios.ocremote.domain.model.SubagentLifecycle

/** A response to kind=subagent&descendants=true, attributed at the exact request ingress. */
internal data class BackgroundSubagentSnapshot(
    val serverId: String,
    val parentSessionId: String,
    val jobs: List<SubagentJob>,
)

/**
 * Membership comes from the background-job endpoint, not descendants or visible tool cards.
 * Its descendant filter includes jobs owned by nested sessions, even after their owner went idle.
 */
internal fun activeBackgroundSubagentJobs(
    serverId: String,
    parentSessionId: String,
    evidence: ScopedSubagentEvidence,
    snapshot: BackgroundSubagentSnapshot?,
): List<SubagentJob> {
    if (serverId.isBlank() || parentSessionId.isBlank() || evidence.serverId != serverId ||
        snapshot == null || snapshot.serverId != serverId || snapshot.parentSessionId != parentSessionId) return emptyList()
    val jobs = snapshot.jobs
    val owners = jobs.groupBy { it.childSessionId }
    fun belongs(job: SubagentJob): Boolean {
        if (job.childSessionId == parentSessionId || job.childSessionId == job.parentSessionId) return false
        evidence.sessions[job.childSessionId]?.let {
            if (it.serverId != serverId || it.parentId != job.parentSessionId || it.isArchived) return false
        }
        val seen = mutableSetOf<String>()
        var owner = job.parentSessionId
        while (owner != parentSessionId) {
            if (!seen.add(owner)) return false
            val session = evidence.sessions[owner]
            if (session != null) {
                if (session.serverId != serverId) return false
                owner = session.parentId ?: return false
            } else {
                // The scoped endpoint already proves membership if a bounded family load
                // has not reached this owner. Reject known contradictions, never invent it
                // from a bare-ID/global session map.
                owner = owners[owner]?.maxByOrNull { it.started }?.parentSessionId ?: return true
            }
        }
        return true
    }
    return jobs.filter(::belongs).groupBy { it.childSessionId }.mapNotNull { (id, history) ->
        val job = history.maxWithOrNull(compareBy<SubagentJob> { it.started }
            .thenBy { it.completed ?: Long.MIN_VALUE }
            .thenBy { it.status != "running" })!!
        val child = evidence.sessions[id]
        val execution = evidence.executions[id]
        val idle = maxOf(child?.time?.idle ?: 0, execution?.idle ?: 0)
        val busy = maxOf(child?.time?.busy ?: 0, execution?.busy ?: 0)
        // A settled job can still be draining a busy execution. Idle/unknown status and a
        // later execution end also beat a stale job snapshot until reconciliation catches up.
        job.takeIf {
            job.status == "running" && job.completed == null && id !in evidence.unknownStatuses &&
                evidence.statuses[id] !is SessionStatus.Idle &&
                !(idle > 0 && idle >= busy && idle >= job.started) &&
                subagentLifecycle(id, child, evidence, job) == SubagentLifecycle.RUNNING
        }
    }.sortedByDescending { it.started }
}

internal fun activeBackgroundSubagentCount(
    serverId: String,
    parentSessionId: String,
    evidence: ScopedSubagentEvidence,
    snapshot: BackgroundSubagentSnapshot?,
): Int = activeBackgroundSubagentJobs(serverId, parentSessionId, evidence, snapshot).size

internal enum class ComposerActivity { HIDDEN, FOREGROUND, BACKGROUND }

/** Foreground status/tool text, including Retry, always wins over the count fallback. */
internal fun composerActivity(
    sessionLoaded: Boolean,
    terminalMode: Boolean,
    foreground: Boolean,
    backgroundCount: Int,
): ComposerActivity = when {
    !sessionLoaded || terminalMode -> ComposerActivity.HIDDEN
    foreground -> ComposerActivity.FOREGROUND
    backgroundCount > 0 -> ComposerActivity.BACKGROUND
    else -> ComposerActivity.HIDDEN
}
