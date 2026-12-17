package dev.minios.ocremote.ui.screens.chat

import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update

import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.R
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.AgentInfo
import dev.minios.ocremote.data.api.CommandInfo
import dev.minios.ocremote.data.api.ModelSelection
import dev.minios.ocremote.data.api.MessageIdGenerator
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.isObsoleteSessionSharingCommand
import dev.minios.ocremote.data.api.isObsoleteSessionSharingPrompt
import dev.minios.ocremote.data.api.V2InboxItem
import dev.minios.ocremote.data.repository.ChatViewSnapshot
import dev.minios.ocremote.data.repository.V2InboxInfo
import dev.minios.ocremote.data.repository.V2InboxState
import dev.minios.ocremote.data.repository.DraftRepository
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.DraftImageDetails
import dev.minios.ocremote.data.repository.DraftQuote
import dev.minios.ocremote.data.api.PromptQuote
import dev.minios.ocremote.data.api.quotePromptMetadata
import dev.minios.ocremote.data.api.promptQuotes
import dev.minios.ocremote.data.api.quotedDisplayText
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.data.repository.PromptDeliveryInfo
import dev.minios.ocremote.data.repository.PromptDeliveryState
import dev.minios.ocremote.data.repository.PendingPromptRepository
import dev.minios.ocremote.data.repository.PermissionReplyGate
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.observeAdditionalApiFeatures
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import dev.minios.ocremote.data.repository.additionalApiFeatureAllowed
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.AssistantReply
import dev.minios.ocremote.data.repository.SessionUnreadRepository
import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

private const val TAG = "ChatViewModel"

internal fun Throwable.rethrowCancellation() {
    if (this is CancellationException) throw this
}
private const val MAX_REVERT_RECOVERY_PAGES = 20
private const val MAX_CHILD_SESSIONS = 100
private const val FAST_INITIAL_MESSAGE_COUNT = 10
private const val BACKGROUND_MESSAGE_PAGE_COUNT = 25

internal fun fastInitialMessageLimit(configuredLimit: Int): Int =
    configuredLimit.coerceAtLeast(1).coerceAtMost(FAST_INITIAL_MESSAGE_COUNT)

internal fun backgroundMessageLimit(loadedCount: Int, configuredLimit: Int): Int =
    (configuredLimit - loadedCount).coerceIn(1, BACKGROUND_MESSAGE_PAGE_COUNT)

internal fun descendantSessionIds(sessions: List<Session>, rootSessionId: String): Set<String> {
    val result = linkedSetOf(rootSessionId)
    var changed: Boolean
    do {
        changed = false
        sessions.forEach { session ->
            if (session.parentId in result && result.add(session.id)) changed = true
        }
    } while (changed)
    return result
}

data class ChatUiState(
    val sessionTitle: String = "",
    val sessionLoaded: Boolean = false,
    val parentSessionId: String? = null,
    val serverName: String = "",
    val messages: List<ChatMessage> = emptyList(),
    val revert: Session.Revert? = null,
    val sessionStatus: SessionStatus = SessionStatus.Idle,
    val pendingInteractions: List<PendingInteraction> = emptyList(),
    val subagentActivities: Map<String, SubagentActivity> = emptyMap(),
    val activeBackgroundSubagents: List<BackgroundSubagentRow> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val isSending: Boolean = false,
    val providers: List<ProviderInfo> = emptyList(),
    val hasServerModelCatalog: Boolean = false,
    val defaultModels: Map<String, String> = emptyMap(),
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val totalCost: Double = 0.0,
    val totalInputTokens: Int = 0,
    val totalOutputTokens: Int = 0,
    val agents: List<AgentInfo> = emptyList(),
    val selectedAgent: String = "build",
    val selectedVariant: String? = null,
    val commands: List<CommandInfo> = emptyList(),
    /** True when there are older messages on the server that haven't been loaded yet. */
    val hasOlderMessages: Boolean = false,
    /** True while a "load older" request is in flight. */
    val isLoadingOlder: Boolean = false,
    /** Context window size of the current model (0 if unknown). */
    val contextWindow: Int = 0,
    /** Total tokens from the last assistant message with output > 0 (current context usage). */
    val lastContextTokens: Int = 0,
    val contextUsage: ContextUsageDetails = ContextUsageDetails(),
) {
    // The badge and its live dialog share one projection, independent of transcript tool cards.
    val activeBackgroundSubagentCount: Int get() = activeBackgroundSubagents.size
}

data class ContextUsageDetails(
    val input: Int = 0,
    val output: Int = 0,
    val reasoning: Int = 0,
    val cacheRead: Int = 0,
    val cacheWrite: Int = 0,
    val sessionInput: Int = 0,
    val sessionOutput: Int = 0,
    val sessionReasoning: Int = 0,
    val sessionCacheRead: Int = 0,
    val sessionCacheWrite: Int = 0,
    val totalCost: Double = 0.0,
    val userMessages: Int = 0,
    val assistantMessages: Int = 0,
) {
    val currentTotal: Int get() = input + output + reasoning + cacheRead + cacheWrite
    val sessionTotal: Int get() = sessionInput + sessionOutput + sessionReasoning + sessionCacheRead + sessionCacheWrite
}

internal fun sessionAcceptsPrompts(session: Session?): Boolean = session != null && session.parentId == null

internal fun needsOlderHistoryForRevert(messageIds: Collection<String>, revertMessageId: String?): Boolean {
    return revertMessageId != null && messageIds.none { it < revertMessageId }
}

internal fun missingPendingPromptIds(
    pending: List<PendingPromptRecord>,
    authoritative: List<MessageWithParts>,
    now: Long,
    minimumAgeMs: Long,
): Set<String> {
    val oldestMessageId = authoritative.minOfOrNull { it.info.id } ?: return emptySet()
    val authoritativeIds = authoritative.mapTo(mutableSetOf()) { it.info.id }
    return pending.asSequence()
        .filter { it.messageId !in authoritativeIds }
        .filter { it.messageId >= oldestMessageId }
        .filter { now - it.createdAt >= minimumAgeMs }
        .mapTo(mutableSetOf(), PendingPromptRecord::messageId)
}

/**
 * A flattened chat message for the UI.
 * Combines Message info with its parts.
 */
data class ChatMessage(
    val message: Message,
    val parts: List<Part>,
    val delivery: MessageDelivery? = null,
    val pendingInboxDelivery: PendingInboxDelivery? = null,
) {
    val isUser: Boolean get() = message is Message.User
    val isAssistant: Boolean get() = message is Message.Assistant
}

internal data class RenderedAssistantReply(val id: String, val createdAt: Long, val completedAt: Long)

internal fun List<ChatMessage>.latestRenderedAssistantReply(): RenderedAssistantReply? =
    asReversed().firstNotNullOfOrNull { item ->
        val message = item.message as? Message.Assistant ?: return@firstNotNullOfOrNull null
        message.replyTime(item.parts)?.let { RenderedAssistantReply(message.id, message.time.created, it) }
    }

internal data class ReplyTerminalEvidence(val busy: Long?, val idle: Long?, val outcome: String?)

enum class MessageDelivery { QUEUED, PROMOTED }

data class ChatTurn(val messages: List<ChatMessage>) {
    val isUser: Boolean get() = messages.singleOrNull()?.isUser == true
    val key: String get() = if (isUser) "u_${messages.single().message.id}" else "t_${messages.first().message.id}"
}

internal fun groupChatTurns(messages: List<ChatMessage>): List<ChatTurn> {
    val result = mutableListOf<ChatTurn>()
    var assistantRun = mutableListOf<ChatMessage>()

    fun flushAssistantRun() {
        if (assistantRun.isNotEmpty()) {
            result += ChatTurn(assistantRun)
            assistantRun = mutableListOf()
        }
    }

    messages.forEach { message ->
        if (message.isAssistant) {
            assistantRun += message
        } else {
            flushAssistantRun()
            result += ChatTurn(listOf(message))
        }
    }
    flushAssistantRun()
    return result
}

private fun PendingPromptRecord.toChatMessage(delivery: MessageDelivery = MessageDelivery.QUEUED): ChatMessage {
    val message = Message.User(
        id = messageId,
        sessionId = sessionId,
        time = TimeInfo(createdAt),
        agent = agent,
        model = model?.let { Message.User.Model(it.providerId, it.modelId) },
        variant = variant,
    )
    return ChatMessage(message, toLocalParts(), delivery)
}

private fun PendingPromptRecord.toLocalParts(): List<Part> {
    val quotedDisplay = metadata.quotedDisplayText()
    val quoted = if (metadata.promptQuotes().isNotEmpty()) {
        listOf(Part.Text("$messageId-local-quote", sessionId, messageId,
            text = quotedDisplay ?: parts.mapNotNull { it.text }.joinToString("\n"), metadata = metadata))
    } else emptyList()
    return quoted + parts.mapIndexedNotNull { index, part ->
        when (part.type) {
            "text" -> part.text?.takeIf { quoted.isEmpty() && it.isNotBlank() }?.let {
                Part.Text("$messageId-local-$index", sessionId, messageId, text = it)
            }
            "file" -> Part.File(
                id = "$messageId-local-$index",
                sessionId = sessionId,
                messageId = messageId,
                mime = part.mime ?: "application/octet-stream",
                filename = part.filename ?: part.path,
                url = part.url,
                source = part.source,
            )
            else -> null
        }
    }
}

