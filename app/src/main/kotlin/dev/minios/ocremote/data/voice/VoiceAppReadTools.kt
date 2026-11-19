package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.MessagePage
import dev.minios.ocremote.data.api.BoundedSessionCatalogue
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Read-only, cross-session tools. Uses the same OpenCodeApi, authentication, message readers and
 * form adapters as the chat UI. This class does not admit prompts or approve permissions.
 */
@Singleton
class VoiceAppReadTools @Inject constructor(
    private val api: OpenCodeApi,
    private val servers: ServerRepository,
    private val events: ServerEventStore,
    private val connections: ServerConnectionStateRepository,
    private val approval: VoiceUserApproval = VoiceUserApproval(),
) {
    internal data class Scope(
        val serverId: String,
        val session: Session,
        val connection: ServerConnection,
        val revision: ServerConnectionSnapshot,
        val fromServer: Boolean = false,
    )

    /** Shared read-only server scope for full catalog and project discovery. */
    private data class ServerRead(val connection: ServerConnection, val revision: ServerConnectionSnapshot)

    private suspend fun activeServer(serverId: String): ServerRead? {
        val configured = servers.servers.first().singleOrNull { it.id == serverId } ?: return null
        val conn = ServerConnection.from(configured.url, configured.username, configured.password)
        val snapshot = connections.connectionSnapshot(serverId, conn)
        return if (snapshot.connected && snapshot.matchesConfiguration) ServerRead(conn, snapshot) else null
    }

    private suspend fun serverUnchanged(serverId: String, read: ServerRead): Boolean {
        val configured = servers.servers.first().singleOrNull { it.id == serverId } ?: return false
        return ServerConnection.from(configured.url, configured.username, configured.password) == read.connection &&
            connections.connectionSnapshot(serverId, read.connection) == read.revision
    }

    /** The server's actual root sessions, not the reducer's recently loaded subset. */
    internal suspend fun serverRootSessions(
        serverId: String, pageSize: Int = 50, cursor: String? = null,
    ): BoundedSessionCatalogue? {
        val read = activeServer(serverId) ?: return null
        val result = try {
            withTimeoutOrNull(15_000L) { api.voiceSessionPage(read.connection, pageSize, cursor) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        return result?.takeIf { serverUnchanged(serverId, read) }
    }

    /** Full list of server projects through the same authenticated API as Projects UI. */
    internal suspend fun serverProjects(serverId: String): List<Project>? {
        val read = activeServer(serverId) ?: return null
        val result = try {
            withTimeoutOrNull(15_000L) { api.listProjects(read.connection) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        return result?.takeIf { serverUnchanged(serverId, read) }
    }

    /** Verify an exact root session on the saved connected server even when not in UI cache. */
    internal suspend fun resolvedRootSession(serverId: String, sessionId: String): Scope? {
        if (!sessionId.startsWith("ses_") || sessionId.length > 256) return null
        val read = activeServer(serverId) ?: return null
        val session = try {
            withTimeoutOrNull(8_000L) { api.getSession(read.connection, sessionId) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        if (session == null || session.id != sessionId || session.parentId != null ||
            session.isArchived || session.isVoiceReasoning || session.directory.isBlank() ||
            !serverUnchanged(serverId, read)) return null
        return Scope(serverId, session.copy(serverId = serverId), read.connection, read.revision,
            fromServer = true)
    }

    internal suspend fun resolve(
        args: JsonObject, defaultServerId: String, defaultSessionId: String?,
    ): Scope? {
        val serverId = args["server_id"]?.takeUnless { it == JsonNull }
            ?.jsonPrimitive?.content ?: defaultServerId
        val requestedSessionId = args["session_id"]?.takeUnless { it == JsonNull }
            ?.jsonPrimitive?.content
        // Null is shorthand for the linked original session, never an implicit cross-server
        // target or the user's currently viewed chat.
        if (requestedSessionId == null && serverId != defaultServerId) return null
        val sessionId = requestedSessionId ?: defaultSessionId ?: return null
        val server = servers.servers.first().singleOrNull { it.id == serverId } ?: return null
        val connection = ServerConnection.from(server.url, server.username, server.password)
        val revision = connections.connectionSnapshot(serverId, connection)
        if (!revision.connected || !revision.matchesConfiguration) return null
        val session = events.sessions.value.singleOrNull {
            it.serverId == serverId && it.id == sessionId && it.parentId == null &&
                !it.isArchived && !it.isVoiceReasoning && it.directory.isNotBlank()
        }
        if (session != null) return Scope(serverId, session, connection, revision)
        // A named/exact remote session can be absent from the recently loaded UI cache.
        // Verify via the same authenticated GET; never infer a write target from its title.
        return resolvedRootSession(serverId, sessionId)
            ?.takeIf { it.connection == connection && it.revision == revision }
    }

    internal suspend fun current(scope: Scope): Boolean {
        val configured = servers.servers.first().singleOrNull { it.id == scope.serverId }
            ?: return false
        if (ServerConnection.from(configured.url, configured.username, configured.password) != scope.connection ||
            connections.connectionSnapshot(scope.serverId, scope.connection) != scope.revision)
            return false
        val cached = events.sessions.value.filter {
            it.serverId == scope.serverId && it.id == scope.session.id
        }
        if (cached.isNotEmpty()) return cached.size == 1 && cached.single().let {
            !it.isArchived && it.parentId == null && !it.isVoiceReasoning &&
                it.directory == scope.session.directory &&
                it.projectId == scope.session.projectId &&
                it.time.created == scope.session.time.created
        }
        if (!scope.fromServer) return false
        val remote = try {
            withTimeoutOrNull(5_000L) {
                api.getSession(scope.connection, scope.session.id, scope.session.directory)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null } ?: return false
        return remote.id == scope.session.id && remote.parentId == null &&
            !remote.isArchived && !remote.isVoiceReasoning &&
            remote.directory == scope.session.directory &&
            remote.projectId == scope.session.projectId &&
            remote.time.created == scope.session.time.created &&
            servers.servers.first().singleOrNull { it.id == scope.serverId }?.let {
                ServerConnection.from(it.url, it.username, it.password) == scope.connection
            } == true && connections.connectionSnapshot(scope.serverId, scope.connection) == scope.revision
    }

    /**
     * Official OpenCode's voice context follows the viewed session and its recent messages.
     * Read the same authenticated history endpoint as the chat screen. If the scope changes,
     * becomes disconnected or times out, return metadata only (never fabricated history).
     */
    internal suspend fun viewedContext(location: VoiceAppLocation): VoiceAppLocation {
        val viewed = location.visibleSession ?: location.lastViewedSession
            ?.takeIf { location.page == VoiceAppPage.VOICE } ?: return location
        val args = buildJsonObject {
            put("server_id", viewed.serverId)
            put("session_id", viewed.sessionId)
        }
        val scope = resolve(args, viewed.serverId, viewed.sessionId) ?: return location
        if (viewed.directory.isNotBlank() && scope.session.directory != viewed.directory)
            return location
        val page = try {
            withTimeoutOrNull(4_000L) {
                api.listMessagesPage(scope.connection, scope.session.id, 6,
                    directory = scope.session.directory)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return location
        } ?: return location
        if (!current(scope)) return location
        val key = scope.serverId + ":" + scope.session.id
        val status = when (events.sessionStatuses.value[key]) {
            dev.minios.ocremote.domain.model.SessionStatus.Busy -> "running"
            dev.minios.ocremote.domain.model.SessionStatus.Idle -> "idle"
            is dev.minios.ocremote.domain.model.SessionStatus.Retry -> "retry"
            else -> null
        }
        return location.copy(recentMessagesNewestFirst = voiceRecentMessages(page, scope.session.id),
            recentHistoryLoaded = true,
            viewedStatus = status,
            viewedNeedsInput = if (status != null) key in events.attentionKeys.value else null,
            isNewSession = page.messages.isEmpty() && page.nextCursor == null,
            managesSessions = true)
    }

    /** A call owns its own queue-read grants and one-shot mutation ledger. */
    internal fun queueLease(serverId: String, originalSessionId: String,
        viewed: () -> VoiceViewedSession?, currentCall: () -> Boolean) =
        VoiceQueueCallLease(OpenCodeInboxGateway(api), { sessionId ->
            resolve(buildJsonObject { put("server_id", serverId); put("session_id", sessionId) },
                serverId, originalSessionId)
        }, ::current, viewed, serverId, originalSessionId, currentCall)

    internal fun interactionActions(serverId: String, originalId: String,
        currentCall: () -> Boolean) = VoiceInteractionActions(
        OpenCodeVoiceInteractionGateway(api),
        { scope, id, operation, details ->
            approval.request(scope.serverId, scope.session.id, id, operation, details, currentCall)
        },
        { id ->
            resolve(buildJsonObject { put("server_id", serverId); put("session_id", id) },
                serverId, originalId)
        }, ::current, currentCall, serverId)

    internal fun sessionActions(serverId: String, originalId: String, currentCall: () -> Boolean) =
        VoiceSessionActions(OpenCodeVoiceSessionActionsGateway(api), { id ->
            resolve(buildJsonObject { put("server_id", serverId); put("session_id", id) },
                serverId, originalId)
        }, ::current, originalId, currentCall,
            running = { scope ->
                events.sessionStatuses.value[scope.serverId + ":" + scope.session.id] is
                    dev.minios.ocremote.domain.model.SessionStatus.Busy
            }, confirmInterrupt = { scope ->
                approval.request(scope.serverId, scope.session.id, scope.session.id,
                    "interrupt_session",
                    "Stop the running task in this OpenCode session? Existing changes will not be undone.",
                    currentCall)
            })

    internal suspend fun execute(
        name: String, args: JsonObject, defaultServerId: String, defaultSessionId: String?,
    ): String {
        require(name in setOf("read_session", "list_requests"))
        VoiceAssistantProtocol.validate(name, args)
        val scope = resolve(args, defaultServerId, defaultSessionId)
            ?: return error("unknown_or_disconnected_session")
        val response = try {
            withTimeoutOrNull(20_000L) {
                when (name) {
                    "read_session" -> {
                        val limit = args.getValue("limit").jsonPrimitive.int
                        val cursor = args["cursor"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
                        voiceReadSessionProjection(scope.serverId, scope.session.id,
                            api.listMessagesPage(scope.connection, scope.session.id, limit,
                                cursor, directory = scope.session.directory), limit)
                    }
                    "list_requests" -> {
                        val permissions = api.listPendingPermissions(scope.connection, scope.session.directory)
                            .filter { it.sessionId == scope.session.id }
                        val questions = api.listPendingQuestions(scope.connection, scope.session.directory)
                            .filter { it.sessionId == scope.session.id }
                        voiceRequestProjection(scope.serverId, scope.session.id, permissions, questions)
                    }
                    else -> throw IllegalStateException("Unreachable")
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // No speculative "no requests" or invented history on network/parse errors.
            return error("read_unavailable")
        } ?: return error("read_timeout")
        if (!current(scope)) return error("session_scope_changed")
        return response.toString().takeIf { it.length <= VoiceAssistantProtocol.MAX_RESULT }
            ?: error("read_capacity")
    }

    private fun error(reason: String) = buildJsonObject {
        put("status", "failed")
        put("reason", reason)
        put("instruction", "The read did not complete. Do not claim the session is idle or has no requests.")
    }.toString()
}

/** Passive previews contain no reasoning, attachments, tool input or tool stdout. */
internal fun voiceRecentMessages(page: MessagePage, sessionId: String): List<VoiceViewedMessage> {
    require(page.messages.size <= 6)
    return page.messages.asReversed().mapNotNull { message ->
        require(message.info.sessionId == sessionId &&
            message.parts.all { it.sessionId == sessionId && it.messageId == message.info.id })
        val role = message.info.role.takeIf { it == "user" || it == "assistant" } ?: return@mapNotNull null
        val text = message.parts.asSequence().filterIsInstance<Part.Text>()
            .filter { it.ignored != true }.take(3)
            .joinToString("\n") { it.text.take(1024) }
            .replace(Regex("""(?i)\bBearer\s+[^\s"<>]+"""), "Bearer [redacted]")
            .replace(Regex("""\bsk-[A-Za-z0-9_-]{8,}"""), "[redacted]")
            .take(384)
        val preview = text.ifBlank {
            message.parts.filterIsInstance<Part.Tool>().take(2)
                .joinToString(", ", prefix = "Tools: ") { it.tool.take(48) }
                .takeIf { it != "Tools: " }.orEmpty()
        }
        preview.takeIf { it.isNotBlank() }?.let { VoiceViewedMessage(role, it) }
    }
}

/** Projection excludes attachments, tool stdout, model hidden reasoning and large message payloads. */
internal fun voiceReadSessionProjection(
    serverId: String, sessionId: String, page: MessagePage, limit: Int,
): JsonObject = buildJsonObject {
    require(page.messages.size <= limit && limit in 1..8)
    require(page.messages.all { it.info.sessionId == sessionId &&
        it.parts.all { part -> part.sessionId == sessionId && part.messageId == it.info.id } })
    put("status", "ok")
    put("server_id", serverId)
    put("session_id", sessionId)
    put("order", "newest_first")
    put("historyIsPartial", true)
    put("nextCursor", page.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
    putJsonArray("messages") {
        page.messages.asReversed().forEach { message ->
            add(buildJsonObject {
                put("message_id", message.info.id)
                put("role", message.info.role)
                put("created", message.info.time.created)
                put("text", message.parts.filterIsInstance<Part.Text>()
                    .filter { it.ignored != true }
                    .joinToString("\n") { it.text }.take(2000))
                putJsonArray("tools") {
                    message.parts.filterIsInstance<Part.Tool>().take(12).forEach { part ->
                        add(part.tool.take(64))
                    }
                }
            })
        }
    }
}

/**
 * Request IDs and prompts are untrusted app data. Bounded summaries let the model ask the user
 * to open the existing permission/question controls; no reply or approval capability is added.
 */
internal fun voiceRequestProjection(
    serverId: String, sessionId: String,
    permissions: List<PermissionRequest>, questions: List<QuestionRequest>,
): JsonObject = buildJsonObject {
    require(permissions.size <= 32 && questions.size <= 32)
    require(permissions.all { it.sessionId == sessionId } && questions.all { it.sessionId == sessionId })
    put("status", "ok")
    put("server_id", serverId)
    put("session_id", sessionId)
    putJsonArray("permissions") {
        permissions.forEach { permission ->
            add(buildJsonObject {
                put("request_id", permission.id)
                put("permission", permission.permission.take(160))
                putJsonArray("patterns") {
                    permission.patterns.take(8).forEach { add(it.take(160)) }
                }
            })
        }
    }
    putJsonArray("questions") {
        questions.forEach { request ->
            add(buildJsonObject {
                put("form_id", request.id)
                put("requires_app_ui", request.requiresWebUi)
                putJsonArray("questions") {
                    request.questions.take(8).forEach { question ->
                        add(buildJsonObject {
                            put("header", question.header.take(160))
                            put("question", question.question.take(480))
                            put("multiple", question.multiple)
                            putJsonArray("options") {
                                question.options.take(12).forEach { option ->
                                    add(buildJsonObject {
                                        put("label", option.label.take(160))
                                        put("description", option.description.take(160))
                                    })
                                }
                            }
                        })
                    }
                }
            })
        }
    }
    put("instruction", "Answer only through the application's existing permission and question controls.")
}
