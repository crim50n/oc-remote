package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.PendingInteraction
import dev.minios.ocremote.domain.model.SseEvent

internal data class ScopedPendingResult(
    val sessionCount: Int,
    val permissionCount: Int,
    val questionCount: Int,
    val scopedApplied: Boolean,
    val generalApplied: Boolean,
)

/** Production REST ingress: map the actual response only after selecting this source's family. */
internal fun reconcileChatPendingResponse(
    reducer: EventReducer,
    serverId: String,
    parentSessionId: String,
    directory: String,
    workspaceId: String?,
    v2: Boolean,
    expectedScopedRevision: Long,
    expectedGeneralRevision: Long,
    permissions: List<PermissionRequest>,
    questions: List<QuestionRequest>,
): ScopedPendingResult {
    val evidence = reducer.subagentEvidence.value[serverId]
    if (evidence == null || evidence.serverId != serverId)
        return ScopedPendingResult(0, 0, 0, false, false)
    val sessionIds = descendantSessionIds(evidence.sessions.values.toList(), parentSessionId)
        .filterTo(mutableSetOf()) { id ->
            evidence.sessions[id]?.let {
                it.serverId == serverId && it.directory == directory && (v2 || it.workspaceId == workspaceId)
            } == true
        }
    val sourcePermissions = permissions.filter { it.sessionId in sessionIds }.map { request ->
        SseEvent.PermissionAsked(request.id, request.sessionId, request.permission, request.patterns,
            request.metadata, request.always, request.tool)
    }
    val sourceQuestions = questions.filter { it.sessionId in sessionIds }.map { request ->
        SseEvent.QuestionAsked(request.id, request.sessionId, request.questions.map { field ->
            SseEvent.QuestionAsked.Question(header = field.header, question = field.question,
                multiple = field.multiple, custom = field.custom, key = field.key,
                options = field.options.map { SseEvent.QuestionAsked.Option(it.label, it.description, it.value) })
        }, request.tool, request.nativeForm)
    }
    val scoped = reducer.reconcileSubagentPending(serverId, expectedScopedRevision, sessionIds,
        sourcePermissions.map { PendingInteraction.Permission(it) } + sourceQuestions.map { PendingInteraction.Question(it) })
    // Keep existing consumers populated without allowing their bare-ID filtering to become
    // the authority for this server's card. An intervening scoped event rejects the whole read.
    val general = scoped && reducer.replacePendingRequestsForSessions(sessionIds, sourcePermissions, sourceQuestions,
        expectedGeneralRevision)
    return ScopedPendingResult(sessionIds.size, sourcePermissions.size, sourceQuestions.size, scoped, general)
}
