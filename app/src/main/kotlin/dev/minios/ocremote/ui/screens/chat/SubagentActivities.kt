package dev.minios.ocremote.ui.screens.chat

import androidx.compose.runtime.compositionLocalOf
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Supplied once by the parent chat; tool cards retain transcript order and part identity. */
internal val LocalSubagentActivities = compositionLocalOf<Map<String, SubagentActivity>> { emptyMap() }

/** Used by the production transcript, recovery and card projection, never the bare-ID maps. */
internal fun scopedChatMessages(serverId: String, parentSessionId: String,
    evidence: ScopedSubagentEvidence): List<MessageWithParts> {
    if (evidence.serverId != serverId || serverId.isBlank()) return emptyList()
    return evidence.messages[parentSessionId].orEmpty().filter { it.sessionId == parentSessionId }
        .sortedBy { it.time.created }.map { message ->
            MessageWithParts(message, evidence.parts[message.id].orEmpty().filter {
                it.sessionId == parentSessionId && it.messageId == message.id
            })
        }
}

private fun Map<String, JsonElement>.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

internal fun subagentInput(tool: Part.Tool): Map<String, JsonElement> = when (val state = tool.state) {
    is ToolState.Pending -> state.input
    is ToolState.Running -> state.input
    is ToolState.Completed -> state.input
    is ToolState.Error -> state.input
}

internal fun subagentChildId(tool: Part.Tool): String? {
    val metadata = when (val state = tool.state) {
        is ToolState.Running -> state.metadata
        is ToolState.Completed -> state.metadata
        is ToolState.Error -> state.metadata
        is ToolState.Pending -> null
    }
    return metadata?.text("sessionID") ?: metadata?.text("sessionId")
        ?: if (tool.state is ToolState.Running || tool.state is ToolState.Completed)
            subagentInput(tool).text("sessionID") ?: subagentInput(tool).text("session_id") else null
}

/** Lifecycle evidence shared by transcript cards and the background-only composer fallback. */
internal fun subagentLifecycle(
    childId: String?,
    child: Session?,
    evidence: ScopedSubagentEvidence,
    job: SubagentJob?,
    started: Long = 0,
): SubagentLifecycle {
    val execution = evidence.executions[childId]
    val idle = maxOf(child?.time?.idle ?: 0L, execution?.idle ?: 0L)
    val busy = maxOf(child?.time?.busy ?: 0L, execution?.busy ?: 0L)
    val outcome = if (execution != null && execution.idle > 0 && execution.idle >= (child?.time?.idle ?: 0))
        execution.outcome else child?.outcome
    return when {
        childId != null && evidence.pending.any { it.sessionId == childId } -> SubagentLifecycle.WAITING
        childId != null && evidence.statuses[childId] is SessionStatus.Retry -> SubagentLifecycle.WAITING
        childId != null && evidence.statuses[childId] is SessionStatus.Busy -> SubagentLifecycle.RUNNING
        busy > idle && busy > (job?.completed ?: 0) && evidence.statuses[childId] !is SessionStatus.Idle &&
            childId !in evidence.unknownStatuses -> SubagentLifecycle.RUNNING
        job != null && job.status == "running" && job.started >= idle && job.started >= started ->
            SubagentLifecycle.RUNNING
        idle > 0 && idle >= busy && idle >= started &&
            idle >= maxOf(job?.started ?: 0, job?.completed ?: 0) && outcome != null -> when (outcome) {
            "succeeded" -> SubagentLifecycle.COMPLETED
            "failed" -> SubagentLifecycle.FAILED
            "interrupted" -> SubagentLifecycle.CANCELLED
            else -> SubagentLifecycle.UNKNOWN
        }
        job?.completed != null && job.completed >= maxOf(busy, idle, started) -> when (job.status) {
            "completed" -> SubagentLifecycle.COMPLETED
            "error" -> SubagentLifecycle.FAILED
            "cancelled" -> SubagentLifecycle.CANCELLED
            else -> SubagentLifecycle.UNKNOWN
        }
        else -> SubagentLifecycle.UNKNOWN
    }
}

internal fun projectSubagentActivities(
    serverId: String,
    parentSessionId: String,
    tools: List<Part.Tool>,
    evidence: ScopedSubagentEvidence,
    jobs: List<SubagentJob>,
): Map<String, SubagentActivity> {
    val trusted = evidence.serverId == serverId && serverId.isNotBlank()
    val sessions = if (trusted) evidence.sessions.values.toList() else emptyList()
    val attributedTools = scopedChatMessages(serverId, parentSessionId, evidence)
        .flatMap { it.parts }.filterIsInstance<Part.Tool>().associateBy { it.messageId to it.id }
    val children = sessions.filter { it.parentId == parentSessionId && it.serverId == serverId }
        .associateBy(Session::id)
    return tools.mapNotNull { attributedTools[it.messageId to it.id] }.distinctBy { it.id }
        .filter { it.sessionId == parentSessionId && (it.tool == "task" || it.tool == "subagent") }.associate { tool ->
        val input = subagentInput(tool)
        val childId = subagentChildId(tool)
        val foreignChild = !trusted || sessions.any { it.id == childId &&
            (it.parentId != parentSessionId || it.serverId != serverId) }
        val child = children[childId]
        val job = jobs.filter { trusted && it.parentSessionId == parentSessionId && it.childSessionId == childId }
            .maxByOrNull { it.started }
        val started = when (val state = tool.state) {
            is ToolState.Running -> state.time?.start
            is ToolState.Completed -> state.time?.start
            is ToolState.Error -> state.time?.start
            is ToolState.Pending -> null
        } ?: 0L
        val lifecycle = when {
            foreignChild -> SubagentLifecycle.UNKNOWN
            childId == null && tool.state is ToolState.Error -> SubagentLifecycle.FAILED
            else -> subagentLifecycle(childId, child, evidence, job, started)
        }
        tool.id to SubagentActivity(
            target = childId?.takeUnless { foreignChild }?.let { SubagentSessionTarget(serverId, parentSessionId, it) },
            agent = child?.agent?.takeIf(String::isNotBlank) ?: job?.agent ?: input.text("agent") ?: input.text("subagent_type"),
            title = child?.title?.takeIf(String::isNotBlank) ?: input.text("description") ?: job?.title ?: job?.description,
            model = child?.model,
            lifecycle = lifecycle,
        )
    }
}
