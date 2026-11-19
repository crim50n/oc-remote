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
) {
    internal companion object {
        val NAMES = setOf("connect_server", "disconnect_server", "reconnect_server",
            "local_runtime_status", "start_local_server", "stop_local_server", "restart_local_server",
            "reply_permission", "answer_question", "dismiss_question",
            "new_session_draft", "create_session", "list_models", "switch_model",
            "interrupt_session",
            "read_session", "list_requests",
            "list_queued", "steer_queued", "cancel_queued",
            "list_servers", "list_sessions", "search_sessions", "list_projects",
            "pin_session", "unpin_session", "open_session", "send_message", "wait_for_session",
            "send_call_log")
    }

    /** Resolve from saved app state, then use the existing audited V2 target selection. */
    internal suspend fun resolveCodingTarget(
        repository: V2VoiceDelegationRepository,
        serverId: String,
        sessionId: String,
        callServerId: String,
        originalSessionId: String,
    ): VoiceCodingTarget {
        // The coding grant currently covers only the explicitly selected server. Never infer
        // permission to mutate some other saved server from a model-supplied server ID.
        if (serverId != callServerId || sessionId == originalSessionId)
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
    internal suspend fun viewedContext(location: VoiceAppLocation) = reads.viewedContext(location)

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

    internal fun sessionActions(serverId: String, originalId: String, currentCall: () -> Boolean) =
        reads.sessionActions(serverId, originalId, currentCall)

    internal suspend fun execute(name: String, args: JsonObject, defaultServerId: String,
        scopedTasks: VoiceScopedTasks? = null, originalSessionId: String? = null,
        queueLease: VoiceQueueCallLease? = null, sessionActions: VoiceSessionActions? = null,
        interactions: VoiceInteractionActions? = null,
        global: VoiceGlobalActions? = null,
        callCurrent: () -> Boolean = { true }): String {
        VoiceAssistantProtocol.validate(name, args)
        val savedServers = servers.servers.first()
        val serverId = args["server_id"]?.let {
            if (it == JsonNull) null else it.jsonPrimitive.content
        } ?: defaultServerId
        val found = savedServers.firstOrNull { it.id == serverId }
        val view = location.state.value.visibleSession
        return when (name) {
            "send_call_log" -> (logAction ?: return failure("diagnostics_not_enabled")).share(callCurrent)
            "connect_server", "disconnect_server", "reconnect_server",
            "local_runtime_status", "start_local_server", "stop_local_server",
            "restart_local_server" -> (global ?: return failure("global_scope_not_available")).execute(name, args)
            "reply_permission", "answer_question", "dismiss_question" -> {
                (interactions ?: return failure("approval_tools_not_enabled")).execute(name, args)
            }
            "new_session_draft", "create_session", "list_models", "switch_model",
            "interrupt_session" -> {
                (sessionActions ?: return failure("session_actions_not_enabled")).execute(name, args)
            }
            "list_queued", "steer_queued", "cancel_queued" -> {
                val lease = queueLease ?: return failure("queue_tools_not_enabled")
                lease.execute(name, args)
            }
            "read_session", "list_requests" -> {
                val answer = reads.execute(name, args, defaultServerId, originalSessionId)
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
                            put("current", server.id == defaultServerId)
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
                val remote = reads.serverRootSessions(serverId, limit, cursor)
                // Do not substitute the first cached page for an unsupported/failed continuation.
                if (cursor != null && remote == null) return failure("session_page_unavailable_or_unsupported")
                val candidates = remote?.sessions?.map { it.copy(serverId = serverId) }
                    ?: sessions.sessions.value
                val matches = voiceAppSessionSearch(candidates, serverId, query, filter,
                    status, attention, pinnedIds)
                val filtered = matches.take(limit)
                buildJsonObject {
                    put("status", "ok")
                    put("server_id", serverId)
                    put("source", if (remote == null) "cached_sessions" else "server_sessions")
                    put("complete", remote?.complete == true)
                    put("truncated", remote?.complete != true || matches.size > limit)
                    put("next_cursor", remote?.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
                    if (remote == null) put("warning", "server_read_unavailable_using_cached_sessions")
                    putJsonArray("sessions") {
                        filtered.forEach { item ->
                            val key = serverId + ":" + item.id
                            add(buildJsonObject {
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
                            })
                        }
                    }
                }.toString()
            }
            "list_projects" -> {
                if (found == null) return failure("unknown_server")
                val remote = reads.serverProjects(serverId)
                val projects = voiceCachedProjects(sessions.sessions.value, serverId)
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
            "send_message" -> {
                if (scopedTasks == null) return failure("coding_not_enabled")
                if (found == null) return failure("unknown_server")
                val sessionId = args.getValue("session_id").jsonPrimitive.content
                // Explicit target; never fall back to whatever session happens to be visible.
                scopedTasks.send(serverId, sessionId, args.getValue("text").jsonPrimitive.content,
                    args.getValue("delivery").jsonPrimitive.content)
            }
            "wait_for_session" -> {
                if (scopedTasks == null) return failure("coding_not_enabled")
                scopedTasks.waitFor(args.getValue("task_id").jsonPrimitive.content,
                    serverId, args.getValue("session_id").jsonPrimitive.content,
                    args.getValue("timeout_ms").jsonPrimitive.long)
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
    }.toString()
}

/** Search is bounded to actual, root, non-archived sessions from the requested server only. */
internal fun voiceAppSessionSearch(
    sessions: List<Session>,
    serverId: String,
    query: String?,
    filter: String?,
    statuses: Map<String, SessionStatus>,
    attention: Set<String>,
    pinned: List<String>,
): List<Session> {
    val terms = query?.trim()?.lowercase()?.split(Regex("""\s+"""))?.filter(String::isNotBlank).orEmpty()
    return sessions.asSequence().filter { session ->
        session.serverId == serverId && session.parentId == null &&
            !session.isArchived && !session.isVoiceReasoning
    }.filter { session ->
        val text = listOf(session.title.orEmpty(), session.directory, session.id)
            .joinToString(" ").lowercase()
        terms.all { it in text }
    }.filter { session ->
        val key = serverId + ":" + session.id
        when (filter) {
            "running" -> statuses[key] == SessionStatus.Busy
            "needs_input" -> key in attention
            "pinned" -> session.id in pinned
            else -> true
        }
    }.sortedWith(compareByDescending<Session> { session ->
        if (query != null && session.title.orEmpty().equals(query, ignoreCase = true)) 2
        else if (query != null && session.title.orEmpty().startsWith(query, ignoreCase = true)) 1
        else 0
    }.thenByDescending { it.time.updated }).toList()
}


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
