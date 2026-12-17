package dev.minios.ocremote.data.repository

import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "EventReducer"
private const val MAX_PENDING_DELTA_KEYS = 128
private const val MAX_PENDING_DELTA_CHARS = 65_536

internal fun compactSessionForCache(session: Session): Session = session.copy(
    summary = session.summary?.copy(diffs = null),
    permission = null,
)

private data class PendingDeltaKey(
    val sessionId: String,
    val messageId: String,
    val partId: String,
)

data class DirectoryScope(val serverId: String, val directory: String, val workspaceId: String? = null)

enum class PromptDeliveryState { ADMITTED, PROMOTED }
data class PromptDeliveryInfo(val sessionId: String, val state: PromptDeliveryState)
enum class V2InboxState { QUEUED, DELIVERED, CANCELLED }
/** Retains admission payload/time after delivery or cancellation; missing admission leaves these null/zero. */
data class V2InboxInfo(
    val sessionId: String,
    val state: V2InboxState,
    val delivery: String? = null,
    val payload: kotlinx.serialization.json.JsonElement? = null,
    val timestamp: Long = 0,
    val itemType: String? = null,
)
data class WorkspaceScope(val serverId: String, val workspaceId: String)

/** Reducer-local write token, independent of coarse server timestamps and StateFlow equality. */
internal data class SessionShareRevision(val serverId: String, val sessionId: String, val revision: Long)

/**
 * Event Reducer - processes SSE events and updates app state
 * 
 * This is the central state management for the app.
 * All SSE events flow through here and mutate the reactive state.
 * 
 * One instance is owned by ServerEventStore for each server. Remote IDs are unique
 * only within that instance; cloned/imported server databases can share IDs.
 * 
 * Similar to the event-reducer.ts in the WebUI.
 */
