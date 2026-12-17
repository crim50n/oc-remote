package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.FavoriteSessionSnapshot
import dev.minios.ocremote.data.api.ServerConnection
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import javax.inject.Inject
import javax.inject.Singleton

/** App tools use existing repositories, not a second HTTP client or synthetic server prompt. */
@Singleton
class VoiceAppTools @Inject constructor(
    private val servers: ServerRepository,
    private val sessions: ServerEventStore,
    private val settings: SettingsRepository,
    private val location: VoiceAppLocationHub,
    private val navigation: VoiceAppNavigation,
    private val reads: VoiceAppReadTools,
    private val globalFactory: VoiceGlobalActionsFactory? = null,
    private val logAction: VoiceCallLogAction? = null,
    private val screenshots: VoiceAppScreenshotHub? = null,
) {
    internal companion object {
        val NAMES = setOf("connect_server", "disconnect_server", "reconnect_server",
            "local_runtime_status", "start_local_server", "stop_local_server", "restart_local_server",
            "reply_permission", "answer_question", "dismiss_question",
            "new_session_draft", "create_session", "list_models", "switch_model",
            "interrupt_session",
            "read_session", "list_requests", "session_status",
            "list_queued", "steer_queued", "cancel_queued",
            "list_servers", "list_sessions", "search_sessions", "list_projects",
            "pin_session", "unpin_session", "open_session", "send_message", "wait_for_session",
            "send_call_log", "capture_app_screenshot")
    }

    /** Resolve from saved app state, then use the existing audited V2 target selection. */
    internal suspend fun resolveCodingTarget(
        repository: V2VoiceDelegationRepository,
        serverId: String,
        sessionId: String,
        grant: VoiceAssistantGrant,
    ): VoiceCodingTarget {
        // One captured grant and one shared registry cover original and other session prompts.
        if (!grant.allowsSession(serverId, sessionId))
            throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
        val server = servers.servers.first().singleOrNull { it.id == serverId }
            ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val cached = sessions.sessions.value.singleOrNull {
            it.serverId == serverId && it.id == sessionId &&
                it.parentId == null && !it.isArchived && !it.isVoiceReasoning &&
                it.directory.isNotBlank()
        }
        // Search can find root sessions not yet loaded by the reducer.
        // A fresh GET is mandatory before admitting coding work to an uncached target.
        val scoped = if (cached == null) reads.resolvedRootSession(serverId, sessionId) else null
        val session = cached ?: scoped?.session
            ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val connection = ServerConnection.from(server.url, server.username, server.password)
        if (scoped != null && scoped.connection != connection)
            throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
        return repository.select(serverId, connection, session.directory, sessionId)
    }

    /** Metadata-only fallback when no verified history exists; no separate HTTP transport. */
    internal suspend fun viewedContext(location: VoiceAppLocation, grant: VoiceAssistantGrant? = null) =
        reads.viewedContext(if (grant == null) location else scopedVoiceAppLocation(location, grant))

    internal suspend fun soleConnectedServer(grant: VoiceAssistantGrant) = reads.soleConnectedServer(grant)

    /** Only phone-hosted independent assistant sources may obtain app-global controls. */
    internal fun globalActions(currentCall: () -> Boolean) =
        globalFactory?.open(currentCall)

    /** A new voice call gets its own scoped, one-shot inbox mutation ledger. */
    internal fun queueLease(serverId: String, originalSessionId: String,
        currentCall: () -> Boolean) =
        reads.queueLease(serverId, originalSessionId,
            { location.state.value.visibleSession }, currentCall)

    internal fun interactionActions(serverId: String, originalId: String, currentCall: () -> Boolean) =
        reads.interactionActions(serverId, originalId, currentCall)

    internal fun sessionActions(serverId: String, originalId: String?, currentCall: () -> Boolean,
        grant: VoiceAssistantGrant, submitCreated: suspend (String, String, String) -> String?) =
        reads.sessionActions(serverId, originalId, currentCall, grant, navigation, submitCreated)

    internal suspend fun execute(name: String, args: JsonObject, defaultServerId: String?,
        scopedTasks: VoiceScopedTasks? = null, originalSessionId: String? = null,
        queueLease: VoiceQueueCallLease? = null, sessionActions: VoiceSessionActions? = null,
        interactions: VoiceInteractionActions? = null,
        global: VoiceGlobalActions? = null,
        callCurrent: () -> Boolean = { true },
        grant: VoiceAssistantGrant = defaultServerId?.let {
            VoiceAssistantGrant(VoiceAssistantScope.SERVER, it)
        } ?: VoiceAssistantGrant(VoiceAssistantScope.APPLICATION),
        viewedReadTarget: VoiceViewedSession? = null,
    ): String {
        VoiceAssistantProtocol.validate(name, args)
        if (!callCurrent()) return failure("call_closed")
        val savedServers = servers.servers.first().filter { grant.allowsServer(it.id) }
        val requestedServer = args["server_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        val selectedServer = requestedServer ?: grant.serverId ?: defaultServerId
        val globalNames = setOf("connect_server", "disconnect_server", "reconnect_server",
            "local_runtime_status", "start_local_server", "stop_local_server", "restart_local_server")
        if (name in globalNames && !grant.allowsApplicationActions) return failure("scope_denied")
        if (selectedServer != null && !grant.allowsServer(selectedServer)) return failure("scope_denied")
        if (name in setOf("new_session_draft", "create_session") && !grant.allowsSessionCreation)
            return failure("scope_denied")
        val serverless = name == "list_servers" || name == "send_call_log" || name in globalNames
        if (!serverless && selectedServer == null) return failure("explicit_server_required")
        // Only genuinely serverless tools can reach the empty sentinel; session routes reject above.
        val serverId = selectedServer.orEmpty()
        val found = savedServers.firstOrNull { it.id == serverId }
        val view = location.state.value.visibleSession?.takeIf {
            grant.allowsSession(it.serverId, it.sessionId)
        }
        val scopeSession = grant.sessionId ?: originalSessionId.takeIf { serverId == defaultServerId }
        val sessionTools = setOf("read_session", "list_requests", "session_status", "list_models", "switch_model",
            "interrupt_session", "list_queued", "steer_queued", "cancel_queued", "pin_session",
            "unpin_session", "open_session", "send_message", "wait_for_session", "reply_permission",
            "answer_question", "dismiss_question", "capture_app_screenshot")
        val requestedSession = args["session_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        val projectCatalogue = name == "list_models" && requestedSession == null &&
            args["directory"]?.takeUnless { it == JsonNull } != null
        if (projectCatalogue && grant.scope == VoiceAssistantScope.SESSION) return failure("scope_denied")
        val selectedSession = requestedSession ?: when {
            projectCatalogue -> null
            name in setOf("list_queued", "steer_queued", "cancel_queued") ->
                view?.takeIf { it.serverId == serverId }?.sessionId ?: scopeSession
            name in setOf("read_session", "list_requests", "session_status") ->
                viewedReadTarget?.takeIf { it.serverId == serverId }?.sessionId ?: scopeSession
            else -> scopeSession
        }
        if (name in sessionTools && selectedSession != null &&
            !grant.allowsSession(serverId, selectedSession)) return failure("scope_denied")
        if (name in sessionTools && name != "list_models" && selectedSession == null)
            return failure("explicit_session_required")
        // Freeze nullable shorthand once before dispatch so navigation cannot change the target.
        val routed = if (name in sessionTools && "session_id" in args && selectedSession != null)
            JsonObject(args + ("session_id" to JsonPrimitive(selectedSession))) else args
        return when (name) {
            "send_call_log" -> (logAction ?: return failure("diagnostics_not_enabled")).share(callCurrent)
            "connect_server", "disconnect_server", "reconnect_server",
            "local_runtime_status", "start_local_server", "stop_local_server",
            "restart_local_server" -> (global ?: return failure("global_scope_not_available")).execute(name, routed)
            "reply_permission", "answer_question", "dismiss_question" -> {
                (interactions ?: return failure("approval_tools_not_enabled")).execute(name, routed)
            }
            "new_session_draft", "create_session", "list_models", "switch_model",
            "interrupt_session" -> {
                (sessionActions ?: return failure("session_actions_not_enabled")).execute(name, routed)
            }
            "list_queued", "steer_queued", "cancel_queued" -> {
                val lease = queueLease ?: return failure("queue_tools_not_enabled")
                lease.execute(name, routed)
            }
            "read_session", "list_requests", "session_status" -> {
                val answer = reads.execute(name, routed, serverId, scopeSession)
                if (name == "list_requests") interactions?.observeListRequests(answer)
                answer
            }
            "list_servers" -> buildJsonObject {
                put("status", "ok")
                putJsonArray("servers") {
                    savedServers.take(100).forEach { server ->
                        add(buildJsonObject {
                            put("server_id", server.id)
                            // The fallback displayName can contain the connection URL.
                            // Never expose URL userinfo, query strings or tokens to the model.
                            put("name", (server.name?.takeIf { it.isNotBlank() } ?: server.host).take(160))
                            put("current", server.id == selectedServer)
                        })
                    }
                }
                put("truncated", savedServers.size > 100)
            }.toString()
            "list_sessions", "search_sessions" -> {
                if (found == null) return failure("unknown_server")
                val limit = args.getValue("limit").jsonPrimitive.int
                val query = if (name == "search_sessions") args.getValue("query").jsonPrimitive.content else null
                val filter = if (name == "list_sessions") args["filter"]?.takeUnless { it == JsonNull }
                    ?.jsonPrimitive?.content else null
                val cursor = args["cursor"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
                val pinnedIds = settings.favoriteSessionIds(serverId).first()
                val status = sessions.sessionStatuses.value
                val attention = sessions.attentionKeys.value
                val remote = if (grant.scope == VoiceAssistantScope.SESSION) null
                    else reads.serverRootSessions(serverId, limit, cursor)
                val scoped = if (grant.scope == VoiceAssistantScope.SESSION)
                    reads.resolvedRootSession(serverId, requireNotNull(grant.sessionId))?.session else null
                // Do not substitute the first cached page for an unsupported/failed continuation.
                if (cursor != null && remote == null && grant.scope != VoiceAssistantScope.SESSION) return failure("session_page_unavailable_or_unsupported")
                val candidates = (if (scoped != null) listOf(scoped.copy(serverId = serverId))
                    else remote?.sessions?.map { it.copy(serverId = serverId) }
                        ?: sessions.sessions.value).filter {
                        it.serverId == serverId && grant.allowsSession(serverId, it.id)
                    }
                val markers = settings.sessionReadMarkers(serverId).first()
                val unread = candidates.associate { serverId + ":" + it.id to voiceSessionUnread(it, markers[it.id]) }
                val matches = voiceAppSessionSearch(candidates, serverId, query, filter,
                    status, attention, pinnedIds, unread)
                val filtered = matches.take(limit)
                buildJsonObject {
                    put("status", "ok")
                    put("server_id", serverId)
                    put("source", if (scoped != null) "scope_session" else if (remote == null) "cached_sessions" else "server_sessions")
                    put("complete", scoped != null || remote?.complete == true)
                    put("truncated", scoped == null && remote?.complete != true || matches.size > limit)
                    put("next_cursor", remote?.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
                    if (remote == null && scoped == null) put("warning", "server_read_unavailable_using_cached_sessions")
                    putJsonArray("sessions") {
                        filtered.forEach { item ->
                            val key = serverId + ":" + item.id
                            add(buildJsonObject {
                                put("server_id", serverId)
                                put("session_id", item.id)
                                put("title", item.title?.take(200)?.let(::JsonPrimitive) ?: JsonNull)
                                put("project", item.directory.take(350))
                                put("working", when (status[key]) {
                                    SessionStatus.Busy -> JsonPrimitive(true)
                                    SessionStatus.Idle -> JsonPrimitive(false)
                                    else -> JsonNull
                                })
                                put("needs_input", if (key in attention) JsonPrimitive(true) else JsonNull)
                                put("on_screen", view?.serverId == serverId && view.sessionId == item.id)
                                put("pinned", item.id in pinnedIds)
                                put("pinned_order", pinnedIds.indexOf(item.id).takeIf { it >= 0 }?.let(::JsonPrimitive) ?: JsonNull)
                                put("unread", unread[key]?.let(::JsonPrimitive) ?: JsonNull)
                            })
                        }
                    }
                }.toString()
            }
            "list_projects" -> {
                if (found == null) return failure("unknown_server")
                val remote = if (grant.scope == VoiceAssistantScope.SESSION) null else reads.serverProjects(serverId)
                val projects = voiceCachedProjects(sessions.sessions.value.filter {
                    grant.allowsSession(it.serverId.orEmpty(), it.id)
                }, serverId)
                val cachedCounts = projects.associate { it.directory to it.sessionCount }
                val available = remote?.filter { !it.isArchived }
                buildJsonObject {
                    put("status", "ok")
                    put("server_id", serverId)
                    put("source", if (remote == null) "cached_sessions" else "server_projects")
                    put("complete", available != null && available.size <= 50)
                    put("truncated", if (available == null) projects.size > 50 else available.size > 50)
                    if (remote == null) put("warning", "server_read_unavailable_using_cached_projects")
                    putJsonArray("projects") {
                        if (available != null) {
                            available.take(50).forEach { project ->
                                val directory = (project.directory ?: project.worktree).take(512)
                                add(buildJsonObject {
                                    put("project_id", project.id)
                                    put("directory", directory)
                                    put("name", project.displayName.take(120))
                                    put("known_sessions", cachedCounts[directory] ?: 0)
                                })
                            }
                        } else projects.take(50).forEach { project ->
                            add(buildJsonObject {
                                put("project_id", project.id?.let(::JsonPrimitive) ?: JsonNull)
                                put("directory", project.directory.take(512))
                                put("name", project.directory.trimEnd('/').substringAfterLast('/').take(120))
                                put("known_sessions", project.sessionCount)
                            })
                        }
                    }
                }.toString()
            }
            "pin_session", "unpin_session" -> {
                // The official pin tools are scoped to the current call's server.
                if (found == null) return failure("unknown_server")
                val sessionId = args.getValue("session_id").jsonPrimitive.content
                val isPin = name == "pin_session"
                val pinned = settings.favoriteSessionIds(serverId).first()
                val target = sessions.sessions.value.singleOrNull {
                    it.serverId == serverId && it.id == sessionId &&
                        it.parentId == null && !it.isArchived && !it.isVoiceReasoning
                }
                val verified = if (target == null) reads.resolvedRootSession(serverId, sessionId)?.session else null
                if (isPin && target == null && verified == null) return failure("unknown_session")
                if (!isPin && target == null && verified == null && sessionId !in pinned)
                    return failure("unknown_session")
                if (!callCurrent()) return failure("call_closed")
                if (isPin && sessionId !in pinned)
                    settings.setSessionFavorite(serverId, sessionId, favorite = true,
                        snapshot = (target ?: verified)?.let(FavoriteSessionSnapshot::from))
                else if (!isPin && sessionId in pinned)
                    settings.setSessionFavorite(serverId, sessionId, favorite = false)
                buildJsonObject {
                    put("status", "ok")
                    put("server_id", serverId)
                    put("session_id", sessionId)
                    put("pinned", isPin)
                }.toString()
            }
            "capture_app_screenshot" -> {
                val tasks = scopedTasks ?: return failure("coding_not_enabled")
                val capture = screenshots ?: return failure("screenshots_not_enabled")
                val destination = requireNotNull(selectedSession)
                val verified = reads.resolvedRootSession(serverId, destination) ?: return failure("unknown_session")
                if (!callCurrent()) return failure("call_closed")
                val label = (verified.session.title?.takeIf { it.isNotBlank() } ?: destination).take(160)
                val feedback = args.getValue("feedback").jsonPrimitive.content
                when (val result = capture.capture(serverId, destination, label, feedback, callCurrent)) {
                    is VoiceScreenshotResult.Failed -> failure(result.reason)
                    is VoiceScreenshotResult.Ready -> tasks.send(serverId, destination, feedback,
                        args.getValue("delivery").jsonPrimitive.content, listOf(result.part))
                }
            }
            "send_message" -> {
                if (scopedTasks == null) return failure("coding_not_enabled")
                if (found == null) return failure("unknown_server")
                val sessionId = args.getValue("session_id").jsonPrimitive.content
                // Explicit target; never fall back to whatever session happens to be visible.
                scopedTasks.sendAndObserveAdmission(serverId, sessionId, args.getValue("text").jsonPrimitive.content,
                    args.getValue("delivery").jsonPrimitive.content)
            }
            "wait_for_session" -> {
                val taskId = args["task_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
                if (taskId == null) reads.waitForSession(routed, serverId, scopeSession, callCurrent)
                else {
                    if (scopedTasks == null) return failure("coding_not_enabled")
                    scopedTasks.waitFor(taskId, serverId, args.getValue("session_id").jsonPrimitive.content,
                        args.getValue("timeout_ms").jsonPrimitive.long)
                }
            }
            "open_session" -> {
                if (found == null) return failure("unknown_server")
                val sessionId = args.getValue("session_id").jsonPrimitive.content
                // A model-supplied ID cannot fabricate a route to an unknown session/server.
                val cached = sessions.sessions.value.singleOrNull {
                    it.serverId == serverId && it.id == sessionId &&
                        it.parentId == null && !it.isArchived && !it.isVoiceReasoning
                }
                val verified = if (cached == null) reads.resolvedRootSession(serverId, sessionId) else null
                val match = cached ?: verified?.session ?: return failure("unknown_session")
                if (!callCurrent() || !voiceAdmissionCurrent()()) return failure("new_input_before_admission")
                when (navigation.open(serverId, match.id, verifiedRemoteRoot = verified != null)) {
                    true -> buildJsonObject {
                        put("status", "ok"); put("action", "open_session")
                        put("server_id", serverId); put("session_id", match.id)
                        put("opened", true)
                    }.toString()
                    false -> failure("navigation_rejected")
                    null -> buildJsonObject {
                        put("status", "unconfirmed")
                        put("reason", "navigation_not_acknowledged")
                        put("instruction", "Do not claim the session opened or retry automatically.")
                    }.toString()
                }
            }
            else -> failure("unsupported_tool")
        }
    }

    private fun failure(reason: String) = buildJsonObject {
        put("status", "failed")
        put("reason", reason)
        when (reason) {
            "explicit_server_required" -> put("instruction", "Use list_servers to find an exact server_id.")
            "explicit_session_required" -> put("instruction", "Use list_sessions or search_sessions to find an exact session_id.")
        }
    }.toString()
}

/** Search is bounded to actual, root, non-archived sessions from the requested server only. */



/** Loaded sessions are a partial local cache, never a complete remote project listing. */
internal data class VoiceCachedProject(
    val id: String?,
    val directory: String,
    val sessionCount: Int,
    val lastUpdated: Long,
)

internal fun voiceCachedProjects(all: List<Session>, serverId: String): List<VoiceCachedProject> =
    all.asSequence().filter {
        it.serverId == serverId && it.parentId == null && !it.isArchived &&
            !it.isVoiceReasoning && it.directory.isNotBlank()
    }.groupBy {
        it.projectId.takeIf(String::isNotBlank) ?: "directory:" + it.directory
    }.values.map { group ->
        val recent = group.maxBy { it.time.updated }
        VoiceCachedProject(
            recent.projectId.takeIf(String::isNotBlank),
            recent.directory,
            group.size,
            recent.time.updated,
        )
    }.sortedByDescending { it.lastUpdated }
