package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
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
) {
    internal companion object {
        val NAMES = setOf("list_servers", "list_sessions", "search_sessions", "open_session")
    }

    internal suspend fun execute(name: String, args: JsonObject, defaultServerId: String): String {
        VoiceAssistantProtocol.validate(name, args)
        val savedServers = servers.servers.first()
        val serverId = args["server_id"]?.let {
            if (it == JsonNull) null else it.jsonPrimitive.content
        } ?: defaultServerId
        val found = savedServers.firstOrNull { it.id == serverId }
        val view = location.state.value.visibleSession
        return when (name) {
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
                val pinnedIds = settings.favoriteSessionIds(serverId).first()
                val status = sessions.sessionStatuses.value
                val attention = sessions.attentionKeys.value
                val filtered = voiceAppSessionSearch(sessions.sessions.value, serverId, query, filter,
                    status, attention, pinnedIds).take(limit)
                buildJsonObject {
                    put("status", "ok")
                    put("server_id", serverId)
                    put("source", "cached_sessions")
                    put("complete", false) // Snapshot is not an exhaustive remote database query.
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
            "open_session" -> {
                if (found == null) return failure("unknown_server")
                val sessionId = args.getValue("session_id").jsonPrimitive.content
                // A model-supplied ID cannot fabricate a route to an unknown session/server.
                val match = sessions.sessions.value.singleOrNull {
                    it.serverId == serverId && it.id == sessionId &&
                        it.parentId == null && !it.isArchived && !it.isVoiceReasoning
                } ?: return failure("unknown_session")
                when (navigation.open(serverId, match.id)) {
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