class EventReducer(private val collectScopedEvidence: Boolean = true) {
    // Auxiliary history reducers disable this collector, preventing recursive store creation.
    private val scopedSubagents = if (collectScopedEvidence) SubagentEvidenceStore() else null
    internal val subagentEvidence = scopedSubagents?.state
        ?: MutableStateFlow<Map<String, ScopedSubagentEvidence>>(emptyMap()).asStateFlow()
    internal fun captureSubagentRevision(serverId: String) = scopedSubagents?.capture(serverId) ?: 0L
    internal fun reconcileSubagentStatuses(serverId: String, expected: Long, values: Map<String, SessionStatus>,
        unknown: Set<String> = emptySet()) = scopedSubagents?.statuses(serverId, expected, values, unknown) ?: false
    internal fun reconcileSubagentPending(serverId: String, expected: Long, sessionIds: Set<String>,
        values: List<PendingInteraction>) = scopedSubagents?.pending(serverId, expected, sessionIds, values) ?: false
    private val _fileChanges = kotlinx.coroutines.flow.MutableSharedFlow<dev.minios.ocremote.domain.model.ServerFileChange>(
        extraBufferCapacity = 64, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val fileChanges: kotlinx.coroutines.flow.SharedFlow<dev.minios.ocremote.domain.model.ServerFileChange> = _fileChanges
    private val _terminalChanges = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, String>>(
        extraBufferCapacity = 64, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val terminalChanges: kotlinx.coroutines.flow.SharedFlow<Pair<String, String>> = _terminalChanges
    private val _artifactChanges = kotlinx.coroutines.flow.MutableSharedFlow<String?>(extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    val artifactChanges: kotlinx.coroutines.flow.SharedFlow<String?> = _artifactChanges
    private val _sessionDetailsChanges = kotlinx.coroutines.flow.MutableSharedFlow<String?>(extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    val sessionDetailsChanges: kotlinx.coroutines.flow.SharedFlow<String?> = _sessionDetailsChanges
    private val _runningJobs = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    internal val runningJobs: kotlinx.coroutines.flow.SharedFlow<Pair<String, String>> = _runningJobs
    private val pendingLock = Any()
    private var pendingRevision = 0L
    private val v2InboxLock = Any()
    private var v2InboxRevision = 0L
    private val deltaLock = Any()
    private val pendingDeltas = LinkedHashMap<PendingDeltaKey, StringBuilder>()
    private val removedMessageLock = Any()
    private val removedMessageSessions = mutableMapOf<String, String>()
    
    // ============ State ============
    
    /** Maps serverId → set of sessionIds belonging to that server */
    private val _serverSessions = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val serverSessions: StateFlow<Map<String, Set<String>>> = _serverSessions.asStateFlow()
    
    private val _sessions = MutableStateFlow<List<Session>>(emptyList())
    val sessions: StateFlow<List<Session>> = _sessions.asStateFlow()
    // Accessed only under pendingLock, like every session writer. Never reset the sequence on clear:
    // deleting/reloading an identical session must not make a pending URL-only acknowledgement current.
    private var nextSessionRevision = 0L
    private val sessionRevisions = mutableMapOf<String, Long>()
    private fun advanceSessionRevision(sessionId: String) {
        sessionRevisions[sessionId] = ++nextSessionRevision
    }

    internal fun captureSessionShareRevision(serverId: String, sessionId: String): SessionShareRevision? = synchronized(pendingLock) {
        if (sessionId !in _serverSessions.value[serverId].orEmpty() || _sessions.value.none { it.id == sessionId }) null
        else sessionRevisions[sessionId]?.let { SessionShareRevision(serverId, sessionId, it) }
    }

    /** A URL has no snapshot timestamp. Change only share, iff no source-session write intervened. */
    internal fun updateSessionShareIfUnchanged(expected: SessionShareRevision, share: Session.Share): Boolean = synchronized(pendingLock) {
        if (expected.sessionId !in _serverSessions.value[expected.serverId].orEmpty() ||
            sessionRevisions[expected.sessionId] != expected.revision) return@synchronized false
        val sessions = _sessions.value
        val index = sessions.indexOfFirst { it.id == expected.sessionId }
        if (index < 0) return@synchronized false
        val updated = sessions[index].copy(share = share)
        advanceSessionRevision(expected.sessionId)
        _sessions.value = sessions.toMutableList().also { it[index] = updated }
        true
    }
    // Monotonic location epochs preserve A→B→A moves even when session StateFlow conflates them.
    private val _sessionLocationRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    val sessionLocationRevisions = _sessionLocationRevisions.asStateFlow()
    private fun advanceSessionLocations(ids: Set<String>) {
        _sessionLocationRevisions.update { revisions ->
            revisions + ids.associateWith { (revisions[it] ?: 0L) + 1L }
        }
    }
    
    private val _sessionStatuses = MutableStateFlow<Map<String, SessionStatus>>(emptyMap())
    val sessionStatuses: StateFlow<Map<String, SessionStatus>> = _sessionStatuses.asStateFlow()
    private val statusLock = Any()
    private var statusRevision = 0L
    private fun writeSessionStatuses(transform: (Map<String, SessionStatus>) -> Map<String, SessionStatus>) =
        synchronized(statusLock) {
            statusRevision++
            _sessionStatuses.value = transform(_sessionStatuses.value)
        }
    internal fun captureSessionStatusRevision(): Long = synchronized(statusLock) { statusRevision }
    /** Do not overwrite SSE (including Busy → Idle → Busy ABA) with an older REST snapshot. */
    internal fun reconcileChildStatuses(expected: Long, statuses: Map<String, SessionStatus>): Boolean =
        synchronized(statusLock) {
            if (statusRevision != expected) false else {
                writeSessionStatuses { it + statuses }
                true
            }
        }
    
    private val _messages = MutableStateFlow<Map<String, List<Message>>>(emptyMap()) // sessionId -> messages
    val messages: StateFlow<Map<String, List<Message>>> = _messages.asStateFlow()
    
    private val _parts = MutableStateFlow<Map<String, List<Part>>>(emptyMap()) // messageId -> parts
    val parts: StateFlow<Map<String, List<Part>>> = _parts.asStateFlow()
    
    private val _sessionDiffs = MutableStateFlow<Map<String, List<FileDiff>>>(emptyMap())
    val sessionDiffs: StateFlow<Map<String, List<FileDiff>>> = _sessionDiffs.asStateFlow()

    private val _sessionErrors = MutableStateFlow<Map<String, Message.Assistant.ErrorInfo>>(emptyMap())
    val sessionErrors: StateFlow<Map<String, Message.Assistant.ErrorInfo>> = _sessionErrors.asStateFlow()
    
    private val _pendingInteractions = MutableStateFlow<List<PendingInteraction>>(emptyList())
    val pendingInteractions: StateFlow<List<PendingInteraction>> = _pendingInteractions.asStateFlow()
    
    private val _todos = MutableStateFlow<Map<String, List<SseEvent.TodoUpdated.Todo>>>(emptyMap())
    val todos: StateFlow<Map<String, List<SseEvent.TodoUpdated.Todo>>> = _todos.asStateFlow()
    
    private val _vcsBranches = MutableStateFlow<Map<DirectoryScope, String?>>(emptyMap())
    val vcsBranches: StateFlow<Map<DirectoryScope, String?>> = _vcsBranches.asStateFlow()
    
    private val _projectInfo = MutableStateFlow<Map<DirectoryScope, Project>>(emptyMap())
    val projectInfo: StateFlow<Map<DirectoryScope, Project>> = _projectInfo.asStateFlow()

    private val _promptDeliveries = MutableStateFlow<Map<String, PromptDeliveryInfo>>(emptyMap())
    val promptDeliveries: StateFlow<Map<String, PromptDeliveryInfo>> = _promptDeliveries.asStateFlow()

    /** Inbox ID -> lifecycle, separate from confirmed transcript and legacy prompt admission. */
    private val _v2Inbox = MutableStateFlow<Map<String, V2InboxInfo>>(emptyMap())
    val v2Inbox: StateFlow<Map<String, V2InboxInfo>> = _v2Inbox.asStateFlow()

    private val _workspaceStatuses = MutableStateFlow<Map<WorkspaceScope, String>>(emptyMap())
    val workspaceStatuses: StateFlow<Map<WorkspaceScope, String>> = _workspaceStatuses.asStateFlow()
    
    // ============ Event Processing ============
    
    /**
     * Process an SSE event and update state.
     * @param event The SSE event to process
     * @param serverId The server this event came from (used for session tracking)
     */
    fun processEvent(event: SseEvent, serverId: String, directory: String? = null, workspaceId: String? = null) {
        scopedSubagents?.event(serverId, event)
        when (event) {
            is SseEvent.SessionDetailsChanged -> { _sessionDetailsChanges.tryEmit(event.sessionId) }
            is SseEvent.BackgroundJobRunning -> {
                _runningJobs.tryEmit(serverId to event.sessionId)
                if (event.shell) _sessionDetailsChanges.tryEmit(event.sessionId)
            }
            is SseEvent.BackgroundJobEnded -> { if (event.shell) _sessionDetailsChanges.tryEmit(null) }
            is SseEvent.ArtifactsChanged -> { _artifactChanges.tryEmit(event.directory) }
            is SseEvent.ServerCatalogChanged -> Unit
            is SseEvent.PersistentTerminalsChanged -> { _terminalChanges.tryEmit(serverId to event.sessionId) }
            is SseEvent.ServerConnected -> handleServerConnected()
            is SseEvent.ServerHeartbeat -> { /* No-op */ }
            is SseEvent.ServerInstanceDisposed -> handleServerInstanceDisposed(event, serverId)
            is SseEvent.GlobalDisposed -> clearTransientForServer(serverId)
            is SseEvent.WorkspaceStatus -> _workspaceStatuses.update {
                it + (WorkspaceScope(serverId, event.workspaceId) to event.status)
            }
            is SseEvent.WorkspaceReady -> event.workspaceId?.let { workspaceId ->
                _workspaceStatuses.update { it + (WorkspaceScope(serverId, workspaceId) to "connected") }
            }
            is SseEvent.WorkspaceFailed -> event.workspaceId?.let { workspaceId ->
                _workspaceStatuses.update { it + (WorkspaceScope(serverId, workspaceId) to "error") }
            }
            is SseEvent.WorktreeReady, is SseEvent.WorktreeFailed -> Unit
            
            is SseEvent.SessionCreated -> handleSessionCreated(event, serverId)
            is SseEvent.SkillActivated -> {
                trackSession(serverId, event.message.info.sessionId)
                mergeMessages(event.message.info.sessionId, listOf(event.message))
            }
            is SseEvent.FileSystemChanged -> _fileChanges.tryEmit(
                dev.minios.ocremote.domain.model.ServerFileChange(serverId, event.directory, event.file, event.event),
            ).let { Unit }
            is SseEvent.SessionUpdated -> handleSessionUpdated(event, serverId)
            is SseEvent.SessionArchiveChanged -> updateSessionSelection(serverId, event.sessionId, event.timestamp) {
                if (event.timestamp < it.time.updated) it
                else it.copy(time = it.time.copy(archived = if (event.archived) event.timestamp else null))
            }
            is SseEvent.SessionAgentSelected -> updateSessionSelection(serverId, event.sessionId, event.timestamp) {
                it.copy(agent = event.agent)
            }
            is SseEvent.SessionModelSelected -> updateSessionSelection(serverId, event.sessionId, event.timestamp) {
                it.copy(model = event.model)
            }
            is SseEvent.SessionRevertStaged -> updateSessionSelection(serverId, event.sessionId, event.timestamp) {
                it.copy(revert = event.revert)
            }
            is SseEvent.SessionRevertCleared -> updateSessionSelection(serverId, event.sessionId, event.timestamp) {
                it.copy(revert = null)
            }
            is SseEvent.SessionRevertCommitted -> {
                updateSessionSelection(serverId, event.sessionId, event.timestamp) { it.copy(revert = null) }
                val messages = _messages.value[event.sessionId].orEmpty()
                val boundary = messages.indexOfFirst { it.id == event.to }
                // Missing boundaries and inbox sequence pruning require authoritative reconciliation.
                if (boundary >= 0) messages.drop(boundary).forEach {
                    handleMessageRemoved(SseEvent.MessageRemoved(event.sessionId, it.id))
                }
            }
            is SseEvent.SessionRenamed -> updateSessionSelection(serverId, event.sessionId, event.timestamp) { it.copy(title = event.title) }
            is SseEvent.SessionMetadataUpdated -> updateSessionSelection(serverId, event.sessionId, event.timestamp) {
                it.copy(metadata = event.metadata)
            }
            is SseEvent.SessionMoved -> updateSessionSelection(serverId, event.sessionId, event.timestamp) {
                it.copy(directory = event.directory, workspaceId = event.workspaceId, projectId = event.projectId.ifBlank { it.projectId })
            }
            is SseEvent.SessionDeleted -> handleSessionDeleted(event)
            is SseEvent.SessionStatus -> handleSessionStatus(event, serverId)
            is SseEvent.SessionIdle -> handleSessionIdle(event, serverId)
            is SseEvent.SessionCompacted -> Unit
            is SseEvent.SessionDiff -> handleSessionDiff(event)
            is SseEvent.SessionError -> handleSessionError(event)
            is SseEvent.PromptAdmitted -> {
                trackSession(serverId, event.sessionId)
                _promptDeliveries.update {
                    it + (event.messageId to PromptDeliveryInfo(event.sessionId, PromptDeliveryState.ADMITTED))
                }
            }
            is SseEvent.Prompted -> handleNextPrompted(event, serverId)
            is SseEvent.PromptEnqueued -> synchronized(v2InboxLock) {
                v2InboxRevision++
                trackSession(serverId, event.sessionId)
                _v2Inbox.update { current ->
                    val previous = current[event.messageId]
                    if (previous != null && previous.state != V2InboxState.QUEUED) current
                    else current + (event.messageId to V2InboxInfo(event.sessionId, V2InboxState.QUEUED,
                        event.delivery, event.prompt, event.timestamp, event.itemType))
                }
                if (event.itemType == "user" && _v2Inbox.value[event.messageId]?.state == V2InboxState.QUEUED) _promptDeliveries.update {
                    it + (event.messageId to PromptDeliveryInfo(event.sessionId, PromptDeliveryState.ADMITTED))
                }
            }
            is SseEvent.PromptDelivered -> synchronized(v2InboxLock) {
                v2InboxRevision++
                trackSession(serverId, event.sessionId)
                _v2Inbox.update {
                    val previous = it[event.messageId]
                    it + (event.messageId to (previous?.copy(state = V2InboxState.DELIVERED)
                        ?: V2InboxInfo(event.sessionId, V2InboxState.DELIVERED)))
                }
                if (_v2Inbox.value[event.messageId]?.itemType in listOf(null, "user")) _promptDeliveries.update {
                    it + (event.messageId to PromptDeliveryInfo(event.sessionId, PromptDeliveryState.PROMOTED))
                }
            }
            is SseEvent.PromptCancelled -> synchronized(v2InboxLock) {
                v2InboxRevision++
                trackSession(serverId, event.sessionId)
                _v2Inbox.update {
                    val previous = it[event.messageId]
                    it + (event.messageId to (previous?.copy(state = V2InboxState.CANCELLED)
                        ?: V2InboxInfo(event.sessionId, V2InboxState.CANCELLED)))
                }
                _promptDeliveries.update { it - event.messageId }
            }
            is SseEvent.InboxDeliveryChanged -> synchronized(v2InboxLock) {
                v2InboxRevision++
                trackSession(serverId, event.sessionId)
                _v2Inbox.update { current ->
                    val previous = current[event.inboxId] ?: return@update current
                    if (previous.state != V2InboxState.QUEUED) current
                    else current + (event.inboxId to previous.copy(delivery = event.delivery))
                }
            }
            is SseEvent.NextStepStarted -> handleNextStepStarted(event, serverId)
            is SseEvent.NextStepEnded -> handleNextStepEnded(event)
            is SseEvent.NextStepFailed -> handleNextStepFailed(event)
            is SseEvent.NextAgentSwitched -> updateMessage(event.sessionId, event.messageId) { message ->
                when (message) {
                    is Message.User -> message.copy(agent = event.agent)
                    is Message.Assistant -> message.copy(agent = event.agent)
                }
            }
            is SseEvent.NextModelSwitched -> updateMessage(event.sessionId, event.messageId) { message ->
                val model = event.model.jsonObject
                when (message) {
                    is Message.User -> message.copy(
                        model = Message.User.Model(
                            model["providerID"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            model["modelID"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        ),
                        variant = model["variant"]?.jsonPrimitive?.contentOrNull,
                    )
                    is Message.Assistant -> message.copy(
                        providerId = model["providerID"]?.jsonPrimitive?.contentOrNull,
                        modelId = model["modelID"]?.jsonPrimitive?.contentOrNull,
                        variant = model["variant"]?.jsonPrimitive?.contentOrNull,
                    )
                }
            }
            is SseEvent.NextContextUpdated -> handleMessagePartUpdated(SseEvent.MessagePartUpdated(Part.Text(
                "${event.messageId}-context", event.sessionId, event.messageId, event.text,
                time = Part.Text.Time(event.timestamp, event.timestamp),
            )))
            is SseEvent.NextSynthetic -> handleMessagePartUpdated(SseEvent.MessagePartUpdated(Part.Text(
                "${event.messageId}-synthetic", event.sessionId, event.messageId, event.text, synthetic = true,
                time = Part.Text.Time(event.timestamp, event.timestamp),
            )))
            is SseEvent.NextShellStarted -> handleNextShellStarted(event, serverId)
            is SseEvent.NextShellEnded -> handleNextShellEnded(event)
            is SseEvent.NextTextStarted -> handleMessagePartUpdated(SseEvent.MessagePartUpdated(
                Part.Text(event.textId, event.sessionId, event.messageId, time = Part.Text.Time(event.timestamp)),
            ))
            is SseEvent.NextTextDelta -> handleMessagePartDelta(SseEvent.MessagePartDelta(
                event.sessionId, event.messageId, event.textId, "text", event.delta,
            ))
            is SseEvent.NextTextEnded -> handleMessagePartUpdated(SseEvent.MessagePartUpdated(
                Part.Text(event.textId, event.sessionId, event.messageId, event.text, time = Part.Text.Time(event.timestamp, event.timestamp)),
            ), authoritative = true)
            is SseEvent.NextReasoningStarted -> handleMessagePartUpdated(SseEvent.MessagePartUpdated(
                Part.Reasoning(event.reasoningId, event.sessionId, event.messageId, time = Part.Reasoning.Time(event.timestamp)),
            ))
            is SseEvent.NextReasoningDelta -> handleMessagePartDelta(SseEvent.MessagePartDelta(
                event.sessionId, event.messageId, event.reasoningId, "text", event.delta,
            ))
            is SseEvent.NextReasoningEnded -> handleMessagePartUpdated(SseEvent.MessagePartUpdated(
                Part.Reasoning(event.reasoningId, event.sessionId, event.messageId, event.text, time = Part.Reasoning.Time(event.timestamp, event.timestamp)),
            ), authoritative = true)
            is SseEvent.NextToolInputStarted -> handleNextToolInputStarted(event)
            is SseEvent.NextToolInputDelta -> handleNextToolInputDelta(event)
            is SseEvent.NextToolInputEnded -> handleNextToolInputEnded(event)
            is SseEvent.NextToolCalled -> handleNextToolCalled(event)
            is SseEvent.NextToolProgress -> handleNextToolProgress(event)
            is SseEvent.NextToolSuccess -> handleNextToolSuccess(event)
            is SseEvent.NextToolFailed -> handleNextToolFailed(event)
            
            is SseEvent.MessageUpdated -> handleMessageUpdated(event)
            is SseEvent.MessageContentUpdated -> {
                if (!isMessageRemoved(event.messageId)) {
                    trackSession(serverId, event.sessionId)
                    synchronized(deltaLock) {
                        pendingDeltas.keys.removeAll { it.messageId == event.messageId }
                    }
                    _parts.update { it + (event.messageId to event.parts) }
                }
            }
            is SseEvent.MessageRemoved -> handleMessageRemoved(event)
            
            is SseEvent.MessagePartUpdated -> handleMessagePartUpdated(event)
            is SseEvent.MessagePartDelta -> handleMessagePartDelta(event)
            is SseEvent.MessagePartRemoved -> handleMessagePartRemoved(event)
            
            is SseEvent.PermissionAsked -> handlePermissionAsked(event, serverId)
            is SseEvent.PermissionReplied -> handlePermissionReplied(event)
            
            is SseEvent.QuestionAsked -> handleQuestionAsked(event, serverId)
            is SseEvent.QuestionReplied -> handleQuestionReplied(event)
            is SseEvent.QuestionRejected -> handleQuestionRejected(event)
            
            is SseEvent.TodoUpdated -> handleTodoUpdated(event)
            is SseEvent.VcsBranchUpdated -> handleVcsBranchUpdated(event, serverId, directory, workspaceId)
            is SseEvent.LspUpdated -> { /* LSP events not needed in mobile */ }
            is SseEvent.ProjectUpdated -> handleProjectUpdated(event, serverId, directory, workspaceId)
        }
    }
    
    // ============ Server Events ============
    
    private fun handleServerConnected() {
        if (BuildConfig.DEBUG) Log.d(TAG, "Server connected")
    }
    
    private fun handleServerInstanceDisposed(event: SseEvent.ServerInstanceDisposed, serverId: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, "Server instance disposed")
        _vcsBranches.update { current -> current.filterKeys { it.serverId != serverId || it.directory != event.directory } }
        _projectInfo.update { current -> current.filterKeys { it.serverId != serverId || it.directory != event.directory } }
    }
    
    // ============ Session Events ============

    private fun updateSessionSelection(
        serverId: String,
        sessionId: String,
        timestamp: Long,
        transform: (Session) -> Session,
    ) = synchronized(pendingLock) {
        scopedSubagents?.selection(serverId, sessionId, timestamp, transform)
        trackSession(serverId, sessionId)
        val previous = _sessions.value.firstOrNull { it.id == sessionId }
        if (previous != null && (timestamp <= 0 || timestamp >= previous.time.updated)) advanceSessionRevision(sessionId)
        _sessions.update { sessions ->
            sessions.map {
                if (it.id != sessionId || timestamp > 0 && timestamp < it.time.updated) it else transform(it).let { updated ->
                    updated.copy(time = updated.time.copy(updated = maxOf(updated.time.updated, timestamp)))
                }
            }.sortedByDescending { it.time.updated }
        }
        val current = _sessions.value.firstOrNull { it.id == sessionId }
        if (previous != null && current != null && (previous.workspaceId != current.workspaceId || previous.directory != current.directory)) {
            advanceSessionLocations(setOf(sessionId))
            removePendingForSessions(setOf(sessionId))
        }
    }
    
    private fun handleSessionCreated(event: SseEvent.SessionCreated, serverId: String) {
        upsertSession(serverId, event.info)
        writeSessionStatuses { current ->
            if (event.info.id in current) current else current + (event.info.id to SessionStatus.Idle)
        }
    }

    private fun handleNextPrompted(
        event: SseEvent.Prompted,
        serverId: String,
    ) {
        trackSession(serverId, event.sessionId)
        _promptDeliveries.update {
            it + (event.messageId to PromptDeliveryInfo(event.sessionId, PromptDeliveryState.PROMOTED))
        }
        val timestamp = event.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()
        handleMessageUpdated(SseEvent.MessageUpdated(Message.User(
            id = event.messageId,
            sessionId = event.sessionId,
            time = TimeInfo(timestamp),
        )))
        val prompt = event.prompt?.jsonObject ?: return
        prompt["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { text ->
            handleMessagePartUpdated(SseEvent.MessagePartUpdated(Part.Text(
                id = "${event.messageId}-prompt",
                sessionId = event.sessionId,
                messageId = event.messageId,
                text = text,
                time = Part.Text.Time(timestamp, timestamp),
            )))
        }
        prompt["files"]?.jsonArray?.forEachIndexed { index, element ->
            val file = element.jsonObject
            handleMessagePartUpdated(SseEvent.MessagePartUpdated(Part.File(
                id = "${event.messageId}-file-$index",
                sessionId = event.sessionId,
                messageId = event.messageId,
                mime = "application/octet-stream",
                filename = file["name"]?.jsonPrimitive?.contentOrNull,
                url = file["uri"]?.jsonPrimitive?.contentOrNull,
                source = file["source"],
            )))
        }
    }

    private fun handleNextStepStarted(event: SseEvent.NextStepStarted, serverId: String) {
        trackSession(serverId, event.sessionId)
        val model = event.model.jsonObject
        val parentId = _messages.value[event.sessionId]
            ?.filterIsInstance<Message.User>()
            ?.maxByOrNull { it.time.created }
            ?.id
            ?: ""
        handleMessageUpdated(SseEvent.MessageUpdated(Message.Assistant(
            id = event.assistantMessageId,
            sessionId = event.sessionId,
            time = TimeInfo(event.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()),
            parentId = parentId,
            providerId = model["providerID"]?.jsonPrimitive?.contentOrNull,
            modelId = model["modelID"]?.jsonPrimitive?.contentOrNull,
            variant = model["variant"]?.jsonPrimitive?.contentOrNull,
            agent = event.agent,
        )))
        writeSessionStatuses { it + (event.sessionId to SessionStatus.Busy) }
    }

    private fun handleNextStepEnded(event: SseEvent.NextStepEnded) {
        val existing = _messages.value[event.sessionId]
            ?.filterIsInstance<Message.Assistant>()
            ?.firstOrNull { it.id == event.assistantMessageId }
            ?: return
        val tokens = event.tokens.jsonObject
        val cache = tokens["cache"]?.jsonObject
        handleMessageUpdated(SseEvent.MessageUpdated(existing.copy(
            time = existing.time.copy(completed = event.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()),
            finish = event.finish,
            cost = event.cost,
            tokens = Message.Assistant.Tokens(
                input = tokens["input"]?.jsonPrimitive?.intOrNull ?: 0,
                output = tokens["output"]?.jsonPrimitive?.intOrNull ?: 0,
                reasoning = tokens["reasoning"]?.jsonPrimitive?.intOrNull ?: 0,
                cache = Message.Assistant.Tokens.Cache(
                    read = cache?.get("read")?.jsonPrimitive?.intOrNull ?: 0,
                    write = cache?.get("write")?.jsonPrimitive?.intOrNull ?: 0,
                ),
            ),
        )))
    }

    private fun updateMessage(sessionId: String, messageId: String, transform: (Message) -> Message) {
        _messages.update { current ->
            val messages = current[sessionId].orEmpty()
            if (messages.none { it.id == messageId }) current
            else current + (sessionId to messages.map { if (it.id == messageId) transform(it) else it })
        }
    }

    private fun handleNextStepFailed(event: SseEvent.NextStepFailed) {
        val error = event.error.jsonObject
        updateMessage(event.sessionId, event.assistantMessageId) { message ->
            val assistant = message as? Message.Assistant ?: return@updateMessage message
            assistant.copy(
                time = assistant.time.copy(completed = event.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()),
                error = Message.Assistant.ErrorInfo(
                    name = error["name"]?.jsonPrimitive?.contentOrNull ?: "Error",
                    data = error["data"] ?: event.error,
                ),
            )
        }
    }

    private fun handleNextShellStarted(event: SseEvent.NextShellStarted, serverId: String) {
        if (event.standalone) {
            trackSession(serverId, event.sessionId)
            handleMessageUpdated(SseEvent.MessageUpdated(Message.Assistant(
                id = event.messageId,
                sessionId = event.sessionId,
                time = TimeInfo(event.timestamp),
                parentId = "",
            )))
        }
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(Part.Tool(
            id = event.callId,
            sessionId = event.sessionId,
            messageId = event.messageId,
            callId = event.callId,
            tool = "bash",
            state = ToolState.Running(
                input = mapOf("command" to JsonPrimitive(event.command)),
                title = event.command.takeIf { event.standalone },
                metadata = (event.metadata as? JsonObject),
                time = ToolState.Running.Time(event.timestamp),
            ),
        )))
    }

    private fun handleNextShellEnded(event: SseEvent.NextShellEnded) {
        val existing = _parts.value.values.asSequence().flatten()
            .filterIsInstance<Part.Tool>()
            .firstOrNull { it.sessionId == event.sessionId && it.callId == event.callId }
            ?: return
        val running = existing.state as? ToolState.Running ?: return
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(existing.copy(
            state = ToolState.Completed(
                input = running.input,
                output = event.output,
                title = running.title,
                metadata = running.metadata.orEmpty() + (event.metadata as? JsonObject).orEmpty(),
                time = ToolState.Completed.Time(running.time?.start ?: event.timestamp, event.timestamp),
            ),
        )))
        if (event.metadata != null) {
            updateMessage(event.sessionId, existing.messageId) { message ->
                if (message is Message.Assistant) message.copy(time = message.time.copy(completed = event.timestamp))
                else message
            }
        }
    }

    private fun findToolPart(messageId: String, callId: String): Part.Tool? =
        _parts.value[messageId]?.filterIsInstance<Part.Tool>()?.firstOrNull { it.callId == callId }

    private fun handleNextToolInputStarted(event: SseEvent.NextToolInputStarted) {
        if (findToolPart(event.messageId, event.callId) != null) return
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(Part.Tool(
            id = event.callId,
            sessionId = event.sessionId,
            messageId = event.messageId,
            callId = event.callId,
            tool = event.name,
            state = ToolState.Pending(),
        )))
    }

    private fun handleNextToolInputDelta(event: SseEvent.NextToolInputDelta) {
        val existing = findToolPart(event.messageId, event.callId) ?: return
        val pending = existing.state as? ToolState.Pending ?: return
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(existing.copy(
            state = pending.copy(raw = pending.raw.orEmpty() + event.delta),
        )))
    }

    private fun handleNextToolInputEnded(event: SseEvent.NextToolInputEnded) {
        val existing = findToolPart(event.messageId, event.callId) ?: return
        val input = runCatching { Json.parseToJsonElement(event.text).jsonObject }.getOrDefault(emptyMap())
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(existing.copy(
            state = when (val state = existing.state) {
                is ToolState.Pending -> ToolState.Pending(input = input, raw = event.text)
                is ToolState.Running -> state.copy(input = input)
                is ToolState.Completed -> state.copy(input = input)
                is ToolState.Error -> state.copy(input = input)
            },
        )))
    }

