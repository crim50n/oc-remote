package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.FamilyBackgroundJob
import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.BackgroundSubagentRow
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus

/** A response to sessionID=<selected>&descendants=true, attributed at the request ingress. */
internal data class BackgroundJobSnapshot(
    val serverId: String,
    val parentSessionId: String,
    val jobs: List<FamilyBackgroundJob>,
)

/** A job response can be overbroad; only server-attributed, known ancestry creates a panel row. */
internal fun backgroundFamily(
    serverId: String,
    parentSessionId: String,
    evidence: ScopedSubagentEvidence,
): Map<String, Session> {
    if (serverId.isBlank() || parentSessionId.isBlank() || evidence.serverId != serverId) return emptyMap()
    val root = evidence.sessions[parentSessionId]
        ?.takeIf { it.id == parentSessionId && it.serverId == serverId && !it.isArchived } ?: return emptyMap()
    val children = evidence.sessions.values.filter { it.serverId == serverId && !it.isArchived }
        .groupBy { it.parentId }
    val family = linkedMapOf(root.id to root)
    val pending = ArrayDeque<String>().apply { add(root.id) }
    while (pending.isNotEmpty()) {
        children[pending.removeFirst()].orEmpty().forEach { child ->
            if (family.putIfAbsent(child.id, child) == null) pending.add(child.id)
        }
    }
    // A selected session can itself have a parent, but that parent cannot also be below it.
    return if (root.parentId in family) emptyMap() else family
}

/** Busy descendants stand alone; only *jobs* keep their otherwise idle ancestors visible. */
internal fun activeBackgroundSubagents(
    serverId: String,
    parentSessionId: String,
    evidence: ScopedSubagentEvidence,
    snapshot: BackgroundJobSnapshot?,
): List<BackgroundSubagentRow> {
    val family = backgroundFamily(serverId, parentSessionId, evidence)
    if (family.size <= 1) return emptyList()
    val jobs = snapshot?.takeIf { it.serverId == serverId && it.parentSessionId == parentSessionId }
        ?.jobs.orEmpty().filter { job ->
            val owner = family[job.ownerSessionId] ?: return@filter false
            job.subagent == null || (owner.id != parentSessionId && owner.parentId == job.sessionId)
        }
    val latest = compareBy<FamilyBackgroundJob> { it.started }.thenBy { !it.isRunning }
    val distinctJobs = jobs.groupBy { it.id }.values.mapNotNull { it.maxWithOrNull(latest) }
    val running = distinctJobs.filter { it.isRunning && it.run !in evidence.endedJobs }
    val subagentJobs = running.filter { it.subagent != null }.groupBy { it.ownerSessionId }
        .mapValues { (_, history) -> history.maxWithOrNull(latest)?.subagent }
    val jobBacked = mutableSetOf<String>()
    for (job in running) {
        var id: String? = job.ownerSessionId
        while (id != null && id != parentSessionId && jobBacked.add(id)) {
            id = family[id]?.parentId
        }
    }
    val pending = evidence.pending.mapTo(mutableSetOf()) { it.sessionId }
    return family.values.asSequence().filter { child ->
        child.id != parentSessionId && (child.id in jobBacked ||
            child.id !in evidence.unknownStatuses && (evidence.statuses[child.id] is SessionStatus.Busy ||
                evidence.statuses[child.id] is SessionStatus.Retry))
    }.map { child ->
        val job = subagentJobs[child.id]
        BackgroundSubagentRow(
            sessionId = child.id,
            agent = child.agent?.takeIf(String::isNotBlank) ?: job?.agent,
            title = child.title?.takeIf(String::isNotBlank) ?: job?.title?.takeIf(String::isNotBlank)
                ?: job?.description?.takeIf(String::isNotBlank),
            waiting = child.id in pending || evidence.statuses[child.id] is SessionStatus.Retry,
        )
    }.sortedBy { it.sessionId }.toList()
}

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