private data class ChatSessionContext(val directory: String, val workspaceId: String?)
private data class ChatContextReadiness(val context: ChatSessionContext?, val directory: String? = null, val ready: Boolean? = null)
private data class LegacyTerminalScope(val context: ChatSessionContext, val target: UnifiedTerminalController.TerminalTarget)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel(assistedFactory = ChatViewModel.Factory::class)
class ChatViewModel @AssistedInject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    savedStateHandle: SavedStateHandle,
    eventStores: dev.minios.ocremote.data.repository.ServerEventStore,
    private val api: OpenCodeApi,
    private val draftRepository: DraftRepository,
    private val settingsRepository: SettingsRepository,
    private val pendingPromptRepository: PendingPromptRepository,
    private val connectionStateRepository: ServerConnectionStateRepository,
    private val sessionWorkspace: dev.minios.ocremote.data.repository.SessionWorkspaceRepository,
    private val json: kotlinx.serialization.json.Json,
    private val globalTransfers: dev.minios.ocremote.data.repository.GlobalFileTransferManager,
    @Assisted private val server: ServerConfig,
    private val sessionUnread: SessionUnreadRepository? = null,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): ChatViewModel
    }

    private val transferOwnerId = savedStateHandle.get<String>("transferOwnerId")
        ?: java.util.UUID.randomUUID().toString().also { savedStateHandle["transferOwnerId"] = it }
    val fileTransfers = dev.minios.ocremote.data.repository.GlobalDocumentTransferController(
        viewModelScope, globalTransfers, transferOwnerId)

    fun saveImage(uri: android.net.Uri, bytes: ByteArray, name: String, mime: String) {
        if (globalTransfers.saveImage(transferOwnerId, uri, bytes, name, mime) == null) {
            _error.value = appContext.getString(R.string.global_transfers_not_started)
        }
    }

    suspend fun loadMediaImage(uri: String): String? = try {
        api.mediaImage(conn, uri, allowNetwork = isServerConnected())
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { Log.e(TAG, "Media preview unavailable", e); null }

    fun saveMediaFile(destination: android.net.Uri, file: Part.File) {
        val uri = file.url ?: return
        val remote = globalTransfers.captureScope(serverId, conn) ?: return
        if (globalTransfers.saveMedia(transferOwnerId, remote, destination, uri, file.filename ?: "attachment", file.mime) == null) {
            _error.value = appContext.getString(R.string.global_transfers_not_started)
        }
    }

    @Volatile
    private var sessionPromptable = false

    val serverName: String = server.displayName
    val serverId: String = server.id
    private val eventReducer = eventStores.forServer(serverId)
    val sessionId: String = savedStateHandle.get<String>("sessionId").orEmpty()
    val workspaceKey: String get() = "$serverId:$sessionId"
    var restoredView: ChatViewSnapshot? = sessionWorkspace.snapshot(workspaceKey)
        private set

    fun saveView(snapshot: ChatViewSnapshot) {
        // Keep this entry's own position if another entry opens the same session.
        restoredView = snapshot
        sessionWorkspace.saveSnapshot(workspaceKey, snapshot)
        saveDraft()
    }
    fun saveWorkspaceTitle(title: String) {
        viewModelScope.launch {
            if (settingsRepository.sessionFeatures.first().tabs) sessionWorkspace.updateTitle(workspaceKey, title)
        }
    }
    val readingAutoHide = settingsRepository.readingAutoHide.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val readingHideStatus = settingsRepository.readingHideStatus.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val readingHideNavigation = settingsRepository.readingHideNavigation.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val conn = ServerConnection.from(server.url, server.username, server.password)
    val additionalApiFeatures = settingsRepository.observeAdditionalApiFeatures(viewModelScope)
    val hasKnownProtocol: Boolean get() = ServerProtocolRegistry.knownProtocol(conn) != null
    private fun allowsAdditional(feature: AdditionalApiFeature) =
        additionalApiFeatureAllowed(additionalApiFeatures.value, ServerProtocolRegistry.knownProtocol(conn), feature)
    private val scopedConnectedIds = connectionStateRepository.connectedServerIdsFor(conn)
    private fun currentSessionContext(): ChatSessionContext? = eventReducer.subagentEvidence.value[serverId]?.sessions?.get(sessionId)
        ?.let { ChatSessionContext(it.directory, it.workspaceId) }
    private val _sessionWorkspaceId = MutableStateFlow(currentSessionContext()?.workspaceId)
    private val contextReadiness = MutableStateFlow(ChatContextReadiness(currentSessionContext()))
    private val reloadRevision = MutableStateFlow(0L)
    private var historyGeneration = 0L
    private var olderLoadJob: Job? = null
    private val catalogRevision = MutableStateFlow(0L)
    // Main.immediate collectors in init can run before the constructor returns.
    // Keep all state they access initialized before launching them.
    private val _fileSearchResults = MutableStateFlow<List<String>>(emptyList())
    val fileSearchResults: StateFlow<List<String>> = _fileSearchResults
    private var fileSearchJob: Job? = null
    private var resolvedForkTarget: ForkTarget? = null
    internal val forks = ForkController(
        viewModelScope, ::forkTarget, ::isServerConnected, { _screenActive.value },
        history = { target, cursor ->
            api.listMessagesPage(conn, target.sessionId, limit = 100, before = cursor,
                directory = target.directory, workspaceId = target.workspaceId)
        },
        create = { target, messageId ->
            api.forkSession(conn, target.sessionId, messageId, target.directory, target.workspaceId,
                current = { forkTarget() == target && getSessionDirectory() == target.directory &&
                    isServerConnected() && _screenActive.value })
        },
        prepare = { target, session, draft ->
            draftRepository.saveDraft("${target.serverId}:${session.id}", draft)
        },
        recovery = ForkRecoveryStore.process,
        publish = { target, session ->
            // Recovery retains compact identity/location metadata. Never replace a richer/newer
            // accepted session (including destination moves) merely to reopen its existing ID.
            if (eventReducer.sessions.value.none { it.id == session.id }) eventReducer.upsertSession(target.serverId, session)
        },
    )
    private fun forkTarget(): ForkTarget? {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        if (!connection.matchesConfiguration) return null
        val context = currentSessionContext() ?: return null
        val revision = eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L
        val directory = getSessionDirectory()
        if (directory != null) {
            return ForkTarget(serverId, sessionId, connection.configurationRevision, revision,
                directory, context.workspaceId, context.directory).also { resolvedForkTarget = it }
        }
        // ON_STOP clears readiness, but does not move the source. Keep the resolved remote-workspace
        // operation directory while an already dispatched fork is being acknowledged.
        return resolvedForkTarget?.takeIf { it.configurationRevision == connection.configurationRevision &&
            it.locationRevision == revision && it.sourceDirectory == context.directory && it.workspaceId == context.workspaceId }
            ?: ForkRecoveryStore.process.findTarget(serverId, sessionId, connection.configurationRevision,
                revision, context.directory, context.workspaceId)
    }
    fun openForkPicker() { forks.open() }
    val persistentTerminals = dev.minios.ocremote.ui.screens.terminal.PersistentTerminalManager(
        viewModelScope, api, conn, ::isServerConnected, eventReducer.terminalChanges, serverId,
        sessions = eventReducer.sessions,
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        locationRevision = { id -> eventReducer.sessionLocationRevisions.value[id] ?: 0L },
        connectionRevision = { connectionStateRepository.connectionSnapshot(serverId, conn).connectionRevision },
        canOpenLog = { allowsAdditional(AdditionalApiFeature.SESSION_LOG) })
    val schedules = dev.minios.ocremote.ui.screens.sessions.ScheduleManager(
        viewModelScope, api, conn, ::isServerConnected, json,
        canOpen = { allowsAdditional(AdditionalApiFeature.SCHEDULES) },
        sessions = eventReducer.sessions,
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        locationRevision = { id -> eventReducer.sessionLocationRevisions.value[id] ?: 0L },
        revisionChanges = combine(
            connectionStateRepository.configurationRevisions,
            eventReducer.sessionLocationRevisions,
        ) { _, _ -> Unit },
    )
    fun openSchedules() {
        if (sessionMenu.canOpen(ApiFeature.SCHEDULES)) eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.let(schedules::open)
    }
    val artifacts = dev.minios.ocremote.ui.screens.sessions.ArtifactManager(
        viewModelScope, api, conn, ::isServerConnected,
        eventReducer.artifactChanges, eventReducer.sessions,
        canOpen = { allowsAdditional(AdditionalApiFeature.ARTIFACTS) },
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        locationRevision = { id -> eventReducer.sessionLocationRevisions.value[id] ?: 0L },
        revisionChanges = combine(
            connectionStateRepository.configurationRevisions,
            eventReducer.sessionLocationRevisions,
        ) { _, _ -> Unit },
    )
    fun openArtifacts() {
        if (sessionMenu.canOpen(ApiFeature.ARTIFACTS)) eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.let(artifacts::open)
    }
    val sessionDetails = dev.minios.ocremote.ui.screens.sessions.SessionDetailsManager(
        viewModelScope, api, conn, ::isServerConnected, json,
        eventReducer.sessionDetailsChanges, eventReducer.sessions,
        canOpen = { allowsAdditional(AdditionalApiFeature.SESSION_DETAILS) },
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        locationRevision = { id -> eventReducer.sessionLocationRevisions.value[id] ?: 0L },
        revisionChanges = combine(
            connectionStateRepository.configurationRevisions,
            eventReducer.sessionLocationRevisions,
        ) { _, _ -> Unit },
        serverId = serverId,
    )
    fun openSessionDetails() {
        if (!allowsAdditional(AdditionalApiFeature.SESSION_DETAILS) || !isServerConnected()) return
        eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.let(sessionDetails::open)
    }
    internal val sideQuestions = SideQuestionController(
        viewModelScope, api, conn, dev.minios.ocremote.data.api.GenerationFiles(appContext), ::isServerConnected,
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        serverId = serverId, sessionId = sessionId, currentTarget = ::sideQuestionTarget,
        drafts = SideQuestionDraftStore.process)
    private fun sideQuestionTarget(): SideQuestionTarget? =
        eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.let { session ->
            SideQuestionTarget(serverId, sessionId, connectionStateRepository.configurationRevision(serverId),
                eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L, session.directory, session.workspaceId,
                session.model?.providerId, session.model?.id, session.model?.variant, session.agent,
                catalogRevision = catalogRevision.value)
        }
    fun openContextGeneration() { if (isV2Connection()) sideQuestions.open() }
    internal val guiPlugins = dev.minios.ocremote.ui.screens.guiplugin.GuiPluginController(
        viewModelScope, api.guiPlugins, conn, ::isServerConnected,
        canOpen = { allowsAdditional(AdditionalApiFeature.GUI_PROTOTYPE) },
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        target = { currentSessionContext()?.let {
            dev.minios.ocremote.ui.screens.guiplugin.GuiPluginTarget(sessionId, it.directory, it.workspaceId,
                eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L)
        } },
    )
    private var backgroundJob: Job? = null
    fun backgroundSession(onResult: (dev.minios.ocremote.domain.model.SessionBackgroundResult?) -> Unit) {
        if (!isServerConnected() || backgroundJob?.isActive == true) return
        backgroundJob = viewModelScope.launch {
            try { onResult(api.backgroundSession(conn, sessionId, sessionDirectory)) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Log.e(TAG, "Unable to background session tools", e); onResult(null) }
        }
    }
    val extensions = dev.minios.ocremote.ui.screens.server.ServerExtensionsController(viewModelScope, api, conn, ::isServerConnected, eventReducer.sessions)
    fun openExtensions() {
        eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.let(extensions::open)
    }
    val supportsV2Features: Boolean get() = isV2Connection()
    val supportsPersistentTerminals: Boolean get() = isV2Connection() && ServerProtocolRegistry.knownPersistentPty(conn) != false
    private fun isV2Connection() = ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2
    private fun isServerConnected(): Boolean = serverId in scopedConnectedIds.value
    private var sessionDeleted = false

    private fun sessionDeleteTarget(): ChatSessionDeleteTarget? {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        if (sessionDeleted || !_screenActive.value || !connection.connected || !connection.matchesConfiguration ||
            !connectionStateRepository.matchesSavedProfileRevision(server)
        ) return null
        // This reducer is already scoped to the saved server; its REST entries have no serverId.
        val session = eventReducer.sessions.value.singleOrNull { it.id == sessionId }
            ?.takeUnless { it.isVoiceReasoning } ?: return null
        val directory = if (session.workspaceId != null && !isV2Connection()) {
            getSessionDirectory()?.takeIf(String::isNotBlank) ?: return null
        } else session.directory.takeIf(String::isNotBlank)
        return ChatSessionDeleteTarget(serverId, session, connection,
            eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L, directory)
    }

    internal val sessionDeletion = ChatSessionDeletion(
        viewModelScope, ::sessionDeleteTarget,
        delete = { target, current ->
            api.deleteSession(conn, target.session.id, target.directory, target.session.workspaceId, current)
        },
        applySuccess = { target ->
            fun sameProfile(): Boolean = connectionStateRepository.connectionSnapshot(serverId, conn).let {
                it.matchesConfiguration && it.configurationRevision == target.connection.configurationRevision &&
                    connectionStateRepository.matchesSavedProfileRevision(server)
            }
            if (!sameProfile()) return@ChatSessionDeletion false
            // Do not wait for SSE: the remote delete already succeeded, even if SSE was disconnected.
            sessionDeleted = true
            if (!eventReducer.acknowledgeSessionDeletion(target.serverId, target.session)) {
                sessionDeleted = false
                return@ChatSessionDeletion false
            }
            invalidateHistoryLoad()
            sessionWorkspace.removeDeletedSession(target.serverId, target.session.id)
            sessionUnread?.forgetSession(server, target.session.id, ::sameProfile)
            clearDeletedSessionPreferences(target, ::sameProfile)
            sameProfile()
        },
    )

    private suspend fun clearDeletedSessionPreferences(target: ChatSessionDeleteTarget, sameProfile: () -> Boolean) {
        try {
            if (sameProfile()) settingsRepository.setSessionFavorite(target.serverId, target.session.id, false)
            if (sameProfile()) settingsRepository.setSessionCategory(target.serverId, target.session.id, null)
        } catch (e: Exception) {
            e.rethrowCancellation()
            Log.e(TAG, "Unable to clear preferences for deleted session", e)
        }
    }

    internal fun currentSessionCopyState(): SessionCopyState = sessionCopyState(
        sessionId, eventReducer.sessions.value.firstOrNull { it.id == sessionId }, conn.baseUrl,
        ServerProtocolRegistry.knownProtocol(conn),
        connectionStateRepository.connectionSnapshot(serverId, conn).matchesConfiguration,
    )

    internal fun currentSessionWebOpeningTarget(): dev.minios.ocremote.ui.navigation.SessionWebOpeningTarget? {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        if (!connection.matchesConfiguration) return null
        val link = currentSessionCopyState().webLink ?: return null
        return dev.minios.ocremote.ui.navigation.SessionWebOpeningTarget(link, connection.configurationRevision)
    }

    internal suspend fun readWebOpeningPreference(): WebOpeningPreference = settingsRepository.webOpeningPreference.first()
    internal suspend fun saveWebOpeningPreference(preference: WebOpeningPreference) =
        settingsRepository.setWebOpeningPreference(preference)

    internal val sessionCopy = combine(eventReducer.sessions, connectionStateRepository.configurationRevisions,
        connectionStateRepository.connectionChanges, ServerProtocolRegistry.confirmedProtocols) { _, _, _, _ -> currentSessionCopyState() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), currentSessionCopyState())

    private fun sessionMenuTarget(): SessionMenuTarget? {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        if (!connection.matchesConfiguration) return null
        val session = sessionMenuOriginalSnapshot(serverId, sessionId,
            eventReducer.subagentEvidence.value[serverId]) ?: return null
        return SessionMenuTarget(conn, connection.configurationRevision, connection.connectionRevision,
            sessionId, session.directory, session.workspaceId,
            eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L, catalogRevision.value,
            ServerProtocolRegistry.knownProtocol(conn), connection.connected,
            sessionCreatedAt = session.time.created.takeIf { it > 0 },
            sessionProjectId = session.projectId.takeIf { it.isNotBlank() },
            isVoiceReasoning = session.isVoiceReasoning)
    }
    internal val sessionMenu = SessionMenuState(viewModelScope, ::sessionMenuTarget, { additionalApiFeatures.value }) { target, feature ->
        // Force an authoritative read: the facade's TTL cache has no configuration/location epochs.
        api.featureAvailability(target.connection, feature, target.directory, force = true, current = {
            val current = sessionMenuTarget()
            current != null && target.copy(protocol = current.protocol) == current
        })
    }

    private val _isLoading = MutableStateFlow(false)
    private val _screenActive = MutableStateFlow(false)
    private val backgroundCommandScreenState = MutableStateFlow(false to 0L)
    fun setScreenActive(active: Boolean) {
        if (!active && _screenActive.value) sessionWorkspace.markViewed(workspaceKey)
        backgroundCommandScreenState.update { if (it.first == active) it else active to (it.second + 1) }
        _screenActive.value = active
        if (!active) {
            sessionMenu.cancelRefresh()
            saveDraft()
        }
    }

    internal val replyTerminalEvidence = eventReducer.sessions.map { sessions ->
        sessions.firstOrNull { it.id == sessionId }?.let {
            ReplyTerminalEvidence(it.time.busy, it.time.idle, it.outcome)
        }
    }.distinctUntilChanged()

    internal val replyConnection = scopedConnectedIds.map { serverId in it }.distinctUntilChanged()

    internal suspend fun markRenderedReplyRead(rendered: RenderedAssistantReply, terminal: ReplyTerminalEvidence?) {
        // An older cached message must not inherit the timestamp of an unseen newer turn.
        val idle = terminal?.idle?.takeIf {
            val busy = terminal.busy
            terminal.outcome == "succeeded" && busy != null && busy > 0 &&
                busy <= rendered.createdAt && rendered.completedAt <= it
        }
        sessionUnread?.markRead(
            server, AssistantReply(sessionId, idle ?: rendered.completedAt, rendered.id),
            current = ::isServerConnected,
        )
    }
    private var messageLoadJob: Job? = null
    private val _error = MutableStateFlow<String?>(null)
    private val _isSending = MutableStateFlow(false)
    private val _pendingPrompts = MutableStateFlow<List<PendingPromptRecord>>(emptyList())
    private val pendingConfirmation = PendingPromptConfirmation()
    val uncertainPrompts = combine(_pendingPrompts, eventReducer.v2Inbox) { records, inbox -> records.filter { it.uncertain && it.messageId !in inbox } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private val _inboxActions = MutableStateFlow<Set<String>>(emptySet())
    internal val inboxActions = _inboxActions.asStateFlow()

    internal fun updateInboxItem(
        id: String,
        expected: PendingInboxDelivery,
        cancel: Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        fun isCurrent() = isServerConnected() &&
            eventReducer.v2Inbox.value[id]?.queuedUserDelivery(sessionId) == expected &&
            eventReducer.promptDeliveries.value[id]?.isPromotedIn(sessionId) != true &&
            eventReducer.messages.value[sessionId].orEmpty().none { it.id == id }

        if (id in _inboxActions.value || !isCurrent()) return
        _inboxActions.update { it + id }
        viewModelScope.launch {
            try {
                if (!isCurrent()) return@launch
                if (cancel) {
                    api.cancelSessionInbox(conn, sessionId, id)
                    // DELETE is a no-op if delivery won the race. Never delete a delivered message.
                    try {
                        val delivered = api.getMessage(conn, sessionId, id)
                        eventReducer.mergeMessages(sessionId, listOf(delivered), serverId = serverId)
                    } catch (e: dev.minios.ocremote.data.api.OpenCodeHttpException) {
                        if (e.statusCode != 404) throw e
                        Log.d(TAG, "Cancelled inbox item has no transcript entry")
                        eventReducer.confirmV2InboxCancellation(sessionId, id)
                    }
                } else api.changeSessionInboxDelivery(conn, sessionId, id, expected.alternative.wireValue)
                reconcileV2Inbox()
                onResult(true)
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "Failed to update session inbox", e)
                reconcileV2Inbox()
                onResult(false)
            } finally {
                _inboxActions.update { it - id }
            }
        }
    }
    private val _allProviders = MutableStateFlow<List<ProviderInfo>>(emptyList())
    private val _providers = MutableStateFlow<List<ProviderInfo>>(emptyList())
    private val _hiddenModels = MutableStateFlow<Set<String>>(emptySet())
    private val _defaultModels = MutableStateFlow<Map<String, String>>(emptyMap())
    private val _modelChoice = MutableStateFlow(ChatModelChoice())
    private val _configuredModel = MutableStateFlow<ModelSelection?>(null)
    private val _modelDefaultsReady = MutableStateFlow(false)
    private var hiddenModelsLoaded = false
    private var configLoaded = false
    private var agentsLoaded = false
    private var providersLoaded = false
    private val _historyComplete = MutableStateFlow(false)
    private val _historyLoaded = MutableStateFlow(false)
    val historyLoaded: StateFlow<Boolean> = _historyLoaded
    private val _historyError = MutableStateFlow<String?>(null)
    val historyError = _historyError.asStateFlow()
    /** The directory of this session's project — sent as x-opencode-directory so the server resolves the correct project context. */
    private var sessionDirectory: String? = eventReducer.subagentEvidence.value[serverId]?.sessions?.get(sessionId)
        ?.directory
        ?.takeIf { it.isNotBlank() }
    private val _agents = MutableStateFlow<List<AgentInfo>>(emptyList())
    /** Pair(agentName, explicitlySelected) — using a single flow avoids race between flag and value */
    private val _selectedAgent = MutableStateFlow("build" to false)
    private val _commands = MutableStateFlow<List<CommandInfo>>(emptyList())
    private val terminalWorkspaceFlow = MutableStateFlow(ServerTerminalRegistry.workspaceFor(server, api, _sessionWorkspaceId.value))
    private val legacyTerminalScope = MutableStateFlow<LegacyTerminalScope?>(null)
    private val sessionLoadEpochs = combine(connectionStateRepository.connectionChanges, eventReducer.sessionLocationRevisions) { _, locations ->
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        Triple(connection.configurationRevision, connection.connectionRevision, locations[sessionId] ?: 0L)
    }.distinctUntilChanged()
    private val terminalTargetChanges = combine(
        sessionLoadEpochs, ServerProtocolRegistry.confirmedProtocols.map { it[conn] }.distinctUntilChanged(),
    ) { _, _ -> Unit }

    private fun updateSessionWorkspace(workspaceId: String?) {
        if (_sessionWorkspaceId.value == workspaceId) return
        terminalWorkspaceFlow.value = ServerTerminalRegistry.workspaceFor(server, api, workspaceId)
        _sessionWorkspaceId.value = workspaceId
    }

    private fun currentTerminalTarget(): UnifiedTerminalController.TerminalTarget? {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        if (!_screenActive.value || !connection.matchesConfiguration || !connection.connected) return null
        val session = eventReducer.subagentEvidence.value[serverId]?.sessions?.get(sessionId) ?: return null
        val location = eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L
        val directory = if (ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V1) {
            val scoped = legacyTerminalScope.value ?: return null
            scoped.target.takeIf {
                scoped.context == ChatSessionContext(session.directory, session.workspaceId) &&
                    it.configuration == connection.configurationRevision && it.connection == connection.connectionRevision &&
                    it.location == location
            }?.session?.directory ?: return null
        } else getSessionDirectory() ?: return null
        return UnifiedTerminalController.TerminalTarget(session.copy(directory = directory), connection.configurationRevision,
            connection.connectionRevision, location)
    }

    internal val terminal = UnifiedTerminalController(
        viewModelScope, api, conn, terminalWorkspaceFlow, persistentTerminals, serverId = serverId, target = ::currentTerminalTarget,
    )
    val terminalTabs = terminal.tabs
    val activeTerminalTabId = terminal.activeId
    val terminalVersion = terminal.version
    val terminalConnected = terminal.inputEnabled
    val terminalFontSizeSp = terminal.fontSize
    val terminalEmulator: TerminalEmulator get() = terminal.emulator
    internal val terminalScopeReady = combine(
        legacyTerminalScope, contextReadiness, _screenActive, scopedConnectedIds, terminalTargetChanges,
    ) { _, readiness, active, ids, _ ->
        when {
            !active -> null
            serverId !in ids -> false
            currentTerminalTarget() != null -> true
            readiness.context == currentSessionContext() && readiness.ready != null -> false
            else -> null
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // ============ Draft Persistence ============
    /** Draft text for the input field — survives navigation / app restart. */
    private val _draftText = MutableStateFlow("")
    val draftText: StateFlow<String> = _draftText
    private val _draftQuotes = MutableStateFlow<List<DraftQuote>>(emptyList())
    internal val draftQuotes = _draftQuotes.asStateFlow()

    /** One-shot event: emits reverted draft payload (text + image attachments) for ChatScreen. */
    private val _revertedDraftEvent = MutableSharedFlow<RevertedDraftPayload>(extraBufferCapacity = 1)
    val revertedDraftEvent: SharedFlow<RevertedDraftPayload> = _revertedDraftEvent

    /** Draft attachment URIs (content:// URIs as strings) — survives navigation / app restart. */
    private val _draftAttachmentUris = MutableStateFlow<List<String>>(emptyList())
    private var draftAttachmentSources: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap()
    private val _draftImageDetails = MutableStateFlow<List<DraftImageDetails?>>(emptyList())
    internal val draftImageDetails = _draftImageDetails.asStateFlow()
    val draftAttachmentUris: StateFlow<List<String>> = _draftAttachmentUris

    /** Set of file paths that have been confirmed by user selection from the popup */
    private val _confirmedFilePaths = MutableStateFlow<Set<String>>(emptySet())
    val confirmedFilePaths: StateFlow<Set<String>> = _confirmedFilePaths

    // ============ Settings (exposed for ChatScreen) ============
    val chatFontSize = settingsRepository.chatFontSize.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), "medium"
    )
    val codeWordWrap = settingsRepository.codeWordWrap.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false
    )
    val confirmBeforeSend = settingsRepository.confirmBeforeSend.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false
    )
    val dictationToggleMode = settingsRepository.dictationToggleMode.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false,
    )
    val compactMessages = settingsRepository.compactMessages.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false
    )
    val collapseTools = settingsRepository.collapseTools.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false
    )
    val hideToolDetails = settingsRepository.hideToolDetails.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), true
    )
    val expandReasoning = settingsRepository.expandReasoning.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false
    )
    val showTurnDividers = settingsRepository.showTurnDividers.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), true
    )
    val hapticFeedback = settingsRepository.hapticFeedback.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), true
    )
    val hapticDurationMillis = settingsRepository.hapticDurationMillis.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), 30
    )
    val hapticAmplitude = settingsRepository.hapticAmplitude.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), 160
    )
    val keepScreenOn = settingsRepository.keepScreenOn.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false
    )
    fun setCompressImageAttachments(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setCompressImageAttachments(enabled) }
    }
    val desktopFullWidthChat = settingsRepository.desktopFullWidthChat.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    fun setDesktopFullWidthChat(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setDesktopFullWidthChat(enabled) }
    }

    val compressImageAttachments = settingsRepository.compressImageAttachments.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), true
    )
    val imageAttachmentMaxLongSide = settingsRepository.imageAttachmentMaxLongSide.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), 1440
    )
    val imageAttachmentWebpQuality = settingsRepository.imageAttachmentWebpQuality.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), 60
    )

    suspend fun shouldShowTerminalPanelHint(): Boolean = settingsRepository.showTerminalPanelHint.first()
    // ============ Pagination ============
    /** Current message limit (doubles each time user loads older messages). */
    private var currentMessageLimit = 50
    private var olderMessagesCursor: String? = null
    /** Whether there are more messages on the server beyond the current limit. */
    private val _hasOlderMessages = MutableStateFlow(false)
    /** Whether a "load older" request is in flight. */
    private val _isLoadingOlder = MutableStateFlow(false)
    private val _subagentJobs = MutableStateFlow<BackgroundJobSnapshot?>(null)
    private var subagentJobsSupported: Boolean? = null
    private val subagentRefreshBudget = SubagentRefreshBudget()
    private val subagentRefreshMutex = kotlinx.coroutines.sync.Mutex()
    internal val backgroundCommands = BackgroundCommandsController(
        viewModelScope,
        ServerBackgroundCommandsBackend(api.backgroundCommandsApi),
        ownerLocationRevision = { eventReducer.sessionLocationRevisions.value[it] ?: 0L },
    ) { target ->
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        val (active, screenRevision) = backgroundCommandScreenState.value
        active && connection.matchesConfiguration && connection.connected && isV2Connection() &&
            target.serverId == serverId && target.parentSessionId == sessionId &&
            target.connection == conn &&
            target.configurationRevision == connection.configurationRevision &&
            target.connectionRevision == connection.connectionRevision &&
            target.locationRevision == (eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L) &&
            target.screenRevision == screenRevision &&
            target.directory == getSessionDirectory()
    }

    val uiState: StateFlow<ChatUiState> = combine(
        eventReducer.sessions,
        eventReducer.messages,
        eventReducer.parts,
        eventReducer.sessionStatuses,
        eventReducer.pendingInteractions,
        _isLoading,
        _error,
        _isSending,
        _modelChoice,
        _configuredModel,
        _allProviders,
        _providers,
        _defaultModels,
        _agents,
        _selectedAgent,
        _commands,
        _hasOlderMessages,
        _isLoadingOlder,
        _pendingPrompts,
        eventReducer.promptDeliveries,
        _hiddenModels,
        _modelDefaultsReady,
        _historyComplete,
        _subagentJobs,
        eventReducer.subagentEvidence,
        eventReducer.v2Inbox,
        contextReadiness,
        scopedConnectedIds,
        _screenActive,
    ) { args ->
        @Suppress("UNCHECKED_CAST")
        val statuses = args[3] as Map<String, SessionStatus>
        val loading = args[5] as Boolean
        val error = args[6] as String?
        val sending = args[7] as Boolean
        val modelChoice = args[8] as ChatModelChoice
        val configuredModel = args[9] as ModelSelection?
        val allProviders = args[10] as List<ProviderInfo>
        val providers = args[11] as List<ProviderInfo>
        val defaultModels = args[12] as Map<String, String>
        val agents = args[13] as List<AgentInfo>
        @Suppress("UNCHECKED_CAST")
        val agentSelection = args[14] as Pair<String, Boolean>
        val selectedAgent = agentSelection.first
        val isAgentExplicitlySelected = agentSelection.second
        val commands = args[15] as List<CommandInfo>
        val hasOlderMessages = args[16] as Boolean
        val isLoadingOlder = args[17] as Boolean
        val pendingPrompts = args[18] as List<PendingPromptRecord>
        val promptDeliveries = args[19] as Map<String, PromptDeliveryInfo>
        val hiddenModels = args[20] as Set<String>
        val defaultsReady = args[21] as Boolean
        val historyComplete = args[22] as Boolean
        val subagentSnapshot = args[23] as BackgroundJobSnapshot?
        val subagentJobs = subagentSnapshot?.jobs.orEmpty().mapNotNull { it.subagent }
        val subagentEvidence = (args[24] as Map<String, dev.minios.ocremote.data.repository.ScopedSubagentEvidence>)[serverId]
            ?: dev.minios.ocremote.data.repository.ScopedSubagentEvidence(serverId)
        val inbox = args[25] as Map<String, V2InboxInfo>
        val backgroundReady = (args[26] as ChatContextReadiness).let {
            it.ready == true && it.context == currentSessionContext()
        } && serverId in (args[27] as Set<*>) && args[28] == true
        fun deliveryFor(messageId: String) = when (promptDeliveries[messageId]?.state) {
            PromptDeliveryState.PROMOTED -> MessageDelivery.PROMOTED
            else -> MessageDelivery.QUEUED
        }

        val session = subagentEvidence.sessions[sessionId]
        val interactionSessionIds = descendantSessionIds(subagentEvidence.sessions.values.toList(), sessionId)
        val sourceHistory = scopedChatMessages(serverId, sessionId, subagentEvidence)
        val sourceParts = sourceHistory.associate { it.info.id to it.parts }
        val sessionMessages = sourceHistory.map { it.info }
        val confirmedMessageIds = sessionMessages.asSequence().map { it.id }.toSet()
        val pendingById = pendingPrompts.associateBy { it.messageId }
        val queued = inbox.filter { (id, item) ->
            item.queuedUserDelivery(sessionId) != null && id !in confirmedMessageIds &&
                promptDeliveries[id]?.isPromotedIn(sessionId) != true
        }
        val optimisticMessages = pendingPrompts
            .filterNot {
                val id = it.messageId
                id in confirmedMessageIds ||
                    inbox[id]?.let { item -> item.sessionId == sessionId && item.state == V2InboxState.CANCELLED } == true ||
                    it.uncertain && id !in promptDeliveries && id !in queued
            }
            .map {
                it.toChatMessage(deliveryFor(it.messageId)).copy(
                    pendingInboxDelivery = queued[it.messageId]?.queuedUserDelivery(sessionId),
                )
            } + queued.entries.filterNot { it.key in pendingById }.map { (id, item) ->
                // Show server-originated requests immediately, including payloads that cannot
                // safely be persisted as a complete local prompt for recovery.
                item.toInboxPreview(id).toChatMessage().copy(
                    pendingInboxDelivery = item.queuedUserDelivery(sessionId),
                )
            }
        val revertState = session?.revert

        val chatMessages = run {
            val sorted = sessionMessages.sortedBy { it.time.created }
            // Filter out reverted messages (at or after revert point)
            val visible = if (revertState != null) {
                sorted.filter { it.id < revertState.messageId }
            } else {
                sorted
            }
            suppressRepeatedPatchCards(
                (visible.map { msg ->
                    val pending = pendingById[msg.id]
                    val authoritativeParts = sourceParts[msg.id].orEmpty()
                    ChatMessage(
                        message = msg,
                        parts = authoritativeParts.ifEmpty { pending?.toLocalParts().orEmpty() },
                        delivery = pending?.let { deliveryFor(msg.id) },
                    )
                } + optimisticMessages).sortedBy { it.message.time.created },
            )
        }

        // Resolve agent from last user message if not explicitly changed
        val effectiveAgent = if (!isAgentExplicitlySelected) {
            val lastUserAgent = modelSelectionHistory(sessionMessages, revertState)
                .filterIsInstance<Message.User>()
                .filter { it.agent != null }
                .maxByOrNull { it.time.created }
                ?.agent
            session?.agent ?: lastUserAgent ?: selectedAgent
        } else {
            selectedAgent
        }

        val effectiveModel = resolveChatModelSelection(
            selected = modelChoice.model,
            messages = sessionMessages,
            configuredModel = configuredModel,
            agentModel = agents.firstOrNull { it.name == effectiveAgent }?.model,
            providers = providers,
            catalogLoaded = allProviders.any { it.models.isNotEmpty() },
            hasHiddenModels = hiddenModels.isNotEmpty(),
            defaultsReady = defaultsReady,
            revert = revertState,
            historyComplete = historyComplete,
            sessionModel = session?.model,
        )

        // Compute cost/token totals from assistant messages
        val assistantMessages = sessionMessages.filterIsInstance<Message.Assistant>()
        val totalCost = assistantMessages.sumOf { it.cost ?: 0.0 }
        val totalInputTokens = assistantMessages.sumOf { it.tokens?.input ?: 0 }
        val totalOutputTokens = assistantMessages.sumOf { it.tokens?.output ?: 0 }
        // Context usage: total tokens from the last assistant message with output > 0
        val lastWithOutput = assistantMessages.lastOrNull { (it.tokens?.output ?: 0) > 0 }
        val lastContextTokens = lastWithOutput?.tokens?.let { t ->
            t.input + t.output + t.reasoning + t.cache.read + t.cache.write
        } ?: 0
        val contextUsage = ContextUsageDetails(
            input = lastWithOutput?.tokens?.input ?: 0,
            output = lastWithOutput?.tokens?.output ?: 0,
            reasoning = lastWithOutput?.tokens?.reasoning ?: 0,
            cacheRead = lastWithOutput?.tokens?.cache?.read ?: 0,
            cacheWrite = lastWithOutput?.tokens?.cache?.write ?: 0,
            sessionInput = totalInputTokens,
            sessionOutput = totalOutputTokens,
            sessionReasoning = assistantMessages.sumOf { it.tokens?.reasoning ?: 0 },
            sessionCacheRead = assistantMessages.sumOf { it.tokens?.cache?.read ?: 0 },
            sessionCacheWrite = assistantMessages.sumOf { it.tokens?.cache?.write ?: 0 },
            totalCost = totalCost,
            userMessages = sessionMessages.count { it is Message.User },
            assistantMessages = assistantMessages.size,
        )

        val currentModel = providers.find { it.id == effectiveModel?.providerId }
            ?.models?.get(effectiveModel?.modelId)

        ChatUiState(
            sessionTitle = session?.title ?: "Chat",
            sessionLoaded = session != null,
            parentSessionId = session?.parentId,
            serverName = serverName,
            messages = chatMessages,
            revert = revertState,
            sessionStatus = statuses[sessionId] ?: SessionStatus.Idle,
            pendingInteractions = subagentEvidence.pending.filter { it.sessionId in interactionSessionIds },
            subagentActivities = projectSubagentActivities(serverId, sessionId,
                chatMessages.flatMap { it.parts }.filterIsInstance<Part.Tool>(),
                subagentEvidence, subagentJobs),
            activeBackgroundSubagents = if (backgroundReady && isV2Connection())
                activeBackgroundSubagents(serverId, sessionId, subagentEvidence, subagentSnapshot) else emptyList(),
            isLoading = loading,
            error = error,
            isSending = sending,
            providers = providers,
            hasServerModelCatalog = allProviders.any { it.models.isNotEmpty() },
            defaultModels = defaultModels,
            selectedProviderId = effectiveModel?.providerId,
            selectedModelId = effectiveModel?.modelId,
            totalCost = totalCost,
            totalInputTokens = totalInputTokens,
            totalOutputTokens = totalOutputTokens,
            agents = agents.filter { it.mode != "subagent" && !it.hidden },
            selectedAgent = effectiveAgent,
            selectedVariant = modelChoice.variantFor(effectiveModel, session?.model, currentModel?.variants?.keys.orEmpty()),
            commands = commands,
            hasOlderMessages = hasOlderMessages,
            isLoadingOlder = isLoadingOlder,
            contextWindow = currentModel?.limit?.context ?: 0,
            lastContextTokens = lastContextTokens,
            contextUsage = contextUsage,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        ChatUiState()
    )

    init {
        viewModelScope.launch {
            combine(terminalTargetChanges, contextReadiness, legacyTerminalScope, _screenActive) { _, _, _, _ -> Unit }
                .collect { terminal.contextChanged() }
        }
        viewModelScope.launch {
            combine(connectionStateRepository.configurationRevisions, eventReducer.sessionLocationRevisions,
                contextReadiness) { _, _, _ -> Unit }.collect { forks.contextChanged() }
        }
        viewModelScope.launch {
            combine(connectionStateRepository.connectionChanges, eventReducer.subagentEvidence,
                eventReducer.sessionLocationRevisions, catalogRevision, contextReadiness) { _, _, _, _, _ -> Unit }
                .collect { sessionMenu.contextChanged() }
        }
        viewModelScope.launch {
            ServerProtocolRegistry.confirmedProtocols.collect { sessionMenu.contextChanged() }
        }
        viewModelScope.launch {
            combine(scopedConnectedIds, connectionStateRepository.configurationRevisions,
                eventReducer.sessions, eventReducer.sessionLocationRevisions) { _, _, _, _ -> Unit }
                .collect { guiPlugins.contextChanged() }
        }
        viewModelScope.launch {
            scopedConnectedIds.map { serverId in it }.distinctUntilChanged().collect(sideQuestions::connectionChanged)
        }
        viewModelScope.launch {
            combine(eventReducer.sessions, eventReducer.sessionLocationRevisions,
                connectionStateRepository.configurationRevisions, catalogRevision) { _, _, _, _ -> Unit }
                .collect { sideQuestions.contextChanged() }
        }
        // Restore before collecting admission events, which may immediately acknowledge a draft.
        restoreComposerDraft()
        _pendingPrompts.value = pendingPromptRepository.getForSession(serverId, sessionId)
        viewModelScope.launch {
            combine(eventReducer.messages, eventReducer.v2Inbox) { messages, inbox -> messages to inbox }
                .collect { (messagesBySession, inbox) ->
                val confirmedIds = messagesBySession[sessionId].orEmpty().mapTo(mutableSetOf()) { it.id }
                val cancelledIds = inbox.filterValues {
                    it.sessionId == sessionId && it.state == V2InboxState.CANCELLED
                }.keys
                val confirmedPending = _pendingPrompts.value.filter {
                    it.messageId in confirmedIds || it.messageId in cancelledIds
                }
                _pendingPrompts.value.forEach { pending ->
                    if (pending.messageId in confirmedIds || inbox[pending.messageId]?.let {
                            it.sessionId == sessionId && it.state != V2InboxState.CANCELLED
                        } == true
                    ) acceptQuotedDraft(pending)
                }
                if (confirmedPending.isNotEmpty()) {
                    val reconciledIds = confirmedPending.mapTo(mutableSetOf()) { it.messageId }
                    confirmedPending.forEach { pendingPromptRepository.remove(serverId, it.messageId) }
                    _pendingPrompts.value = _pendingPrompts.value.filterNot { it.messageId in reconciledIds }
                }
                val knownIds = _pendingPrompts.value.mapTo(mutableSetOf()) { it.messageId }
                val restored = inbox.mapNotNull { (id, item) ->
                    if (item.sessionId != sessionId || item.state != V2InboxState.QUEUED ||
                        id in confirmedIds || id in knownIds || item.payload == null
                    ) return@mapNotNull null
                    val payload = item.payload as? JsonObject ?: return@mapNotNull null
                    V2InboxItem(id, sessionId, item.itemType.orEmpty(), payload,
                        item.delivery ?: "queue", TimeInfo(item.timestamp)).toPendingPromptRecord()?.copy(serverId = serverId)
                }
                if (restored.isNotEmpty()) {
                    restored.forEach { record ->
                        try { pendingPromptRepository.save(record) }
                        catch (e: Exception) { Log.e(TAG, "Unable to persist server inbox copy", e); _error.value = e.message }
                    }
                    _pendingPrompts.value = (_pendingPrompts.value + restored).sortedBy { it.createdAt }
                }
            }
        }

        viewModelScope.launch {
            settingsRepository.hiddenModels(serverId).collect { hidden ->
                _hiddenModels.value = hidden
                hiddenModelsLoaded = true
                applyProviderFilter()
                _modelDefaultsReady.value = providersLoaded && configLoaded && agentsLoaded
            }
        }

        viewModelScope.launch {
            combine(terminalWorkspaceFlow, settingsRepository.terminalFontSize) { workspace, size -> workspace to size }
                .collect { (workspace, size) -> workspace.setDefaultFontSize(size); terminal.setDefaultFont(size) }
        }

        viewModelScope.launch {
            currentMessageLimit = settingsRepository.initialMessageCount.first()
            val screen = combine(_screenActive, reloadRevision, sessionLoadEpochs) { active, revision, epochs ->
                Triple(active, revision, epochs)
            }
            combine(scopedConnectedIds, screen, eventReducer.subagentEvidence.map { evidence ->
                evidence[serverId]?.sessions?.get(sessionId)?.let { ChatSessionContext(it.directory, it.workspaceId) }
            }.distinctUntilChanged()) { ids, active, context ->
                Triple(active, serverId in ids, context)
            }
                .distinctUntilChanged()
                .collectLatest { (screen, connected, context) ->
                    val active = screen.first
                    invalidateHistoryLoad()
                    _subagentJobs.value = null
                    legacyTerminalScope.value = null
                    updateSessionWorkspace(context?.workspaceId)
                    contextReadiness.value = ChatContextReadiness(context)
                    sessionPromptable = false
                    fileSearchJob?.cancel()
                    _fileSearchResults.value = emptyList()
                    if (active && connected && !sessionDeleted) {
                        _isLoading.value = true
                        _historyError.value = null
                        currentMessageLimit = settingsRepository.initialMessageCount.first()
                        _modelDefaultsReady.value = false
                        configLoaded = false
                        agentsLoaded = false
                        providersLoaded = false
                        if (!loadSession()) { _isLoading.value = false; return@collectLatest }
                        reconcileV2Inbox()
                        if (getSessionDirectory() != null) loadMessages() else _isLoading.value = false
                        loadPendingRequests()
                    } else {
                        messageLoadJob?.cancel()
                        _isLoading.value = false
                        _isLoadingOlder.value = false
                        _historyError.value = null
                    }
                }
        }
        viewModelScope.launch {
            api.catalogChanges.collect { changed -> if (changed == conn) catalogRevision.update { it + 1 } }
        }
        viewModelScope.launch {
            combine(contextReadiness, _screenActive, scopedConnectedIds, catalogRevision) { ready, active, connected, revision ->
                Triple(ready, active && serverId in connected, revision)
            }.collectLatest { (ready, available, _) ->
                _modelDefaultsReady.value = false
                providersLoaded = false
                configLoaded = false
                agentsLoaded = false
                _allProviders.value = emptyList()
                _providers.value = emptyList()
                _defaultModels.value = emptyMap()
                _configuredModel.value = null
                _agents.value = emptyList()
                _commands.value = emptyList()
                if (available && ready.ready == true && ready.context == currentSessionContext()) {
                    loadProviders()
                    loadAgents()
                    loadCommands()
                }
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(3_000)
                if (_screenActive.value && isServerConnected()) {
                    if (isV2Connection()) {
                        reconcileV2Inbox()
                    }
                    loadPendingRequests()
                    reconcileActiveStatus()
                }
            }
        }
        viewModelScope.launch {
            val invocations = eventReducer.subagentEvidence.map { sources ->
                val evidence = sources[serverId] ?: dev.minios.ocremote.data.repository.ScopedSubagentEvidence(serverId)
                scopedChatMessages(serverId, sessionId, evidence).flatMap { it.parts }.filterIsInstance<Part.Tool>()
                    .filter { it.tool == "task" || it.tool == "subagent" }
                    .map { it.id to subagentChildId(it) }
            }.distinctUntilChanged()
            combine(contextReadiness, _screenActive, scopedConnectedIds, invocations) { ready, active, ids, keys ->
                Triple(ready, active && serverId in ids, keys)
            }.collectLatest { (ready, available, _) ->
                _subagentJobs.value = null
                if (available && ready.ready == true && ready.context == currentSessionContext()) {
                    subagentJobsSupported = null
                    subagentRefreshBudget.reset()
                    val periodic = kotlinx.coroutines.flow.flow {
                        while (true) {
                            emit(Unit)
                            delay(15_000)
                        }
                    }
                    val started = eventReducer.runningJobs.filter { (server, owner) ->
                        server == serverId && (owner == sessionId || eventReducer.subagentEvidence.value[serverId]?.let {
                            owner in backgroundFamily(serverId, sessionId, it)
                        } == true)
                    }.map { Unit }
                    kotlinx.coroutines.flow.merge(periodic, started).conflate().collect {
                        // Independent of parent activity and other reconciliation; no request can
                        // keep this screen-owned pass alive indefinitely.
                        withTimeoutOrNull(12_000) { reconcileSubagents() }
                    }
                }
            }
        }
        viewModelScope.launch {
            combine(
                contextReadiness,
                backgroundCommandScreenState,
                connectionStateRepository.connectionChanges,
                eventReducer.sessionLocationRevisions,
            ) { ready, screen, _, locations ->
                val (active, screenRevision) = screen
                val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
                val directory = ready.directory
                if (active && connection.matchesConfiguration && connection.connected && isV2Connection() &&
                    ready.ready == true && ready.context == currentSessionContext() &&
                    !directory.isNullOrBlank()
                ) {
                    BackgroundCommandsBinding(
                        serverId, sessionId, conn, connection.configurationRevision, directory,
                        connectionRevision = connection.connectionRevision,
                        locationRevision = locations[sessionId] ?: 0L,
                        screenRevision = screenRevision,
                    )
                } else null
            }.distinctUntilChanged().collect { target ->
                backgroundCommands.bind(
                    target,
                    eventReducer.sessionDetailsChanges
                        .filter { it == null || it == sessionId }
                        .map { Unit },
                )
            }
        }

    }

    internal fun refreshBackgroundWork() {
        if (!_screenActive.value || !isServerConnected() || !isV2Connection()) return
        backgroundCommands.refresh()
        viewModelScope.launch { withTimeoutOrNull(12_000) { reconcileSubagents() } }
    }

    private suspend fun reconcileSubagents() {
        if (!subagentRefreshMutex.tryLock()) return
        try {
            if (!_screenActive.value || !isServerConnected()) return
            val directory = getSessionDirectory() ?: return
            val context = currentSessionContext()
            val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
            val locationRevision = eventReducer.sessionLocationRevisions.value[sessionId]
            val screen = backgroundCommandScreenState.value
            fun current() = _screenActive.value && isServerConnected() &&
                connection == connectionStateRepository.connectionSnapshot(serverId, conn) &&
                screen == backgroundCommandScreenState.value &&
                locationRevision == eventReducer.sessionLocationRevisions.value[sessionId] &&
                context == currentSessionContext() && directory == getSessionDirectory()
            val v2 = isV2Connection()
            // A failed job read must not suppress live descendant reconciliation.
            if (v2 && subagentJobsSupported != false) {
                try {
                    val result = withTimeoutOrNull(5_000) {
                        // Wrap so a genuinely unsupported endpoint is distinct from a timeout.
                        api.listFamilyBackgroundJobs(conn, sessionId).let { it to Unit }
                    }
                    if (!current()) return
                    if (result != null) subagentJobsSupported = result.first != null
                    _subagentJobs.value = result?.first?.let { BackgroundJobSnapshot(serverId, sessionId, it) }
                } catch (e: Exception) {
                    e.rethrowCancellation()
                    Log.e(TAG, "Failed to reconcile subagent jobs", e)
                    if (!current()) return
                    _subagentJobs.value = null
                }
            }
            val evidence = eventReducer.subagentEvidence.value[serverId]
                ?: dev.minios.ocremote.data.repository.ScopedSubagentEvidence(serverId)
            val tools = scopedChatMessages(serverId, sessionId, evidence).flatMap { it.parts }.filterIsInstance<Part.Tool>()
                .filter { it.tool == "task" || it.tool == "subagent" }
            val invocations = tools.mapNotNull { tool -> subagentChildId(tool)?.let { it to tool.id } }
                .groupBy({ it.first }, { it.second })
            if (evidence.sessions[sessionId]?.let {
                it.directory == context?.directory && it.workspaceId == context?.workspaceId
            } != true) return
            val jobSnapshot = _subagentJobs.value?.jobs.orEmpty()
            val jobs = jobSnapshot.mapNotNull { it.subagent }
            val activities = projectSubagentActivities(serverId, sessionId, tools, evidence, jobs)
            val family = if (v2) backgroundFamily(serverId, sessionId, evidence) else emptyMap()
            val expectedParents = jobSnapshot.asSequence().filter { it.isRunning && it.run !in evidence.endedJobs }
                .mapNotNull { it.subagent }
                .filter { it.parentSessionId in family &&
                    it.childSessionId != sessionId && it.childSessionId != it.parentSessionId }
                .filter { job -> evidence.sessions[job.childSessionId]?.let {
                    it.serverId == serverId && it.parentId == job.parentSessionId && !it.isArchived
                } ?: true }
                .groupBy { it.childSessionId }.mapValues { (_, history) -> history.maxByOrNull { it.started }!!.parentSessionId }
            val candidates = subagentRefreshBudget.select(activities, invocations, expectedParents.keys.toList())
            val children = subagentRecoveryChildren(serverId, evidence, candidates, v2,
                directory, context?.workspaceId)
            val statusChildren = if (v2) family.keys - sessionId else children.filter { it.statusInParentScope }
                .mapTo(mutableSetOf()) { it.sessionId }
            if (statusChildren.isNotEmpty()) {
                val revision = eventReducer.captureSubagentRevision(serverId)
                try {
                    val statuses = api.listSessionStatuses(conn, directory, context?.workspaceId)
                    if (!current()) return
                    val values = if (v2) statusChildren.associateWith { statuses[it] ?: SessionStatus.Idle }
                        else statuses.filterKeys { it in statusChildren }
                    // V1 omission is unknown, never an Idle observation, and out-of-location
                    // children are not part of this response's reconciliation set at all.
                    eventReducer.reconcileSubagentStatuses(serverId, revision, values,
                        if (v2) emptySet() else statusChildren - values.keys)
                } catch (e: Exception) {
                    e.rethrowCancellation()
                    Log.e(TAG, "Failed to reconcile child session statuses", e)
                }
            }
            // Eight child reads per pass, round-robin, never recursively reload history or all servers.
            children.forEach { target ->
                val childId = target.sessionId
                val sessionRevision = eventReducer.captureChildSessionRevision(serverId, childId)
                try {
                    val child = api.getSession(conn, childId, target.directory, target.workspaceId)
                    if (!current()) return
                    val expectedParent = expectedParents[childId] ?: sessionId
                    if (child.id == childId && child.parentId == expectedParent)
                        eventReducer.reconcileChildSession(serverId, child, sessionRevision)
                } catch (e: Exception) {
                    e.rethrowCancellation()
                    Log.e(TAG, "Failed to reconcile child session", e)
                }
            }
        } finally {
            subagentRefreshMutex.unlock()
        }
    }

    private suspend fun reconcileV2Inbox() {
        if (!isV2Connection() || !isServerConnected()) return
        val configuration = connectionStateRepository.configurationRevision(serverId)
        try {
            val revision = eventReducer.captureV2InboxRevision()
            val session = api.getSession(conn, sessionId, sessionDirectory)
            val inbox = api.listSessionInbox(conn, sessionId)
            kotlin.coroutines.coroutineContext.ensureActive()
            if (!isServerConnected() || configuration != connectionStateRepository.configurationRevision(serverId)) return
            eventReducer.upsertSession(serverId, session)
            eventReducer.reconcileV2Inbox(
                sessionId,
                inbox.associate { item ->
                    item.id to V2InboxInfo(item.sessionId, V2InboxState.QUEUED, item.delivery,
                        item.payload, item.time.created, item.type)
                },
                revision,
            )
            markPendingUncertain(_pendingPrompts.value.filter { System.currentTimeMillis() - it.createdAt > 10_000 }.mapTo(mutableSetOf()) { it.messageId })
        } catch (e: Exception) {
            e.rethrowCancellation()
            Log.e(TAG, "Failed to reconcile v2 session inbox", e)
        }
        reconcileStoredPendingPrompts()
    }

    /** Reconcile old local copies without loading the entire chat or resending any request. */
    private suspend fun reconcileStoredPendingPrompts() {
        if (!_screenActive.value || !isServerConnected()) return
        val directory = getSessionDirectory() ?: return
        val context = currentSessionContext()
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        val location = eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L
        fun current() = _screenActive.value && isServerConnected() &&
            connection == connectionStateRepository.connectionSnapshot(serverId, conn) &&
            directory == getSessionDirectory() && context == currentSessionContext() &&
            location == (eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L)
        val confirmed = withTimeoutOrNull(8_000) {
            pendingConfirmation.confirm(_pendingPrompts.value, serverId, sessionId, ::current,
                fetch = { record -> api.getMessage(conn, sessionId, record.messageId) },
                failed = { error ->
                    // Failed GET (including 404) leaves the copy intact; never infer failed delivery.
                    Log.w(TAG, "Pending confirmation unavailable: ${error.javaClass.simpleName}")
                })
        } ?: return
        if (!current()) return
        _pendingPrompts.value.filter { it.messageId in confirmed }.forEach(::acceptQuotedDraft)
        val removed = confirmed.filterTo(mutableSetOf()) { pendingPromptRepository.remove(serverId, it) }
        if (removed.isNotEmpty()) {
            _pendingPrompts.update { records -> records.filterNot { it.messageId in removed } }
            Log.i(TAG, "Confirmed ${removed.size} stored prompt(s) by exact ID")
        }
        // Do not merge an old isolated message into the recent-history window or move the scroll position.
    }

    private suspend fun reconcileActiveStatus() {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        if (!connection.connected) return
        val directory = getSessionDirectory() ?: return
        val context = currentSessionContext()
        val locationRevision = eventReducer.sessionLocationRevisions.value[sessionId]
        val statusRevision = eventReducer.captureSessionStatusRevision()
        fun isCurrent() = _screenActive.value &&
            connection == connectionStateRepository.connectionSnapshot(serverId, conn) &&
            context == currentSessionContext() && directory == getSessionDirectory() &&
            locationRevision == eventReducer.sessionLocationRevisions.value[sessionId] &&
            statusRevision == eventReducer.captureSessionStatusRevision()
        val localStatus = eventReducer.sessionStatuses.value[sessionId]
        val hasRunningTool = eventReducer.messages.value[sessionId].orEmpty().any { message ->
            eventReducer.parts.value[message.id].orEmpty().any { part ->
                part is Part.Tool && part.state is ToolState.Running
            }
        }
        val hasPending = _pendingPrompts.value.isNotEmpty()
        if (localStatus !is SessionStatus.Busy && !hasRunningTool && !hasPending) return

        try {
            val remoteStatus = api.listSessionStatuses(conn, directory, context?.workspaceId)[sessionId] ?: SessionStatus.Idle
            if (!isCurrent()) return
            if (hasPending || remoteStatus is SessionStatus.Idle && (localStatus !is SessionStatus.Idle || hasRunningTool)) {
                val messages = api.listMessages(conn, sessionId, limit = 50, directory = directory)
                if (!isCurrent()) return
                eventReducer.mergeMessages(sessionId, messages, serverId = serverId)
                reconcilePendingPrompts(messages, minimumAgeMs = 10_000L)
            }
            // A delayed REST snapshot must not resurrect execution after an SSE interrupt (or ABA).
            eventReducer.reconcileChildStatuses(statusRevision, mapOf(sessionId to remoteStatus))
        } catch (e: Exception) {
            e.rethrowCancellation()
            if (BuildConfig.DEBUG) Log.d(TAG, "Failed to reconcile active status for $sessionId: ${e.message}")
        }
    }

    /** Load the session info to get its directory for correct project context. */
    private suspend fun loadSession(): Boolean {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        suspend fun requireCurrentConnection() {
            kotlin.coroutines.coroutineContext.ensureActive()
            if (sessionDeleted || !connection.connected || connection != connectionStateRepository.connectionSnapshot(serverId, conn))
                throw CancellationException("Session connection changed")
        }
        val requestedContext = currentSessionContext()
        var resolvedContext = requestedContext
        var resolvedDirectory: String? = null
        var resolved = false
        var parentLocation = 0L
        try {
            val family = loadScopedSessionFamily(
                reducer = eventReducer,
                serverId = serverId,
                sessionId = sessionId,
                maxSessions = MAX_CHILD_SESSIONS,
                fetchParent = { api.getSession(conn, sessionId, directory = sessionDirectory) },
                resolveDirectory = { session ->
                    parentLocation = eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L
                    if (session.workspaceId != null && !isV2Connection())
                        api.getServerPaths(conn, session.directory, session.workspaceId).directory else session.directory
                },
                fetchChildren = { parent, directory, remaining ->
                    api.listChildSessions(conn, parent.id, directory, remaining, parent.workspaceId)
                },
                requireCurrent = ::requireCurrentConnection,
                onChildError = { parent, error -> Log.e(TAG, "Failed to load children for session $parent", error) },
                onParentScopeResolved = { session, directory ->
                    val context = ChatSessionContext(session.directory, session.workspaceId)
                    if (ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V1 &&
                        currentSessionContext() == context && parentLocation == (eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L)
                    ) {
                        // Ordinary terminals only need the authoritative parent/workspace path.
                        // Child enumeration, inbox and message history are unrelated to PTY scope.
                        updateSessionWorkspace(session.workspaceId)
                        legacyTerminalScope.value = LegacyTerminalScope(context, UnifiedTerminalController.TerminalTarget(
                            session.copy(directory = directory), connection.configurationRevision, connection.connectionRevision, parentLocation,
                        ))
                    }
                },
            )
            val session = family.session
            val context = ChatSessionContext(session.directory, session.workspaceId)
            if (currentSessionContext() != context || parentLocation != (eventReducer.sessionLocationRevisions.value[sessionId] ?: 0L)) {
                return false
            }
            updateSessionWorkspace(session.workspaceId)
            val directory = family.directory
            sessionDirectory = directory
            resolvedDirectory = directory
            resolvedContext = context
            sessionPromptable = sessionAcceptsPrompts(session)
            resolved = true
        } catch (e: Exception) {
            e.rethrowCancellation()
            resolved = false
            sessionPromptable = false
            _historyError.value = appContext.getString(R.string.workspace_context_unavailable)
            Log.e(TAG, "Failed to load session info", e)
        } finally {
            if (currentSessionContext() == resolvedContext) {
                contextReadiness.value = ChatContextReadiness(resolvedContext, resolvedDirectory, resolved)
            }
        }
        return resolved
    }

    private fun invalidateHistoryLoad() {
        historyGeneration++
        messageLoadJob?.cancel()
        olderLoadJob?.cancel()
        olderMessagesCursor = null
        _hasOlderMessages.value = false
        _isLoadingOlder.value = false
    }

    fun retryLoading() {
        if (getSessionDirectory() == null) reloadSession() else loadMessages()
    }

    fun loadMessages() {
        if (!isServerConnected()) return
        val directory = getSessionDirectory() ?: return
        val context = currentSessionContext()
        invalidateHistoryLoad()
        val generation = historyGeneration
        suspend fun requireCurrent() {
            kotlin.coroutines.coroutineContext.ensureActive()
            if (generation != historyGeneration || context != currentSessionContext()) throw CancellationException("History context changed")
        }
        _historyComplete.value = false
        messageLoadJob = viewModelScope.launch {
            _isLoading.value = true
            _historyError.value = null
            try {
                val initialLimit = fastInitialMessageLimit(currentMessageLimit)
                val firstPage = api.listMessagesPage(
                    conn,
                    sessionId,
                    limit = initialLimit,
                    directory = directory,
                )
                requireCurrent()
                val messages = firstPage.messages.toMutableList()
                val revertMessageId = eventReducer.sessions.value.find { it.id == sessionId }?.revert?.messageId
                var nextCursor = firstPage.nextCursor
                val knownIds = messages.mapTo(mutableSetOf()) { it.info.id }
                var recoveryPages = 0

                olderMessagesCursor = nextCursor
                eventReducer.mergeMessages(sessionId, messages, serverId = serverId)
                _historyComplete.value = firstPage.nextCursor == null
                _historyLoaded.value = true
                reconcilePendingPrompts(
                    authoritative = messages,
                    minimumAgeMs = 10_000L,
                )
                _hasOlderMessages.value = nextCursor != null
                _isLoading.value = false
                if (BuildConfig.DEBUG) {
                    Log.d(
                        TAG,
                        "Displayed initial ${messages.size} messages for session $sessionId " +
                            "(requested=$initialLimit, hasOlder=${_hasOlderMessages.value})",
                    )
                }

                while (nextCursor != null) {
                    val needsConfiguredHistory = messages.size < currentMessageLimit
                    val needsRevertHistory = !needsConfiguredHistory &&
                        recoveryPages < MAX_REVERT_RECOVERY_PAGES &&
                        needsOlderHistoryForRevert(knownIds, revertMessageId)
                    if (!needsConfiguredHistory && !needsRevertHistory) break

                    val requestedCursor = nextCursor
                    val pageLimit = if (needsConfiguredHistory) {
                        backgroundMessageLimit(messages.size, currentMessageLimit)
                    } else {
                        currentMessageLimit
                    }
                    _isLoadingOlder.value = true
                    val olderPage = try {
                        api.listMessagesPage(
                            conn,
                            sessionId,
                            limit = pageLimit,
                            before = requestedCursor,
                            directory = directory,
                        )
                    } catch (e: Exception) {
                        e.rethrowCancellation()
                        Log.e(TAG, "Failed to preload older messages", e)
                        break
                    }
                    requireCurrent()
                    messages += olderPage.messages
                    knownIds += olderPage.messages.map { it.info.id }
                    eventReducer.mergeMessages(sessionId, olderPage.messages, serverId = serverId)
                    _historyComplete.value = olderPage.nextCursor == null
                    if (needsRevertHistory) recoveryPages++
                    nextCursor = olderPage.nextCursor?.takeUnless { it == requestedCursor }
                    olderMessagesCursor = nextCursor
                    _hasOlderMessages.value = nextCursor != null
                    if (olderPage.messages.isEmpty()) break
                }
                olderMessagesCursor = nextCursor
                _hasOlderMessages.value = nextCursor != null
                if (BuildConfig.DEBUG) {
                    Log.d(
                        TAG,
                        "Finished background history load: ${messages.size} messages for session $sessionId " +
                            "(limit=$currentMessageLimit, revertRecoveryPages=$recoveryPages, hasOlder=${_hasOlderMessages.value})",
                    )
                }
            } catch (e: Exception) {
                e.rethrowCancellation()
                requireCurrent()
                Log.e(TAG, "Failed to load messages", e)
                // On OOM or other memory errors, retry with a smaller limit
                if (e is OutOfMemoryError || (e.cause is OutOfMemoryError)) {
                    Log.w(TAG, "OOM loading messages, retrying with smaller limit")
                    currentMessageLimit = (currentMessageLimit / 2).coerceAtLeast(10)
                    try {
                        val page = api.listMessagesPage(
                            conn,
                            sessionId,
                            limit = currentMessageLimit,
                            directory = directory,
                        )
                        requireCurrent()
                        val messages = page.messages
                        olderMessagesCursor = page.nextCursor
                        eventReducer.mergeMessages(sessionId, messages, serverId = serverId)
                        _historyComplete.value = page.nextCursor == null
                        _historyLoaded.value = true
                        _hasOlderMessages.value = page.nextCursor != null
                        if (BuildConfig.DEBUG) Log.d(TAG, "Retry succeeded: loaded ${messages.size} messages (limit=$currentMessageLimit)")
                    } catch (retryEx: Exception) {
                        retryEx.rethrowCancellation()
                        requireCurrent()
                        Log.e(TAG, "Retry also failed", retryEx)
                        _historyError.value = retryEx.message ?: "Failed to load messages"
                    }
                } else {
                    _historyError.value = e.message ?: "Failed to load messages"
                }
            } finally {
                if (generation == historyGeneration) {
                    _isLoading.value = false
                    _isLoadingOlder.value = false
                }
            }
        }
    }

    fun reloadSession() {
        if (!isServerConnected()) return
        invalidateHistoryLoad()
        _isLoading.value = true
        _historyError.value = null

        legacyTerminalScope.value = null
        contextReadiness.value = ChatContextReadiness(currentSessionContext())
        reloadRevision.update { it + 1 }
    }

    /**
     * Load older messages by doubling the limit and reloading.
     * The server returns the N most recent messages, so we simply request more.
     */
    fun loadOlderMessages() {
        if (!isServerConnected() || _isLoadingOlder.value || messageLoadJob?.isActive == true || olderLoadJob?.isActive == true) return
        val directory = getSessionDirectory() ?: return
        val context = currentSessionContext()
        val generation = historyGeneration
        olderLoadJob = viewModelScope.launch {
            var nextCursor: String? = olderMessagesCursor ?: return@launch
            _isLoadingOlder.value = true
            try {
                val messages = mutableListOf<MessageWithParts>()
                val knownIds = eventReducer.messages.value[sessionId].orEmpty().mapTo(mutableSetOf()) { it.id }
                val revertMessageId = eventReducer.sessions.value.find { it.id == sessionId }?.revert?.messageId
                var recoveryPages = 0
                do {
                    val requestedCursor = nextCursor
                    val page = api.listMessagesPage(
                        conn,
                        sessionId,
                        limit = currentMessageLimit,
                        before = requestedCursor,
                        directory = directory,
                    )
                    kotlin.coroutines.coroutineContext.ensureActive()
                    if (generation != historyGeneration || context != currentSessionContext()) return@launch
                    messages += page.messages
                    _historyComplete.value = page.nextCursor == null
                    knownIds += page.messages.map { it.info.id }
                    recoveryPages++
                    nextCursor = page.nextCursor?.takeUnless { it == requestedCursor }
                    if (page.messages.isEmpty()) break
                } while (
                    nextCursor != null &&
                    recoveryPages < MAX_REVERT_RECOVERY_PAGES &&
                    needsOlderHistoryForRevert(knownIds, revertMessageId)
                )
                eventReducer.mergeMessages(sessionId, messages, serverId = serverId)
                olderMessagesCursor = nextCursor
                _hasOlderMessages.value = nextCursor != null
                if (BuildConfig.DEBUG) {
                    Log.d(
                        TAG,
                        "Loaded older: ${messages.size} messages " +
                            "(revertRecoveryPages=$recoveryPages, hasOlder=${_hasOlderMessages.value})",
                    )
                }
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "Failed to load older messages", e)
            } finally {
                if (generation == historyGeneration) _isLoadingOlder.value = false
            }
        }
    }

    /**
     * Load pending questions from the server REST API.
     * Converts QuestionRequest DTOs to SseEvent.QuestionAsked domain objects.
     * Must be called after loadSession() so sessionDirectory is set.
     */
    private suspend fun loadPendingRequests() {
        val directory = getSessionDirectory() ?: return
        val context = currentSessionContext()
        try {
            val revision = eventReducer.pendingSnapshotRevision()
            val subagentRevision = eventReducer.captureSubagentRevision(serverId)
            val allPermissions = api.listPendingPermissions(conn, directory = directory, workspaceId = context?.workspaceId)
            val allQuestions = api.listPendingQuestions(conn, directory = directory, workspaceId = context?.workspaceId)
            if (currentSessionContext() != context || getSessionDirectory() != directory) return
            val result = reconcileChatPendingResponse(eventReducer, serverId, sessionId, directory, context?.workspaceId,
                isV2Connection(), subagentRevision, revision, allPermissions, allQuestions)
            Log.i(
                TAG,
                "Pending requests loaded: session=$sessionId descendants=${result.sessionCount} " +
                    "permissions=${result.permissionCount}/${allPermissions.size} " +
                    "questions=${result.questionCount}/${allQuestions.size} applied=${result.scopedApplied}/${result.generalApplied}",
            )
        } catch (e: Exception) {
            e.rethrowCancellation()
            Log.e(TAG, "Failed to load pending requests: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    // Removed initModelFromMessages as it's handled reactively

    private suspend fun loadProviders() {
        val context = currentSessionContext()
        val directory = getSessionDirectory() ?: return
        try {
            val response = api.getProviders(conn, directory, context?.workspaceId)
            kotlin.coroutines.coroutineContext.ensureActive()
            if (context != currentSessionContext() || directory != getSessionDirectory()) return
            _allProviders.value = response.providers
            applyProviderFilter()
            _defaultModels.value = response.default
            providersLoaded = true
            if (BuildConfig.DEBUG) Log.d(TAG, "Loaded ${response.providers.size} providers, defaults: ${response.default}")
        } catch (e: Exception) {
            e.rethrowCancellation()
            Log.e(TAG, "Failed to load providers", e)
        }
        try {
            val config = api.getConfig(conn, directory, context?.workspaceId)
            kotlin.coroutines.coroutineContext.ensureActive()
            if (context != currentSessionContext() || directory != getSessionDirectory()) return
            _configuredModel.value = configuredModelSelection(config.model)
            configLoaded = true
        } catch (e: Exception) {
            e.rethrowCancellation()
            Log.e(TAG, "Failed to load configured chat model", e)
        }
    }

    private fun applyProviderFilter() {
        val hidden = _hiddenModels.value
        val filtered = _allProviders.value
            .map { provider ->
                provider.copy(
                    models = provider.models.filterKeys { modelId ->
                        "${provider.id}:$modelId" !in hidden
                    }
                )
            }
            .filter { it.models.isNotEmpty() }
        _providers.value = filtered
    }

    private suspend fun loadAgents() {
        val context = currentSessionContext()
        val directory = getSessionDirectory() ?: return
        try {
            val agents = api.listAgents(conn, directory, context?.workspaceId)
            kotlin.coroutines.coroutineContext.ensureActive()
            if (context != currentSessionContext() || directory != getSessionDirectory()) return
            _agents.value = agents
            agentsLoaded = true
            _modelDefaultsReady.value = providersLoaded && configLoaded && hiddenModelsLoaded
            if (BuildConfig.DEBUG) Log.d(TAG, "Loaded ${agents.size} agents: ${agents.map { it.name }}")
        } catch (e: Exception) {
            e.rethrowCancellation()
            Log.e(TAG, "Failed to load agents", e)
        }
    }

    fun selectAgent(name: String) {
        _selectedAgent.value = name to true
    }

    private suspend fun loadCommands() {
        val context = currentSessionContext()
        val directory = getSessionDirectory() ?: return
        try {
            val commands = api.listCommands(conn, directory, context?.workspaceId)
            kotlin.coroutines.coroutineContext.ensureActive()
            if (context != currentSessionContext() || directory != getSessionDirectory()) return
            _commands.value = commands
            if (BuildConfig.DEBUG) Log.d(TAG, "Loaded ${commands.size} commands: ${commands.map { it.name }}")
        } catch (e: Exception) {
            e.rethrowCancellation()
            Log.e(TAG, "Failed to load commands", e)
        }
    }

    fun selectVariant(providerId: String, modelId: String, name: String?) {
        val model = ModelSelection(providerId, modelId)
        val variants = _providers.value.chatModelVariants(model)
        if (variants.isEmpty() || (name != null && name !in variants)) return
        _modelChoice.value = ChatModelChoice(model, name)
    }

    fun selectModel(providerId: String, modelId: String) {
        val model = ModelSelection(providerId, modelId)
        val choice = _modelChoice.value
        if (choice.model == model) return
        val variant = if (currentModelSelection(selected = choice.model) == model) {
            val sessionModel = eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.model
            choice.variantFor(model, sessionModel, _providers.value.chatModelVariants(model))
        } else null
        _modelChoice.value = ChatModelChoice(model, variant)
    }

    private fun currentAgentSelection(): String {
        val (selected, explicit) = _selectedAgent.value
        val session = eventReducer.sessions.value.firstOrNull { it.id == sessionId }
        if (!explicit && session?.agent != null) return session.agent
        val revert = session?.revert
        return if (explicit) selected else modelSelectionHistory(
            eventReducer.messages.value[sessionId].orEmpty(),
            revert,
        )
            .filterIsInstance<Message.User>()
            .filter { it.agent != null }
            .maxByOrNull { it.time.created }?.agent ?: selected
    }

    private fun currentModelSelection(
        agent: String = currentAgentSelection(),
        selected: ModelSelection? = _modelChoice.value.model,
    ): ModelSelection? =
        resolveChatModelSelection(
            selected = selected,
            messages = eventReducer.messages.value[sessionId].orEmpty(),
            configuredModel = _configuredModel.value,
            agentModel = _agents.value.firstOrNull { it.name == agent }?.model,
            providers = _providers.value,
            catalogLoaded = _allProviders.value.any { it.models.isNotEmpty() },
            hasHiddenModels = _hiddenModels.value.isNotEmpty(),
            defaultsReady = _modelDefaultsReady.value,
            revert = eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.revert,
            historyComplete = _historyComplete.value,
            sessionModel = eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.model,
        )

    // ============ @ File Mention Search ============

    /** Search files and directories for @-mention autocomplete. Debounced by 200ms. */
    fun searchFilesForMention(query: String) {
        if (!isServerConnected()) return
        fileSearchJob?.cancel()
        if (query.isEmpty()) {
            // Show recent/top files immediately with no debounce
            fileSearchJob = viewModelScope.launch {
                try {
                    val location = resolvedSessionContext() ?: return@launch
                    val results = api.findFiles(
                        conn = conn,
                        query = "",
                        dirs = "true",
                        directory = location.first,
                        limit = 15,
                        workspaceId = location.second,
                    )
                    _fileSearchResults.value = results
                } catch (e: Exception) {
                    e.rethrowCancellation()
                    Log.e(TAG, "File search failed", e)
                    _fileSearchResults.value = emptyList()
                }
            }
            return
        }
        fileSearchJob = viewModelScope.launch {
            delay(150) // debounce
            try {
                val location = resolvedSessionContext() ?: return@launch
                val results = api.findFiles(
                    conn = conn,
                    query = query,
                    dirs = "true",
                    directory = location.first,
                    limit = 15,
                    workspaceId = location.second,
                )
                _fileSearchResults.value = results
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "File search failed", e)
                _fileSearchResults.value = emptyList()
            }
        }
    }

    /** Add a confirmed file path (user selected it from the popup) */
    fun confirmFilePath(path: String) {
        if (getSessionDirectory() == null || path !in _fileSearchResults.value) return
        _confirmedFilePaths.value = _confirmedFilePaths.value + path
    }

    /** Clear file search results (e.g. when popup is closed) */
    fun clearFileSearch() {
        fileSearchJob?.cancel()
        _fileSearchResults.value = emptyList()
    }

    /** Clear confirmed file paths (e.g. after sending a message) */
    fun clearConfirmedPaths() {
        _confirmedFilePaths.value = emptySet()
    }

    // ============ Draft Management ============

    /** Update the draft text (called on every keystroke). */
    fun updateDraftText(text: String) {
        _draftText.value = text
    }

    internal fun appendSharedDraftText(text: String): String {
        val current = _draftText.value
        val merged = if (current.isEmpty()) text else "$current\n\n$text"
        _draftText.value = merged
        clearFileSearch()
        saveDraft()
        return merged
    }

    internal fun addDraftQuote(text: String) {
        if (text.isBlank()) return
        _draftQuotes.value += DraftQuote(java.util.UUID.randomUUID().toString(), text)
        saveDraft()
    }

    internal fun removeDraftQuote(id: String) {
        _draftQuotes.value = _draftQuotes.value.filterNot { it.id == id }
        saveDraft()
    }

    internal fun commentOnDraftQuote(id: String, comment: String?) {
        _draftQuotes.value = _draftQuotes.value.map {
            if (it.id == id) it.copy(comment = comment?.takeIf(String::isNotBlank)) else it
        }
        saveDraft()
    }

    private fun restoreComposerDraft() {
        val draft = draftRepository.getDraft(workspaceKey) ?: return
        val model = if (draft.selectedProviderId != null && draft.selectedModelId != null) {
            ModelSelection(draft.selectedProviderId, draft.selectedModelId)
        } else null
        _modelChoice.value = ChatModelChoice(model, draft.selectedVariant?.takeIf { it.isNotBlank() })
        _draftText.value = draft.text
        _draftQuotes.value = draft.quotes
        _draftAttachmentUris.value = draft.imageUris
        draftAttachmentSources = draft.attachmentSources
        _draftImageDetails.value = draft.imageDetails
        _confirmedFilePaths.value = draft.confirmedFilePaths.toSet()
        if (!draft.selectedAgent.isNullOrBlank()) _selectedAgent.value = draft.selectedAgent to true
    }

    /** Add an attachment URI to the draft. */
    fun addDraftAttachment(uri: String) {
        _draftAttachmentUris.value = _draftAttachmentUris.value + uri
    }

    /** Remove an attachment URI from the draft by index. */
    fun removeDraftAttachment(index: Int) {
        val current = _draftAttachmentUris.value.toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            _draftImageDetails.update { details -> details.filterIndexed { i, _ -> i != index } }
            _draftAttachmentUris.value = current
        }
    }

    /** Clear all draft state (called after sending a message). */
    fun clearDraft() {
        _draftText.value = ""
        _draftAttachmentUris.value = emptyList()
        _draftImageDetails.value = emptyList()
        draftAttachmentSources = emptyMap()
        if (_draftQuotes.value.isEmpty()) {
            draftRepository.clearDraft(workspaceKey)
            sessionWorkspace.updateDraft(workspaceKey, false)
        } else {
            saveDraft()
        }
    }

    private fun captureDraft(): Draft {
        val agentPair = _selectedAgent.value
        val modelChoice = _modelChoice.value
        return Draft(
            text = _draftText.value,
            imageUris = _draftAttachmentUris.value,
            attachmentSources = draftAttachmentSources.filterKeys { it in _draftAttachmentUris.value },
            imageDetails = _draftImageDetails.value,
            quotes = _draftQuotes.value,
            confirmedFilePaths = _confirmedFilePaths.value.toList(),
            selectedAgent = agentPair.first.takeIf { agentPair.second },
            selectedVariant = modelChoice.variant,
            selectedProviderId = modelChoice.model?.providerId,
            selectedModelId = modelChoice.model?.modelId,
        )
    }

    /** Persist current draft to disk. */
    private fun saveDraft(draft: Draft = captureDraft()) {
        draftRepository.saveDraft(workspaceKey, draft)
        sessionWorkspace.updateDraft(
            workspaceKey, draft.text.isNotBlank() || draft.imageUris.isNotEmpty() || draft.quotes.isNotEmpty(),
        )
    }

    private fun acceptQuotedDraft(pending: PendingPromptRecord) {
        if (pending.serverId != serverId || pending.sessionId != sessionId) return
        val submitted = pending.quotedDraft ?: return
        val current = captureDraft()
        val remaining = consumeAcceptedQuoteDraft(current, submitted)
        if (remaining == current) return
        _draftQuotes.value = remaining.quotes
        _draftText.value = remaining.text
        _draftAttachmentUris.value = remaining.imageUris
        _draftImageDetails.value = remaining.imageDetails
        draftAttachmentSources = remaining.attachmentSources
        _confirmedFilePaths.value = remaining.confirmedFilePaths.toSet()
        saveDraft(remaining)
        if (current.text != remaining.text) {
            clearFileSearch()
            _revertedDraftEvent.tryEmit(RevertedDraftPayload(remaining.text, remaining.imageUris))
        }
    }

    override fun onCleared() {
        forks.retainForNavigation()
        sideQuestions.retainForNavigation()
        closeTerminalSession()
        super.onCleared()
        saveDraft()
    }

    /** Get the session directory for building file:// URLs */
    fun getSessionDirectory(): String? = contextReadiness.value.takeIf { it.ready == true && it.context == currentSessionContext() }?.directory

    suspend fun resolvedSessionContext(): Pair<String, String?>? {
        if (!isServerConnected()) return null
        _screenActive.first { it }
        val readiness = combine(contextReadiness, _screenActive, scopedConnectedIds, eventReducer.sessions) { ready, active, connected, sessions ->
            val current = sessions.firstOrNull { it.id == sessionId }?.let { ChatSessionContext(it.directory, it.workspaceId) }
            when {
                !active || serverId !in connected -> ChatContextReadiness(current, ready = false)
                ready.context == current && ready.ready != null -> ready
                else -> null
            }
        }.filterNotNull().first()
        return readiness.directory?.takeIf { readiness.ready == true }?.let { it to readiness.context?.workspaceId }
    }

    fun sendMessage(text: String, attachments: List<PromptPart> = emptyList()): Boolean {
        if (!isServerConnected()) return false
        if (text.isBlank() && attachments.isEmpty()) return false
        val parts = mutableListOf<PromptPart>()
        if (text.isNotBlank()) {
            parts.add(PromptPart(type = "text", text = text))
        }
        parts.addAll(attachments)
        return sendParts(parts)
    }

    /** Send pre-built prompt parts (used when @-file mentions need structured parts). */
    fun sendMessage(promptParts: List<PromptPart>, attachments: List<PromptPart>): Boolean {
        if (!isServerConnected()) return false
        val parts = promptParts + attachments
        if (parts.isEmpty()) return false
        return sendParts(parts)
    }

    internal fun sendComposerMessage(
        rawText: String, promptParts: List<PromptPart>, attachments: List<PromptPart>,
    ): ChatComposerSendResult {
        if (_draftQuotes.value.isEmpty()) {
            return if (sendMessage(promptParts, attachments)) ChatComposerSendResult.SCHEDULED
            else ChatComposerSendResult.REJECTED
        }
        if (_draftText.value != rawText || sideQuestionCommand(rawText) != null || isObsoleteSessionSharingPrompt(rawText)) {
            return ChatComposerSendResult.REJECTED
        }
        val draft = captureDraft()
        // An unknown outcome still owns these quote IDs. Reconcile or explicitly discard
        // the pending copy before permitting a second submission of the same captured quote.
        if (_pendingPrompts.value.any { pending ->
                pending.quotedDraft?.quotes.orEmpty().any { sent -> draft.quotes.any { it.id == sent.id } }
            }
        ) return ChatComposerSendResult.REJECTED
        return if (sendParts(promptParts + attachments, draft)) ChatComposerSendResult.WAITING_FOR_QUOTE_ACCEPTANCE
        else ChatComposerSendResult.REJECTED
    }

    private fun sendParts(originalParts: List<PromptPart>, quotedDraft: Draft? = null): Boolean {
        // /btw is reserved locally even if a caller bypasses the composer or V2 is unavailable.
        // Do this before pending storage, attachment staging or any server prompt/history mutation.
        val text = originalParts.filter { it.type == "text" }.joinToString("") { it.text.orEmpty() }
        if (sideQuestionCommand(text) != null || isObsoleteSessionSharingPrompt(text)) return false
        val parts = originalParts.map { part ->
            if (part.type == "file" && part.source == null) part.copy(source = draftAttachmentSources[part.url]) else part
        }
        if (!sessionPromptable || getSessionDirectory() == null) return false
        if (_isSending.value) return false
        _error.value = null
        _isSending.value = true

        val agent = currentAgentSelection()
        val modelChoice = _modelChoice.value
        val model = currentModelSelection(agent, modelChoice.model)
        val requestModel = if (isV2Connection() && modelChoice.model == null && modelChoice.variant == null) null else model
        val requestAgent = if (isV2Connection() && !_selectedAgent.value.second) null else agent
        val sessionModel = eventReducer.sessions.value.firstOrNull { it.id == sessionId }?.model
        val variant = modelChoice.variantFor(model, sessionModel, _providers.value.chatModelVariants(model))
        val messageId = MessageIdGenerator.next()
        val metadata = quotedDraft?.let { draft ->
            quotePromptMetadata(draft.text, draft.quotes.map { PromptQuote(it.text, it.comment) })
        }
        val pending = PendingPromptRecord(
            serverId = serverId,
            messageId = messageId,
            sessionId = sessionId,
            parts = parts,
            model = model,
            agent = agent,
            variant = variant,
            directory = sessionDirectory,
            createdAt = System.currentTimeMillis(),
            metadata = metadata,
            quotedDraft = quotedDraft,
        )
        try {
            if (quotedDraft != null) saveDraft(quotedDraft)
            pendingPromptRepository.save(pending)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to persist outgoing prompt", e)
            _error.value = e.message
            _isSending.value = false
            return false
        }
        _pendingPrompts.value = _pendingPrompts.value + pending
        val configuration = connectionStateRepository.configurationRevision(serverId)

        viewModelScope.launch {
            try {
                if (!isServerConnected() || configuration != connectionStateRepository.configurationRevision(serverId)) {
                    if (quotedDraft != null) dismissPendingCopy(messageId)
                    return@launch
                }
                api.promptAsync(
                    conn = conn,
                    sessionId = sessionId,
                    messageId = messageId,
                    parts = parts,
                    model = requestModel,
                    agent = requestAgent,
                    variant = variant,
                    directory = pending.directory,
                    metadata = pending.metadata,
                )
                kotlin.coroutines.coroutineContext.ensureActive()
                if (!isServerConnected() || configuration != connectionStateRepository.configurationRevision(serverId)) return@launch
                acceptQuotedDraft(pending)
                eventReducer.updateSessionStatus(sessionId, SessionStatus.Busy)
                reconcileV2Inbox()
                if (BuildConfig.DEBUG) Log.d(TAG, "Sent prompt to session $sessionId (${parts.size} parts)")
                reconcilePendingMessage(messageId)
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "Failed to send message", e)
                if (!isServerConnected() || configuration != connectionStateRepository.configurationRevision(serverId)) return@launch
                _error.value = e.message ?: "Failed to send message"
                val definiteHttpFailure = e is dev.minios.ocremote.data.api.ServerAuthenticationException ||
                    (e is dev.minios.ocremote.data.api.OpenCodeHttpException && e.statusCode in 400..499) ||
                    (e is RuntimeException && e.message?.startsWith("prompt_async failed:") == true)
                if (definiteHttpFailure) {
                    eventReducer.updateSessionStatus(sessionId, SessionStatus.Idle)
                    if (quotedDraft != null &&
                        (e as? dev.minios.ocremote.data.api.OpenCodeHttpException)?.statusCode !in setOf(408, 409)
                    ) dismissPendingCopy(messageId)
                    else markPendingUncertain(setOf(messageId))
                } else {
                    reconcilePendingMessage(messageId)
                }
            } finally {
                _isSending.value = false
            }
        }
        return true
    }

    private suspend fun reconcilePendingMessage(messageId: String) {
        val configuration = connectionStateRepository.configurationRevision(serverId)
        for (delayMs in listOf(150L, 400L, 1_000L, 2_000L, 4_000L)) {
            delay(delayMs)
            if (!isServerConnected() || configuration != connectionStateRepository.configurationRevision(serverId)) return
            if (_pendingPrompts.value.none { it.messageId == messageId }) return
            try {
                val messages = api.listMessages(conn, sessionId, limit = 20)
                kotlin.coroutines.coroutineContext.ensureActive()
                if (!isServerConnected() || configuration != connectionStateRepository.configurationRevision(serverId)) return
                eventReducer.mergeMessages(sessionId, messages, serverId = serverId)
                if (messages.any { it.info.id == messageId }) return
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "Failed to reconcile pending message $messageId", e)
            }
        }
        markPendingUncertain(setOf(messageId))
    }

    private fun reconcilePendingPrompts(authoritative: List<MessageWithParts>, minimumAgeMs: Long) {
        // Absence from transcript does not disprove durable admission to the V2 inbox.
        if (isV2Connection()) return
        if (authoritative.isEmpty()) {
            markPendingUncertain(_pendingPrompts.value.filter { System.currentTimeMillis() - it.createdAt >= minimumAgeMs }
                .mapTo(mutableSetOf()) { it.messageId })
            return
        }
        val staleIds = missingPendingPromptIds(
            pending = _pendingPrompts.value,
            authoritative = authoritative,
            now = System.currentTimeMillis(),
            minimumAgeMs = minimumAgeMs,
        )
        if (staleIds.isEmpty()) return
        val stale = _pendingPrompts.value.filter { it.messageId in staleIds }
        markPendingUncertain(staleIds)
        Log.w(TAG, "Retained ${stale.size} unconfirmed pending prompt(s) for session $sessionId")
    }

    private fun markPendingUncertain(ids: Set<String>) {
        val confirmed = eventReducer.messages.value[sessionId].orEmpty().mapTo(mutableSetOf()) { it.id }
        val admitted = eventReducer.v2Inbox.value
        _pendingPrompts.value.filter { it.messageId in ids && it.messageId !in confirmed && it.messageId !in admitted && !it.uncertain }.forEach { record ->
            val updated = record.copy(uncertain = true)
            try { pendingPromptRepository.save(updated) }
            catch (e: Exception) { Log.e(TAG, "Unable to persist uncertain delivery state", e) }
            _pendingPrompts.update { items -> items.map { if (it.messageId == updated.messageId) updated else it } }
        }
    }

    fun copyPendingToDraft(messageId: String) {
        val pending = _pendingPrompts.value.firstOrNull { it.messageId == messageId } ?: return
        val text = pending.metadata.quotedDisplayText()
            ?: pending.parts.filter { it.type == "text" }.mapNotNull { it.text }.joinToString("\n")
        if (pending.quotedDraft == null || _draftText.value != text) {
            _draftText.value = listOf(_draftText.value, text).filter { it.isNotBlank() }.joinToString("\n\n")
        }
        val quotes = pending.quotedDraft?.quotes ?: pending.metadata.promptQuotes().map {
            DraftQuote(java.util.UUID.randomUUID().toString(), it.text, it.comment)
        }
        _draftQuotes.value += quotes.filter { quote -> _draftQuotes.value.none { it.id == quote.id } }
        val previousUris = _draftAttachmentUris.value
        val recoveredUris = pending.parts.filter { it.type == "file" }.mapNotNull { it.url }.distinct()
        _draftAttachmentUris.value = previousUris + recoveredUris.filterNot { it in previousUris }
        draftAttachmentSources = draftAttachmentSources + pending.parts.mapNotNull { part -> part.url?.let { url -> part.source?.let { url to it } } }.toMap()
        saveDraft()
        _revertedDraftEvent.tryEmit(RevertedDraftPayload(_draftText.value, _draftAttachmentUris.value))
    }

    fun dismissPendingCopy(messageId: String) {
        try {
            check(pendingPromptRepository.remove(serverId, messageId)) { "Unable to discard local copy" }
            _pendingPrompts.update { it.filterNot { record -> record.messageId == messageId } }
        } catch (e: Exception) { Log.e(TAG, "Unable to discard local pending copy", e); _error.value = e.message }
    }

    /**
     * Reply to a permission request.
     * @param requestId The permission request ID
     * @param reply One of: "once", "always", "reject"
     */
    fun replyToPermission(
        requestSessionId: String,
        requestId: String,
        reply: String,
        onResult: (Boolean) -> Unit = {},
    ) {
        val connection = connectionStateRepository.connectionSnapshot(serverId, conn)
        if (!connection.connected || !connection.matchesConfiguration) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            try {
                if (requestSessionId == sessionId && resolvedSessionContext() == null) { onResult(false); return@launch }
                val success = PermissionReplyGate.runIfAvailable(serverId, conn, requestSessionId, requestId) {
                    val pending = eventReducer.pendingInteractions.value.filterIsInstance<PendingInteraction.Permission>()
                        .firstOrNull { it.id == requestId && it.sessionId == requestSessionId } ?: return@runIfAvailable false
                    if (connectionStateRepository.connectionSnapshot(serverId, conn) != connection) return@runIfAvailable false
                    val acknowledged = api.replyToPermission(
                        conn = conn,
                        requestId = requestId,
                        reply = reply,
                        directory = requestDirectory(requestSessionId),
                        workspaceId = requestWorkspace(requestSessionId),
                    )
                    if (acknowledged && connectionStateRepository.connectionSnapshot(serverId, conn) == connection &&
                        pending in eventReducer.pendingInteractions.value) {
                        eventReducer.removePermission(requestSessionId, requestId)
                    }
                    acknowledged
                } ?: false
                onResult(success)
                if (BuildConfig.DEBUG) Log.d(TAG, "Replied to permission $requestId with $reply: $success")
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "Failed to reply to permission", e)
                onResult(false)
            }
        }
    }

    fun abortSession() {
        if (!isServerConnected()) return
        viewModelScope.launch {
            try {
                api.abortSession(conn, sessionId, directory = sessionDirectory)
                if (BuildConfig.DEBUG) Log.d(TAG, "Aborted session $sessionId")
                // Optimistically update session status to Idle so UI reflects change immediately
                eventReducer.updateSessionStatus(sessionId, SessionStatus.Idle)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to abort session", e)
            }
        }
    }

    /**
     * Reply to a question request.
     * @param requestId The question request ID
     * @param answers Answers for each question (list of selected labels per question)
     */
    fun replyToQuestion(
        requestSessionId: String,
        requestId: String,
        answers: List<List<String>>,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            try {
                if (requestSessionId == sessionId && resolvedSessionContext() == null) { onResult(false); return@launch }
                if (eventReducer.pendingInteractions.value.none { it is PendingInteraction.Question && it.id == requestId && it.sessionId == requestSessionId }) { onResult(false); return@launch }
                val success = api.replyToQuestion(
                    conn = conn,
                    requestId = requestId,
                    answers = answers,
                    directory = requestDirectory(requestSessionId),
                    workspaceId = requestWorkspace(requestSessionId),
                    sessionId = requestSessionId,
                )
                if (success) {
                    // Optimistically remove the question card — SSE event may arrive late or not at all
                    eventReducer.removeQuestion(requestSessionId, requestId)
                }
                onResult(success)
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "Failed to reply to question $requestId: ${e.javaClass.simpleName}: ${e.message}", e)
                onResult(false)
            }
        }
    }

    /**
     * Reject a question request.
     */
    fun rejectQuestion(
        requestSessionId: String,
        requestId: String,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            try {
                if (requestSessionId == sessionId && resolvedSessionContext() == null) { onResult(false); return@launch }
                if (eventReducer.pendingInteractions.value.none { it is PendingInteraction.Question && it.id == requestId && it.sessionId == requestSessionId }) { onResult(false); return@launch }
                val success = api.rejectQuestion(
                    conn = conn,
                    requestId = requestId,
                    directory = requestDirectory(requestSessionId),
                    workspaceId = requestWorkspace(requestSessionId),
                    sessionId = requestSessionId,
                )
                if (success) {
                    // Optimistically remove the question card
                    eventReducer.removeQuestion(requestSessionId, requestId)
                }
                onResult(success)
            } catch (e: Exception) {
                e.rethrowCancellation()
                Log.e(TAG, "Failed to reject question $requestId: ${e.javaClass.simpleName}: ${e.message}", e)
                onResult(false)
            }
        }
    }

    private fun requestDirectory(requestSessionId: String): String? =
        eventReducer.sessions.value.firstOrNull { it.id == requestSessionId }
            ?.directory
            ?.takeIf { it.isNotBlank() }
            ?: sessionDirectory

    private fun requestWorkspace(requestSessionId: String): String? {
        val requestSession = eventReducer.sessions.value.firstOrNull { it.id == requestSessionId }
        return if (requestSession != null) requestSession.workspaceId else _sessionWorkspaceId.value.takeIf { requestSessionId == sessionId }
    }

    // ============ Slash Command Actions ============

    /** Compact (summarize) the current session. */
    fun compactSession(onResult: (Boolean) -> Unit) {
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            try {
                val model = currentModelSelection()
                if (model == null) {
                    Log.e(TAG, "Cannot compact: no model selected")
                    onResult(false)
                    return@launch
                }
                api.summarizeSession(conn, sessionId, model.providerId, model.modelId)
                if (BuildConfig.DEBUG) Log.d(TAG, "Compacted session $sessionId")
                onResult(true)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to compact session", e)
                onResult(false)
            }
        }
    }

    /**
     * Export the session as JSON directly to a file URI.
     * Streams API responses directly to the output stream to avoid OOM
     * on large sessions (messages can be 80+ MB).
     * Uses the application transfer queue and its single foreground notification.
     */
    fun exportSession(context: android.content.Context, uri: android.net.Uri) {
        val remote = globalTransfers.captureScope(serverId, conn) ?: return
        if (globalTransfers.exportSession(transferOwnerId, remote, uri, sessionId, context.getString(R.string.menu_export_session)) == null) {
            _error.value = appContext.getString(R.string.global_transfers_not_started)
        }
    }

    /** Undo the last user prompt and return it to the composer. */
    fun undoMessage(onResult: (Boolean) -> Unit) {
        val messageId = uiState.value.messages.lastOrNull { it.isRevertibleUserPrompt }?.message?.id
        if (messageId == null) onResult(false) else revertMessage(messageId, onResult = onResult)
    }

    /** Revert to a specific user prompt and return it to the composer. */
    fun revertMessage(messageId: String, onResult: (Boolean) -> Unit) {
        if (!isServerConnected() || eventReducer.v2Inbox.value[messageId]?.queuedUserDelivery(sessionId) != null) {
            onResult(false)
            return
        }
        // A staged revert can arrive over SSE before the REST call completes and hide this row.
        // Capture it now, using only this server/session's transcript.
        val target = uiState.value.messages.lastOrNull { it.message.id == messageId && it.message.sessionId == sessionId }
            ?: eventReducer.subagentEvidence.value[serverId]?.let { evidence ->
                scopedChatMessages(serverId, sessionId, evidence).firstOrNull { it.info.id == messageId }
                    ?.let { ChatMessage(it.info, it.parts) }
            }
        if (target?.isRevertibleUserPrompt != true) {
            onResult(false)
            return
        }
        val configuration = connectionStateRepository.configurationRevision(serverId)
        fun isCurrentProfile() = configuration == connectionStateRepository.configurationRevision(serverId)
        viewModelScope.launch {
            try {
                val draft = snapshotRevertedDraft(target, appContext.cacheDir)
                if (sessionDeleted || !isCurrentProfile() || !isServerConnected() ||
                    eventReducer.v2Inbox.value[messageId]?.queuedUserDelivery(sessionId) != null
                ) {
                    onResult(false)
                    return@launch
                }
                val revertedSession = api.revertSession(conn, sessionId, messageId)
                ensureActive()
                if (sessionDeleted || !isCurrentProfile()) {
                    onResult(false)
                    return@launch
                }
                check(revertedSession.id == sessionId) { "Revert returned a different session" }
                eventReducer.upsertSession(serverId, revertedSession)
                if (_pendingPrompts.value.any { it.sessionId == sessionId && it.messageId == messageId }) {
                    pendingPromptRepository.remove(serverId, messageId)
                }
                _pendingPrompts.value = _pendingPrompts.value.filterNot { it.messageId == messageId }
                if (BuildConfig.DEBUG) Log.d(TAG, "Reverted session $sessionId to message $messageId")
                restoreRevertedDraft(draft)
                onResult(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to revert to message $messageId", e)
                onResult(false)
            }
        }
    }

    private fun restoreRevertedDraft(payload: RevertedDraftPayload) {
        _draftText.value = payload.text
        _draftQuotes.value += payload.quotes
        _draftImageDetails.value = payload.imageDetails
        _draftAttachmentUris.value = payload.attachmentUris
        draftAttachmentSources = emptyMap()
        _confirmedFilePaths.value = emptySet()
        saveDraft()
        _revertedDraftEvent.tryEmit(payload)
    }

    /** Redo the last undone message. */
    fun redoMessage(onResult: (Boolean) -> Unit) {
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            try {
                eventReducer.upsertSession(serverId, api.unrevertSession(conn, sessionId))
                if (BuildConfig.DEBUG) Log.d(TAG, "Unreverted session $sessionId")
                onResult(true)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to unrevert session", e)
                onResult(false)
            }
        }
    }

    /** Rename the current session. */
    fun renameSession(title: String, onResult: (Boolean) -> Unit) {
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            try {
                api.updateSession(conn, sessionId, title)
                if (BuildConfig.DEBUG) Log.d(TAG, "Renamed session $sessionId to $title")
                onResult(true)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to rename session", e)
                onResult(false)
            }
        }
    }

    /** Execute a server-side command (e.g. /init, /review, MCP commands). */
    fun executeCommand(command: String, arguments: String = "", onResult: (Boolean) -> Unit) {
        if (isObsoleteSessionSharingCommand(command) || command.removePrefix("/").trim().equals("btw", ignoreCase = true)) {
            onResult(false)
            return
        }
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            try {
                val location = resolvedSessionContext() ?: run { onResult(false); return@launch }
                val normalizedCommand = command.removePrefix("/").trim()
                val effectiveDirectory = location.first
                // /init: when arguments are omitted, rely on x-opencode-directory only.
                // Passing an explicit path (absolute or ".") can lead to duplicated or
                // malformed path text in the generated init prompt.
                val effectiveArguments = if (
                    normalizedCommand.equals("init", ignoreCase = true) && arguments.isBlank()
                ) {
                    ""
                } else {
                    arguments
                }

                val ok = api.executeCommand(
                    conn = conn,
                    sessionId = sessionId,
                    command = normalizedCommand,
                    arguments = effectiveArguments,
                    directory = effectiveDirectory
                )
                if (BuildConfig.DEBUG) {
                    Log.d(
                        TAG,
                        "Executed command /$normalizedCommand in session $sessionId: $ok (directory=$effectiveDirectory, arguments=$effectiveArguments)"
                    )
                }
                onResult(ok)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to execute command", e)
                onResult(false)
            }
        }
    }

    /** Execute shell command in current session. */
    fun runShellCommand(command: String, onResult: (Boolean) -> Unit) {
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        if (!sessionPromptable) {
            onResult(false)
            return
        }
        val trimmed = command.trim()
        if (trimmed.isBlank()) {
            onResult(false)
            return
        }
        val agent = currentAgentSelection()
        val model = currentModelSelection(agent)
        viewModelScope.launch {
            try {
                val ok = api.runShellCommand(
                    conn = conn,
                    sessionId = sessionId,
                    command = trimmed,
                    agent = agent,
                    model = model,
                    directory = sessionDirectory
                )
                if (BuildConfig.DEBUG) Log.d(TAG, "Executed shell command in session $sessionId: $ok")
                onResult(ok)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to execute shell command", e)
                onResult(false)
            }
        }
    }

    fun openTerminalSession(onResult: (Boolean) -> Unit = {}) {
        terminal.open(onResult = onResult)
    }

    internal fun createTerminalTab(kind: TerminalKind? = null, onResult: (Boolean) -> Unit = {}) {
        terminal.open(newTab = true, kind = kind, onResult = onResult)
    }

    fun switchTerminalTab(tabId: String) {
        terminal.select(tabId)
    }

    fun recoverTerminalTab(tabId: String, onResult: (Boolean) -> Unit = {}) {
        if (!isServerConnected()) {
            onResult(false)
            return
        }
        terminal.recover(tabId, onResult)
    }

    fun setTerminalFontSize(fontSizeSp: Float) {
        terminal.setFont(fontSizeSp)
    }

    fun sendTerminalInput(input: String) {
        if (!isServerConnected()) return
        terminal.send(input)
    }

    fun sendTerminalTabInput(tabId: String, input: String) {
        if (isServerConnected()) terminal.sendTo(tabId, input)
    }

    fun clearTerminalBuffer() {
        terminal.clear()
    }

    fun resizeTerminal(cols: Int, rows: Int) {
        if (!isServerConnected()) return
        terminal.resize(cols, rows)
    }

    fun closeTerminalSession() {
        terminal.hide()
    }

    /** Create a new session and return it. */
    fun createNewSession(onResult: (Session?) -> Unit) {
        if (!isServerConnected()) {
            onResult(null)
            return
        }
        viewModelScope.launch {
            try {
                val context = resolvedSessionContext() ?: run { onResult(null); return@launch }
                val session = api.createSession(conn, directory = context.first, workspaceId = context.second)
                eventReducer.setSessions(serverId, listOf(session))
                if (BuildConfig.DEBUG) Log.d(TAG, "Created new session: ${session.id}")
                onResult(session)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create session", e)
                onResult(null)
            }
        }
    }

}