    private fun handleNextToolCalled(event: SseEvent.NextToolCalled) {
        val existing = findToolPart(event.messageId, event.callId)
        if (existing?.state is ToolState.Completed || existing?.state is ToolState.Error) return
        val running = existing?.state as? ToolState.Running
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(Part.Tool(
            id = existing?.id ?: event.callId,
            sessionId = event.sessionId,
            messageId = event.messageId,
            callId = event.callId,
            tool = event.tool.ifBlank { existing?.tool.orEmpty() },
            state = ToolState.Running(
                input = event.input.jsonObject,
                title = running?.title,
                metadata = running?.metadata,
                time = ToolState.Running.Time(event.timestamp),
            ),
        )))
    }

    private fun toolContentText(content: kotlinx.serialization.json.JsonElement): String =
        content.jsonArray.mapNotNull { item ->
            item.jsonObject.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "text" }
                ?.get("text")?.jsonPrimitive?.contentOrNull
        }.joinToString("\n")

    private fun toolMetadata(structured: kotlinx.serialization.json.JsonElement, output: String): Map<String, kotlinx.serialization.json.JsonElement> =
        structured.jsonObject + if (output.isNotBlank()) mapOf("output" to JsonPrimitive(output)) else emptyMap()

    private fun handleNextToolProgress(event: SseEvent.NextToolProgress) {
        val existing = findToolPart(event.messageId, event.callId) ?: return
        if (existing.state is ToolState.Completed || existing.state is ToolState.Error) return
        val input = when (val state = existing.state) {
            is ToolState.Pending -> state.input
            is ToolState.Running -> state.input
            is ToolState.Completed -> state.input
            is ToolState.Error -> state.input
        }
        val output = toolContentText(event.content)
        val start = (existing.state as? ToolState.Running)?.time?.start ?: event.timestamp
        val title = (existing.state as? ToolState.Running)?.title
        val metadata = (existing.state as? ToolState.Running)?.metadata.orEmpty() + toolMetadata(event.structured, output)
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(existing.copy(
            state = ToolState.Running(input, title = title, metadata = metadata, time = ToolState.Running.Time(start)),
        )))
    }

    private fun handleNextToolSuccess(event: SseEvent.NextToolSuccess) {
        val existing = findToolPart(event.messageId, event.callId) ?: return
        val running = existing.state as? ToolState.Running
        val input = running?.input ?: (existing.state as? ToolState.Pending)?.input.orEmpty()
        val output = toolContentText(event.content)
        val attachments = event.content.jsonArray.mapIndexedNotNull { index, item ->
            val file = item.jsonObject.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "file" } ?: return@mapIndexedNotNull null
            ToolState.Completed.Attachment(
                id = "${event.callId}-file-$index",
                sessionId = event.sessionId,
                messageId = event.messageId,
                mime = file["mime"]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream",
                filename = file["name"]?.jsonPrimitive?.contentOrNull,
                url = file["uri"]?.jsonPrimitive?.contentOrNull,
            )
        }
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(existing.copy(
            state = ToolState.Completed(
                input = input,
                output = output,
                title = running?.title,
                metadata = running?.metadata.orEmpty() + event.structured.jsonObject,
                time = ToolState.Completed.Time(running?.time?.start ?: event.timestamp, event.timestamp),
                attachments = attachments,
            ),
        )))
    }

    private fun handleNextToolFailed(event: SseEvent.NextToolFailed) {
        val existing = findToolPart(event.messageId, event.callId) ?: return
        val running = existing.state as? ToolState.Running
        val input = when (val state = existing.state) {
            is ToolState.Pending -> state.input
            is ToolState.Running -> state.input
            is ToolState.Completed -> state.input
            is ToolState.Error -> state.input
        }
        val metadata = when (val state = existing.state) {
            is ToolState.Running -> state.metadata
            is ToolState.Completed -> state.metadata
            is ToolState.Error -> state.metadata
            is ToolState.Pending -> null
        }.orEmpty() + (event.structured as? JsonObject).orEmpty()
        val errorObject = event.error.jsonObject
        val error = errorObject["message"]?.jsonPrimitive?.contentOrNull
            ?: errorObject["data"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?: event.error.toString()
        handleMessagePartUpdated(SseEvent.MessagePartUpdated(existing.copy(
            state = ToolState.Error(
                input = input,
                error = error,
                metadata = metadata,
                time = ToolState.Error.Time(running?.time?.start ?: event.timestamp, event.timestamp),
            ),
        )))
        (event.content as? JsonArray)?.forEachIndexed { index, item ->
            val content = item as? JsonObject ?: return@forEachIndexed
            val id = "${event.callId}:output:$index"
            val part = when (content["type"]?.jsonPrimitive?.contentOrNull) {
                "text" -> Part.Text(id, event.sessionId, event.messageId,
                    content["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                "file" -> Part.File(id, event.sessionId, event.messageId,
                    content["mime"]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream",
                    content["name"]?.jsonPrimitive?.contentOrNull,
                    content["uri"]?.jsonPrimitive?.contentOrNull, content)
                else -> null
            }
            part?.let { handleMessagePartUpdated(SseEvent.MessagePartUpdated(it)) }
        }
    }
    
    private fun handleSessionUpdated(event: SseEvent.SessionUpdated, serverId: String) {
        upsertSession(serverId, event.info)
    }

    fun upsertSession(serverId: String, session: Session) = setSessions(serverId, listOf(session))
    internal fun captureChildSessionRevision(serverId: String, sessionId: String): Long =
        scopedSubagents?.captureChild(serverId, sessionId) ?: 0L

    internal fun reconcileChildSession(serverId: String, session: Session, expected: Long): Boolean {
        if (scopedSubagents?.reconcileChild(serverId, session, expected) != true) return false
        // Keep general consumers populated, using the already merged scoped execution evidence.
        subagentEvidence.value[serverId]?.sessions?.get(session.id)?.let { setSessions(serverId, listOf(it)) }
        return true
    }

    /** Durable V2 lifecycle events carry execution evidence, unlike generic V1 Idle. */
    private fun recordSessionExecution(sessionId: String, timestamp: Long?, outcome: String?): Boolean =
        synchronized(pendingLock) {
            if (timestamp == null || timestamp <= 0) return@synchronized true
            val index = _sessions.value.indexOfFirst { it.id == sessionId }
            if (index < 0) return@synchronized true
            val session = _sessions.value[index]
            if (timestamp < maxOf(session.time.busy ?: 0, session.time.idle ?: 0)) return@synchronized false
            val updated = session.copy(
                outcome = outcome ?: session.outcome,
                time = session.time.copy(
                    updated = maxOf(session.time.updated, timestamp),
                    busy = if (outcome == null) timestamp else session.time.busy,
                    idle = if (outcome != null) timestamp else session.time.idle,
                ),
            )
            advanceSessionRevision(sessionId)
            _sessions.value = _sessions.value.toMutableList().also { it[index] = updated }.sortedByDescending { it.time.updated }
            true
        }
    
    /** Register a session as belonging to a server */
    private fun trackSession(serverId: String, sessionId: String) {
        _serverSessions.update { current ->
            val existing = current[serverId] ?: emptySet()
            current + (serverId to (existing + sessionId))
        }
    }
    
    /** HTTP acknowledgement may follow SSE; never remove a replacement session with the same ID. */
    internal fun acknowledgeSessionDeletion(serverId: String, session: Session): Boolean = synchronized(pendingLock) {
        val current = _sessions.value.firstOrNull { it.id == session.id } ?: return@synchronized true
        if (current.time.created != session.time.created) return@synchronized false
        processEvent(SseEvent.SessionDeleted(current), serverId)
        true
    }

    private fun handleSessionDeleted(event: SseEvent.SessionDeleted) {
        val sessionId = event.info.id
        val messageIds = _messages.value[sessionId].orEmpty().map { it.id }.toSet()
        synchronized(pendingLock) {
            advanceSessionLocations(setOf(sessionId))
            _serverSessions.update { current ->
                current.mapValues { (_, sessionIds) -> sessionIds - sessionId }
                    .filterValues { it.isNotEmpty() }
            }
            sessionRevisions.remove(sessionId)
            _sessions.update { it.filter { session -> session.id != sessionId } }
        }
        writeSessionStatuses { it - sessionId }
        _messages.update { it - sessionId }
        _parts.update { current ->
            current.filter { (messageId, parts) -> messageId !in messageIds && parts.none { it.sessionId == sessionId } }
        }
        _sessionDiffs.update { it - sessionId }
        _sessionErrors.update { it - sessionId }
        removePendingForSessions(setOf(sessionId))
        _todos.update { it - sessionId }
        synchronized(v2InboxLock) {
            _promptDeliveries.update { current -> current.filterValues { it.sessionId != sessionId } }
            _v2Inbox.update { current -> current.filterValues { it.sessionId != sessionId } }
            v2InboxRevision++
        }
        synchronized(deltaLock) {
            pendingDeltas.keys.removeAll { it.sessionId == sessionId }
        }
        synchronized(removedMessageLock) {
            removedMessageSessions.entries.removeAll { it.value == sessionId }
        }
    }
    
    private fun handleSessionStatus(event: SseEvent.SessionStatus, serverId: String) {
        trackSession(serverId, event.sessionId)
        if (event.status is SessionStatus.Busy && !recordSessionExecution(event.sessionId, event.timestamp, null)) return
        writeSessionStatuses { it + (event.sessionId to event.status) }
        if (event.status is SessionStatus.Busy) {
            _sessionErrors.update { it - event.sessionId }
        }
    }
    
    private fun handleSessionIdle(event: SseEvent.SessionIdle, serverId: String) {
        trackSession(serverId, event.sessionId)
        if (event.outcome != null && !recordSessionExecution(event.sessionId, event.timestamp, event.outcome)) return
        writeSessionStatuses { it + (event.sessionId to SessionStatus.Idle) }
    }
    
    private fun handleSessionDiff(event: SseEvent.SessionDiff) {
        _sessionDiffs.update { it + (event.sessionId to event.diff) }
    }
    
    private fun handleSessionError(event: SseEvent.SessionError) {
        Log.e(TAG, "Session ${event.sessionId} error: ${event.error.message}")
        event.sessionId?.let { sessionId ->
            if (!recordSessionExecution(sessionId, event.timestamp, "failed")) return@let
            _sessionErrors.update { it + (sessionId to event.error) }
            writeSessionStatuses { it + (sessionId to SessionStatus.Idle) }
        }
    }
    
    // ============ Message Events ============
    
    private fun handleMessageUpdated(event: SseEvent.MessageUpdated) {
        if (isMessageRemoved(event.info.id)) return
        val sessionId = event.info.sessionId
        _messages.update { current ->
            val sessionMessages = current[sessionId]?.toMutableList() ?: mutableListOf()
            val existingIndex = sessionMessages.indexOfFirst { it.id == event.info.id }
            
            if (existingIndex >= 0) {
                sessionMessages[existingIndex] = event.info
            } else {
                sessionMessages.add(event.info)
                sessionMessages.sortBy { it.time.created }
            }
            
            current + (sessionId to sessionMessages)
        }
    }
    
    private fun handleMessageRemoved(event: SseEvent.MessageRemoved) {
        synchronized(removedMessageLock) { removedMessageSessions[event.messageId] = event.sessionId }
        _messages.update { current ->
            val sessionMessages = current[event.sessionId]?.filter { it.id != event.messageId }
            if (sessionMessages != null) {
                if (sessionMessages.isEmpty()) current - event.sessionId else current + (event.sessionId to sessionMessages)
            } else {
                current
            }
        }
        _parts.update { it - event.messageId }
        synchronized(deltaLock) {
            pendingDeltas.keys.removeAll { it.messageId == event.messageId }
        }
    }

    private fun isMessageRemoved(messageId: String): Boolean =
        synchronized(removedMessageLock) { messageId in removedMessageSessions }
    
    // ============ Part Events ============
    
    private fun handleMessagePartUpdated(event: SseEvent.MessagePartUpdated, authoritative: Boolean = false) {
        val messageId = event.part.messageId
        if (isMessageRemoved(messageId)) return
        val key = PendingDeltaKey(event.part.sessionId, messageId, event.part.id)
        val buffered = synchronized(deltaLock) { pendingDeltas.remove(key)?.toString().orEmpty() }
        val updatedPart = if (!authoritative && buffered.isNotEmpty()) {
            applyTextDelta(event.part, buffered)
        } else {
            event.part
        }
        _parts.update { current ->
            val messageParts = current[messageId]?.toMutableList() ?: mutableListOf()
            val existingIndex = messageParts.indexOfFirst { it.id == updatedPart.id }
            
            if (existingIndex >= 0) {
                messageParts[existingIndex] = updatedPart
            } else {
                messageParts.add(updatedPart)
            }
            
            current + (messageId to messageParts)
        }
    }
    
    private fun handleMessagePartDelta(event: SseEvent.MessagePartDelta) {
        if (isMessageRemoved(event.messageId)) return
        if (event.field != "text") {
            if (BuildConfig.DEBUG) Log.d(TAG, "Ignoring unsupported delta field=${event.field} part=${event.partId}")
            return
        }
        var applied = false
        _parts.update { current ->
            val messageParts = current[event.messageId]?.toMutableList() ?: return@update current
            val partIndex = messageParts.indexOfFirst { it.id == event.partId }
            
            if (partIndex < 0) return@update current
            
            val part = messageParts[partIndex]
            val updatedPart = applyTextDelta(part, event.delta)
            if (updatedPart === part) return@update current

            messageParts[partIndex] = updatedPart
            applied = true
            current + (event.messageId to messageParts)
        }
        if (!applied) bufferDelta(event)
    }
    
    private fun handleMessagePartRemoved(event: SseEvent.MessagePartRemoved) {
        _parts.update { current ->
            val messageParts = current[event.messageId]?.filter { it.id != event.partId }
            if (messageParts != null) {
                if (messageParts.isEmpty()) current - event.messageId else current + (event.messageId to messageParts)
            } else {
                current
            }
        }
        synchronized(deltaLock) {
            pendingDeltas.remove(PendingDeltaKey(event.sessionId, event.messageId, event.partId))
        }
    }

    private fun applyTextDelta(part: Part, delta: String): Part = when (part) {
        is Part.Text -> part.copy(text = part.text + delta)
        is Part.Reasoning -> part.copy(text = part.text + delta)
        else -> part
    }

    private fun bufferDelta(event: SseEvent.MessagePartDelta) {
        synchronized(deltaLock) {
            val key = PendingDeltaKey(event.sessionId, event.messageId, event.partId)
            if (key !in pendingDeltas && pendingDeltas.size >= MAX_PENDING_DELTA_KEYS) {
                pendingDeltas.remove(pendingDeltas.keys.first())
            }
            val buffer = pendingDeltas.getOrPut(key) { StringBuilder() }
            val available = MAX_PENDING_DELTA_CHARS - buffer.length
            if (available > 0) buffer.append(event.delta.take(available))
        }
    }
    
    // ============ Permission Events ============
    
    private fun handlePermissionAsked(event: SseEvent.PermissionAsked, serverId: String) {
        trackSession(serverId, event.sessionId)
        upsertPending(PendingInteraction.Permission(event))
    }
    
    private fun handlePermissionReplied(event: SseEvent.PermissionReplied) {
        synchronized(pendingLock) {
            removePending(PendingInteraction.Permission::class.java, event.sessionId, event.requestId)
            pendingRevision++
        }
    }
    
    // ============ Question Events ============
    
    private fun handleQuestionAsked(event: SseEvent.QuestionAsked, serverId: String) {
        trackSession(serverId, event.sessionId)
        upsertPending(PendingInteraction.Question(event))
        Log.i(
            TAG,
            "Question pending: session=${event.sessionId} request=${event.id} " +
                "questions=${event.questions.size} pending=${_pendingInteractions.value.size}",
        )
    }
    
    private fun handleQuestionReplied(event: SseEvent.QuestionReplied) {
        synchronized(pendingLock) {
            removePending(PendingInteraction.Question::class.java, event.sessionId, event.requestId)
            pendingRevision++
            Log.i(
                TAG,
                "Question replied: session=${event.sessionId} request=${event.requestId} " +
                    "pending=${_pendingInteractions.value.size}",
            )
        }
    }
    
    private fun handleQuestionRejected(event: SseEvent.QuestionRejected) {
        synchronized(pendingLock) {
            removePending(PendingInteraction.Question::class.java, event.sessionId, event.requestId)
            pendingRevision++
            Log.i(
                TAG,
                "Question rejected: session=${event.sessionId} request=${event.requestId} " +
                    "pending=${_pendingInteractions.value.size}",
            )
        }
    }

    /**
     * Optimistically remove a question from the pending list.
     * Called after a successful API reply/reject, in case the SSE event doesn't arrive.
     */
    fun removeQuestion(sessionId: String, questionId: String) {
        synchronized(pendingLock) {
            removePending(PendingInteraction.Question::class.java, sessionId, questionId)
            pendingRevision++
            Log.i(
                TAG,
                "Question removed after REST success: session=$sessionId request=$questionId " +
                    "pending=${_pendingInteractions.value.size}",
            )
        }
    }

    fun removePermission(sessionId: String, permissionId: String) {
        synchronized(pendingLock) {
            removePending(PendingInteraction.Permission::class.java, sessionId, permissionId)
            pendingRevision++
        }
    }

    private fun upsertPending(interaction: PendingInteraction) {
        synchronized(pendingLock) {
            _pendingInteractions.update { current ->
                val index = current.indexOfFirst { it.sameIdentity(interaction) }
                if (index >= 0) current.toMutableList().apply { set(index, interaction) } else current + interaction
            }
            pendingRevision++
        }
    }

    private fun removePending(type: Class<out PendingInteraction>, sessionId: String, requestId: String) {
        _pendingInteractions.update { current ->
            current.filterNot { type.isInstance(it) && it.sessionId == sessionId && it.id == requestId }
        }
    }

    private fun removePendingForSessions(sessionIds: Set<String>) {
        synchronized(pendingLock) {
            _pendingInteractions.update { current -> current.filterNot { it.sessionId in sessionIds } }
            pendingRevision++
        }
    }

    fun pendingSnapshotRevision(): Long = synchronized(pendingLock) { pendingRevision }

    fun replacePendingRequests(
        serverId: String,
        permissions: List<SseEvent.PermissionAsked>,
        questions: List<SseEvent.QuestionAsked>,
        expectedRevision: Long,
    ): Boolean = synchronized(pendingLock) {
        if (pendingRevision != expectedRevision) return@synchronized false
        val sessionIds = _serverSessions.value[serverId].orEmpty() +
            permissions.map { it.sessionId } + questions.map { it.sessionId }
        sessionIds.forEach { trackSession(serverId, it) }
        replacePendingForSessionsLocked(sessionIds, permissions, questions)
        pendingRevision++
        true
    }

    fun replacePendingRequestsForSessions(
        sessionIds: Set<String>,
        permissions: List<SseEvent.PermissionAsked>,
        questions: List<SseEvent.QuestionAsked>,
        expectedRevision: Long,
    ): Boolean = synchronized(pendingLock) {
        if (pendingRevision != expectedRevision) return@synchronized false
        replacePendingForSessionsLocked(sessionIds, permissions, questions)
        pendingRevision++
        true
    }

    private fun replacePendingForSessionsLocked(
        sessionIds: Set<String>,
        permissions: List<SseEvent.PermissionAsked>,
        questions: List<SseEvent.QuestionAsked>,
    ) {
        val snapshot = (permissions.map { PendingInteraction.Permission(it) } +
            questions.map { PendingInteraction.Question(it) })
            .filter { it.sessionId in sessionIds }
            .associateBy { it.identityKey() }
        val retained = _pendingInteractions.value.mapNotNull { current ->
            if (current.sessionId !in sessionIds) current else snapshot[current.identityKey()]
        }
        val retainedKeys = retained.asSequence().map { it.identityKey() }.toSet()
        val additions = snapshot.values
            .filterNot { it.identityKey() in retainedKeys }
            .sortedWith(compareBy<PendingInteraction>({ it.sessionId }, { it.typeRank() }, { it.id }))
        _pendingInteractions.value = retained + additions
    }

    private fun PendingInteraction.sameIdentity(other: PendingInteraction): Boolean =
        identityKey() == other.identityKey()

    private fun PendingInteraction.identityKey(): Triple<String, Int, String> =
        Triple(sessionId, typeRank(), id)

    private fun PendingInteraction.typeRank(): Int = when (this) {
        is PendingInteraction.Permission -> 0
        is PendingInteraction.Question -> 1
    }

    fun replaceSessionStatuses(
        serverId: String,
        sessionIds: Set<String>,
        statuses: Map<String, SessionStatus>,
    ) {
        val scope = sessionIds + statuses.keys
        scope.forEach { trackSession(serverId, it) }
        writeSessionStatuses { current ->
            current + scope.associateWith { statuses[it] ?: SessionStatus.Idle }
        }
    }
    
    /** Capture before fetching the REST inbox so any intervening lifecycle event rejects the result. */
    fun captureV2InboxRevision(): Long = synchronized(v2InboxLock) { v2InboxRevision }

    /** Call only after DELETE succeeded and the message endpoint confirmed no transcript entry. */
    fun confirmV2InboxCancellation(sessionId: String, inboxId: String) = synchronized(v2InboxLock) {
        val previous = _v2Inbox.value[inboxId]
        if (previous != null && (previous.sessionId != sessionId || previous.state == V2InboxState.DELIVERED)) return@synchronized
        if (_messages.value[sessionId].orEmpty().any { it.id == inboxId }) return@synchronized
        _v2Inbox.update { it + (inboxId to (previous?.copy(state = V2InboxState.CANCELLED)
            ?: V2InboxInfo(sessionId, V2InboxState.CANCELLED))) }
        _promptDeliveries.update { it - inboxId }
        v2InboxRevision++
    }

    fun reconcileV2Inbox(
        sessionId: String,
        items: Map<String, V2InboxInfo>,
        expectedRevision: Long,
    ): Boolean = synchronized(v2InboxLock) {
        if (v2InboxRevision != expectedRevision) return@synchronized false
        val previous = _v2Inbox.value
        val retained = previous.filterValues { it.sessionId != sessionId || it.state != V2InboxState.QUEUED }
        // Terminal entries are tombstones: even a fresh REST response must not requeue them.
        val queued = items.filter { (id, info) ->
            info.sessionId == sessionId && info.state == V2InboxState.QUEUED && id !in retained
        }
        _v2Inbox.value = retained + queued
        _promptDeliveries.update { current ->
            current.filterNot { (id, info) ->
                info.sessionId == sessionId && info.state == PromptDeliveryState.ADMITTED &&
                    previous[id]?.let { it.sessionId == sessionId && it.state == V2InboxState.QUEUED } == true
            } + queued.filterValues { it.itemType == "user" }.mapValues { (id, info) ->
                current[id]?.takeIf { it.state == PromptDeliveryState.PROMOTED }
                    ?: PromptDeliveryInfo(info.sessionId, PromptDeliveryState.ADMITTED)
            }
        }
        v2InboxRevision++
        true
    }

    // ============ Batch Updates ============
    
    /**
     * Load initial session list for a server.
     * Registers all session IDs as belonging to the given serverId.
     */
    fun setSessions(serverId: String, sessions: List<Session>) = synchronized(pendingLock) {
        scopedSubagents?.sessions(serverId, sessions)
        val compactedSessions = sessions.map(::compactSessionForCache)
        val previous = _sessions.value.associateBy { it.id }
        val sessionIds = compactedSessions.map { it.id }.toSet()
        _serverSessions.update { current ->
            val existing = current[serverId] ?: emptySet()
            current + (serverId to (existing + sessionIds))
        }
        // Every session writer holds pendingLock, so revision changes and list publication are atomic.
        val updated = _sessions.value.toMutableList()
        for (session in compactedSessions) {
            val idx = updated.indexOfFirst { it.id == session.id }
            if (idx >= 0) {
                if (updated[idx].time.updated <= session.time.updated) {
                    advanceSessionRevision(session.id)
                    updated[idx] = session
                }
            } else {
                advanceSessionRevision(session.id)
                updated.add(session)
            }
        }
        _sessions.value = updated.sortedByDescending { it.time.updated }
        val changedContexts = _sessions.value.filter { current ->
            val old = previous[current.id]
            old != null && (old.workspaceId != current.workspaceId || old.directory != current.directory)
        }.mapTo(mutableSetOf()) { it.id }
        if (changedContexts.isNotEmpty()) {
            advanceSessionLocations(changedContexts)
            removePendingForSessions(changedContexts)
        }
    }

    /**
     * Manually update the session status.
     * Useful for optimistic updates (e.g. aborting a session).
     */
    fun updateSessionStatus(sessionId: String, status: SessionStatus) {
        writeSessionStatuses { it + (sessionId to status) }
        if (BuildConfig.DEBUG) Log.d(TAG, "Manually updated session $sessionId status to $status")
    }
    
    /**
     * Load messages for a session
     */
    fun mergeMessages(sessionId: String, messages: List<MessageWithParts>, serverId: String? = null) {
        // Only the actual request owner may attribute REST history; a bare session ID cannot.
        if (serverId != null) scopedSubagents?.history(serverId, sessionId, messages)
        val visibleMessages = messages.filterNot { isMessageRemoved(it.info.id) }
        _messages.update { current ->
            val merged = (current[sessionId].orEmpty() + visibleMessages.map { it.info })
                .associateBy { it.id }
                .values
                .sortedBy { it.time.created }
            if (merged.isEmpty()) current - sessionId else current + (sessionId to merged)
        }

        val partsMap = visibleMessages.associate { msg ->
            msg.info.id to msg.parts
        }
        _parts.update { current ->
            current + partsMap.mapValues { (messageId, loadedParts) ->
                mergeLoadedParts(current[messageId].orEmpty(), loadedParts)
            }
        }
    }

    /** Remove only locally cached history so the session can be fetched again without affecting server state. */
    fun clearSessionHistory(sessionId: String, serverId: String? = null) {
        if (serverId != null) scopedSubagents?.clearHistory(serverId, sessionId)
        val messageIds = _messages.value[sessionId].orEmpty().mapTo(mutableSetOf()) { it.id }
        _messages.update { it - sessionId }
        if (messageIds.isNotEmpty()) {
            _parts.update { current -> current - messageIds }
        }
        synchronized(removedMessageLock) {
            removedMessageSessions.entries.removeAll { it.value == sessionId }
        }
    }

    private fun mergeLoadedParts(current: List<Part>, loaded: List<Part>): List<Part> {
        val currentById = current.associateBy { it.id }
        val merged = loaded.map { loadedPart ->
            when (val currentPart = currentById[loadedPart.id]) {
                is Part.Text -> if (loadedPart is Part.Text && currentPart.text.length > loadedPart.text.length) currentPart else loadedPart
                is Part.Reasoning -> if (loadedPart is Part.Reasoning && currentPart.text.length > loadedPart.text.length) currentPart else loadedPart
                else -> loadedPart
            }
        }
        val loadedIds = loaded.asSequence().map { it.id }.toSet()
        return merged + current.filterNot { it.id in loadedIds }
    }
    
    /**
     * Clear all state (used when ALL servers disconnect)
     */
    fun clearAll() {
        scopedSubagents?.clearAll()
        synchronized(pendingLock) {
            _serverSessions.value = emptyMap()
            sessionRevisions.clear()
            _sessions.value = emptyList()
        }
        writeSessionStatuses { emptyMap() }
        _messages.value = emptyMap()
        _parts.value = emptyMap()
        _sessionDiffs.value = emptyMap()
        _sessionErrors.value = emptyMap()
        synchronized(pendingLock) {
            _pendingInteractions.value = emptyList()
            pendingRevision++
        }
        synchronized(deltaLock) { pendingDeltas.clear() }
        synchronized(removedMessageLock) { removedMessageSessions.clear() }
        _todos.value = emptyMap()
        _vcsBranches.value = emptyMap()
        _projectInfo.value = emptyMap()
        synchronized(v2InboxLock) {
            _promptDeliveries.value = emptyMap()
            _v2Inbox.value = emptyMap()
            v2InboxRevision++
        }
        _workspaceStatuses.value = emptyMap()
    }
    
    /**
     * Clear state for a single server.
     * Removes sessions belonging to that server and all associated data.
     */
    fun clearForServer(serverId: String) {
        scopedSubagents?.clear(serverId, false)
        val sessionIds = synchronized(pendingLock) {
            val ids = _serverSessions.value[serverId].orEmpty()
            _serverSessions.update { it - serverId }
            ids.forEach(sessionRevisions::remove)
            _sessions.update { it.filter { s -> s.id !in ids } }
            ids
        }
        writeSessionStatuses { it - sessionIds }
        _sessionDiffs.update { it - sessionIds }
        _sessionErrors.update { it - sessionIds }
        removePendingForSessions(sessionIds)
        _todos.update { it - sessionIds }
        synchronized(v2InboxLock) {
            _promptDeliveries.update { current -> current.filterValues { it.sessionId !in sessionIds } }
            _v2Inbox.update { current -> current.filterValues { it.sessionId !in sessionIds } }
            v2InboxRevision++
        }
        _vcsBranches.update { current -> current.filterKeys { it.serverId != serverId } }
        _projectInfo.update { current -> current.filterKeys { it.serverId != serverId } }
        _workspaceStatuses.update { current -> current.filterKeys { it.serverId != serverId } }
        
        // Remove messages and their parts
        val messageIds = _messages.value
            .filterKeys { it in sessionIds }
            .values
            .flatten()
            .map { it.id }
            .toSet()
        _messages.update { it - sessionIds }
        _parts.update { current ->
            current.filter { (messageId, parts) -> messageId !in messageIds && parts.none { it.sessionId in sessionIds } }
        }
        synchronized(deltaLock) {
            pendingDeltas.keys.removeAll { it.sessionId in sessionIds }
        }
        synchronized(removedMessageLock) {
            removedMessageSessions.entries.removeAll { it.value in sessionIds }
        }
    }

    /** Clear connection-scoped state without erasing persisted session history. */
    fun clearTransientForServer(serverId: String) {
        scopedSubagents?.clear(serverId, true)
        val sessionIds = _serverSessions.value[serverId].orEmpty()
        removePendingForSessions(sessionIds)
        synchronized(v2InboxLock) {
            _promptDeliveries.update { current -> current.filterValues { it.sessionId !in sessionIds } }
            _v2Inbox.update { current -> current.filterValues { it.sessionId !in sessionIds } }
            v2InboxRevision++
        }
        synchronized(deltaLock) { pendingDeltas.keys.removeAll { it.sessionId in sessionIds } }
        writeSessionStatuses { statuses ->
            statuses.mapValues { (sessionId, status) ->
                if (sessionId in sessionIds && status !is SessionStatus.Idle) SessionStatus.Idle else status
            }
        }
        _vcsBranches.update { current -> current.filterKeys { it.serverId != serverId } }
        _projectInfo.update { current -> current.filterKeys { it.serverId != serverId } }
        _workspaceStatuses.update { current -> current.filterKeys { it.serverId != serverId } }
    }
    
    // ============ Todo Events ============
    
    private fun handleTodoUpdated(event: SseEvent.TodoUpdated) {
        _todos.update { it + (event.sessionId to event.todos) }
    }
    
    // ============ VCS Events ============
    
    private fun handleVcsBranchUpdated(event: SseEvent.VcsBranchUpdated, serverId: String, directory: String?, workspaceId: String?) {
        val scope = DirectoryScope(serverId, directory ?: return, workspaceId)
        _vcsBranches.update { it + (scope to event.branch) }
    }
    
    // ============ Project Events ============
    
    private fun handleProjectUpdated(event: SseEvent.ProjectUpdated, serverId: String, directory: String?, workspaceId: String?) {
        val scope = DirectoryScope(serverId, directory ?: return, workspaceId)
        _projectInfo.update { it + (scope to event.info) }
    }
}
