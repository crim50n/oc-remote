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
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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

    /** A global call can default inventory reads only when there is one connected saved server. */
    internal suspend fun soleConnectedServer(grant: VoiceAssistantGrant): String? =
        servers.servers.first().filter { server ->
            grant.allowsServer(server.id) && connections.connectionSnapshot(
                server.id, ServerConnection.from(server.url, server.username, server.password),
            ).let { it.connected && it.matchesConfiguration }
        }.singleOrNull()?.id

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

    /** A creation/reasoning directory must be a real project or the explicitly selected session location. */
    internal suspend fun projectLocation(
        serverId: String, directory: String?, originalId: String? = null,
    ): VoiceSessionDraftLocation? {
        val read = activeServer(serverId) ?: return null
        val original = originalId?.let { id ->
            resolve(buildJsonObject { put("server_id", serverId); put("session_id", id) }, serverId, id)
        }
        val selected = directory ?: original?.session?.directory ?: return null
        if (selected.isBlank() || selected.length > 4096 || selected.any(Char::isISOControl)) return null
        if (original != null && original.connection == read.connection && original.revision == read.revision &&
            original.session.directory == selected && current(original)) {
            return VoiceSessionDraftLocation(serverId, read.connection, read.revision, selected,
                original.session.projectId.takeIf { it.isNotBlank() }, original.session.workspaceId)
        }
        val projects = try { withTimeoutOrNull(10_000L) { api.listProjects(read.connection) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null } ?: return null
        val project = projects.singleOrNull { project ->
            !project.isArchived && selected in
                (listOf(project.worktree, project.path) + listOfNotNull(project.directory) + project.sandboxes)
        } ?: return null
        if (!serverUnchanged(serverId, read)) return null
        return VoiceSessionDraftLocation(serverId, read.connection, read.revision, selected,
            project.id.takeIf { it.isNotBlank() })
    }

    internal suspend fun projectLocationCurrent(location: VoiceSessionDraftLocation, originalId: String? = null): Boolean =
        projectLocation(location.serverId, location.directory, originalId) == location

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

    internal fun sessionActions(
        serverId: String,
        originalId: String?,
        currentCall: () -> Boolean,
        grant: VoiceAssistantGrant = VoiceAssistantGrant(VoiceAssistantScope.SERVER, serverId),
        navigation: VoiceAppNavigation? = null,
        submitCreated: suspend (String, String, String) -> String? = { _, _, _ -> null },
    ): VoiceSessionActions {
        val visibleDrafts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        lateinit var actions: VoiceSessionActions
        actions = VoiceSessionActions(OpenCodeVoiceSessionActionsGateway(api), { id ->
            if (!grant.allowsSession(serverId, id)) null else
                resolve(buildJsonObject { put("server_id", serverId); put("session_id", id) }, serverId, originalId)
        }, { scope -> grant.allowsSession(scope.serverId, scope.session.id) && current(scope) },
            originalId, currentCall,
            running = { scope ->
                events.sessionStatuses.value[scope.serverId + ":" + scope.session.id] is SessionStatus.Busy
            },
            resolveDraft = { requestedServer, directory ->
                val selectedServer = requestedServer ?: serverId
                if (!grant.allowsSessionCreation || !grant.allowsServer(selectedServer)) null else
                    projectLocation(selectedServer, directory, originalId.takeIf { selectedServer == serverId })
            },
            draftCurrent = { location ->
                currentCall() && grant.allowsSessionCreation && grant.allowsServer(location.serverId) &&
                    projectLocationCurrent(location, originalId.takeIf { location.serverId == serverId })
            },
            showDraft = { id, location, title ->
                visibleDrafts += id
                navigation?.showDraft(id, location.serverId, location.directory, title, currentCall,
                    dismissed = { actions.cancelDraft(id) }) { changedTitle, text ->
                    actions.submitNativeDraft(id, changedTitle, text)
                    actions.createdDraft(id)
                } == true
            },
            openSession = { location, session ->
                // The verified create response supplies the real project context for the existing Chat route.
                events.forServer(location.serverId).upsertSession(location.serverId, session)
                navigation?.open(location.serverId, session.id, verifiedRemoteRoot = true) == true
            },
            submitCreated = { location, session, text ->
                if (!currentCall() || !grant.allowsSession(location.serverId, session.id)) null
                else submitCreated(location.serverId, session.id, text)
            },
            activeTask = { scope ->
                val observed = api.getSession(scope.connection, scope.session.id, scope.session.directory)
                val same = observed.id == scope.session.id && observed.directory == scope.session.directory &&
                    observed.projectId == scope.session.projectId && observed.time.created == scope.session.time.created &&
                    observed.parentId == null && !observed.isArchived && !observed.isVoiceReasoning
                val busy = observed.time.busy
                if (same && busy != null && busy > (observed.time.idle ?: -1L) && current(scope))
                    "busy:" + busy else null
            },
            discardDraft = { id -> visibleDrafts.remove(id); navigation?.dismissDraft(id, notifyOwner = false) },
            onClosed = { visibleDrafts.forEach { navigation?.dismissDraft(it) }; visibleDrafts.clear() },
            boundServerId = serverId,
            retainCreatedMessage = { location, session, text, recovery ->
                navigation?.retainCreatedMessage(location.serverId, session.id, text, recovery) == true
            })
        return actions
    }

    /**
     * Observe an existing session without owning or submitting its work. A null task_id uses
     * this path; exact admitted voice-task receipts remain in VoiceScopedTasks.
     */
    internal suspend fun waitForSession(
        args: JsonObject, defaultServerId: String, defaultSessionId: String?,
        callCurrent: () -> Boolean = { true },
    ): String {
        VoiceAssistantProtocol.validate("wait_for_session", args)
        require(args["task_id"] == null || args["task_id"] == JsonNull)
        val timeout = args["timeout_ms"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.long ?: 90_000L
        require(timeout in 0..90_000)
        if (!callCurrent()) return error("call_closed")
        val started = System.nanoTime()
        // Zero requests one fresh bounded snapshot; it does not skip the read or start polling.
        val scope = withTimeoutOrNull(if (timeout == 0L) 10_000L else minOf(timeout, 10_000L)) {
            resolve(args, defaultServerId, defaultSessionId)
        } ?: return error("unknown_or_disconnected_session")
        if (!callCurrent()) return error("call_closed")
        val remaining = if (timeout == 0L) 0L else
            (timeout - (System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1)
        return voiceObserveSession(scope.serverId, scope.session.id, remaining,
            read = { sessionObservation(scope) },
            current = { callCurrent() && current(scope) }).toString()
    }

    private suspend fun sessionObservation(scope: Scope, includeReply: Boolean = true): VoiceSessionWaitSnapshot {
        val session = api.getSession(scope.connection, scope.session.id, scope.session.directory)
        require(session.id == scope.session.id && session.parentId == null && !session.isArchived &&
            !session.isVoiceReasoning && session.directory == scope.session.directory &&
            session.projectId == scope.session.projectId && session.time.created == scope.session.time.created)
        val statuses = api.listSessionStatuses(scope.connection, scope.session.directory)
        // Both status APIs enumerate active sessions. A just-finished status read may race the
        // earlier session GET; a newer busy timestamp conservatively waits for the next sample.
        val status = statuses[session.id] ?: if ((session.time.busy ?: 0L) > (session.time.idle ?: 0L))
            SessionStatus.Busy else SessionStatus.Idle
        val permissions = api.listPendingPermissions(scope.connection, scope.session.directory)
            .count { it.sessionId == session.id }
        val questions = api.listPendingQuestions(scope.connection, scope.session.directory)
            .count { it.sessionId == session.id }
        val reply = if (includeReply && status == SessionStatus.Idle && permissions == 0 && questions == 0) {
            val page = api.listMessagesPage(scope.connection, session.id, 8,
                directory = scope.session.directory)
            require(page.messages.size <= 8 && page.messages.all { message ->
                message.info.sessionId == session.id &&
                    message.parts.all { it.sessionId == session.id && it.messageId == message.info.id }
            })
            page.messages.asReversed().firstOrNull { it.info is Message.Assistant }
                ?.takeIf { it.info.time.completed != null }
        } else null
        return VoiceSessionWaitSnapshot(status, permissions, questions, reply)
    }

    internal suspend fun execute(
        name: String, args: JsonObject, defaultServerId: String, defaultSessionId: String?,
    ): String {
        require(name in setOf("read_session", "list_requests", "session_status"))
        VoiceAssistantProtocol.validate(name, args)
        val scope = resolve(args, defaultServerId, defaultSessionId)
            ?: return error("unknown_or_disconnected_session")
        val response = try {
            withTimeoutOrNull(20_000L) {
                when (name) {
                    "session_status" -> {
                        val state = sessionObservation(scope, includeReply = false)
                        buildJsonObject {
                            put("status", "ok")
                            put("server_id", scope.serverId)
                            put("session_id", scope.session.id)
                            put("work_status", when (state.status) {
                                SessionStatus.Busy -> "running"
                                SessionStatus.Idle -> "idle"
                                is SessionStatus.Retry -> "retry"
                            })
                            put("pending_permissions", state.permissions)
                            put("pending_questions", state.questions)
                        }
                    }
                    "read_session" -> {
                        val messageId = args["message_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
                        val offset = args["offset"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.int ?: 0
                        val cursor = args["cursor"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
                        if (messageId != null) {
                            require(cursor == null)
                            voiceReadMessageProjection(scope.serverId, scope.session.id, messageId,
                                api.getMessage(scope.connection, scope.session.id, messageId), offset)
                        } else {
                            require(offset == 0)
                            val limit = args.getValue("limit").jsonPrimitive.int
                            voiceReadSessionProjection(scope.serverId, scope.session.id,
                                api.listMessagesPage(scope.connection, scope.session.id, limit,
                                    cursor, directory = scope.session.directory), limit)
                        }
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
            add(voiceReadMessageEntry(sessionId, message, 0, 2000))
        }
    }
}

/**
 * Character paging is separate from the history cursor. Every returned next_offset addresses
 * the same verified message; ignored parts, tool output and hidden reasoning never enter text.
 */
internal fun voiceReadMessageProjection(
    serverId: String, sessionId: String, messageId: String, message: MessageWithParts, offset: Int,
): JsonObject {
    require(message.info.id == messageId)
    return buildJsonObject {
        put("status", "ok")
        put("read_kind", "message")
        put("server_id", serverId)
        put("session_id", sessionId)
        put("historyIsPartial", true)
        put("nextCursor", JsonNull)
        putJsonArray("messages") { add(voiceReadMessageEntry(sessionId, message, offset, 6000)) }
    }
}

private fun voiceReadMessageEntry(
    sessionId: String, message: MessageWithParts, offset: Int, maxCharacters: Int,
): JsonObject {
    require(message.info.sessionId == sessionId &&
        message.parts.all { it.sessionId == sessionId && it.messageId == message.info.id })
    require(message.info.id.length in 1..256 && message.info.id.none(Char::isISOControl))
    val text = message.parts.asSequence().filterIsInstance<Part.Text>()
        .filter { it.ignored != true }.joinToString("\n") { it.text }
    require(offset in 0..text.length)
    require(offset == 0 || offset == text.length ||
        !(text[offset].isLowSurrogate() && text[offset - 1].isHighSurrogate()))
    // Bound both characters and serialized JSON size. A control-heavy message must not make
    // an otherwise valid page exceed the tool result budget. Never split a surrogate pair.
    var end = offset
    var encoded = 0
    val encodedBudget = maxCharacters * 2
    while (end < text.length) {
        val count = if (text[end].isHighSurrogate() && end + 1 < text.length &&
            text[end + 1].isLowSurrogate()) 2 else 1
        val cost = if (count == 2) 2 else when (text[end]) {
            '"', '\\' -> 2
            in '\u0000'..'\u001f' -> 6
            else -> 1
        }
        if (end - offset + count > maxCharacters || encoded + cost > encodedBudget) break
        end += count
        encoded += cost
    }
    return buildJsonObject {
        put("message_id", message.info.id)
        put("role", message.info.role)
        put("created", message.info.time.created)
        put("text", text.substring(offset, end))
        put("offset", offset)
        put("total_characters", text.length)
        put("truncated", end < text.length)
        put("next_offset", if (end < text.length) JsonPrimitive(end) else JsonNull)
        putJsonArray("tools") {
            message.parts.filterIsInstance<Part.Tool>().take(12).forEach { part ->
                add(part.tool.take(64).filterNot(Char::isISOControl))
            }
        }
    }
}

internal data class VoiceSessionWaitSnapshot(
    val status: SessionStatus,
    val permissions: Int = 0,
    val questions: Int = 0,
    val latestReply: MessageWithParts? = null,
) {
    init { require(permissions >= 0 && questions >= 0) }
}

private class VoiceObservationScopeChanged : Exception()

/** A bounded read-only observation, never a receipt for a task admitted by this voice call. */
internal suspend fun voiceObserveSession(
    serverId: String, sessionId: String, timeoutMs: Long,
    read: suspend () -> VoiceSessionWaitSnapshot,
    current: suspend () -> Boolean,
): JsonObject {
    require(timeoutMs in 0..90_000)
    var last: VoiceSessionWaitSnapshot? = null
    fun failure(reason: String) = buildJsonObject {
        put("status", "failed")
        put("observation", "session")
        put("server_id", serverId)
        put("session_id", sessionId)
        put("reason", reason)
        put("instruction", "No task was sent, cancelled or confirmed complete.")
    }
    val finished = try {
        withTimeoutOrNull(if (timeoutMs == 0L) 10_000L else timeoutMs) {
            do {
                if (!current()) throw VoiceObservationScopeChanged()
                val next = read()
                next.latestReply?.let { reply ->
                    require(reply.info is Message.Assistant)
                    voiceReadMessageEntry(sessionId, reply, 0, 6000)
                }
                if (!current()) throw VoiceObservationScopeChanged()
                last = next
                if (timeoutMs == 0L || next.permissions > 0 || next.questions > 0 || next.status == SessionStatus.Idle)
                    return@withTimeoutOrNull true
                delay(750)
            } while (true)
            @Suppress("UNREACHABLE_CODE")
            false
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: VoiceObservationScopeChanged) {
        return failure("session_scope_changed")
    } catch (_: Exception) {
        return failure("read_unavailable")
    }
    // A cancellation at the deadline must not publish data after the call/server was retired.
    val stillCurrent = try { withTimeoutOrNull(1000L) { current() } == true }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { return failure("read_unavailable") }
    if (!stillCurrent) return failure("session_scope_changed")
    val snapshot = last
    val state = when {
        snapshot == null -> "unknown"
        snapshot.permissions > 0 || snapshot.questions > 0 -> "needs_input"
        snapshot.status == SessionStatus.Idle -> "idle"
        else -> "running"
    }
    return buildJsonObject {
        put("status", "observed")
        put("observation", "session")
        put("task_correlated", false)
        put("server_id", serverId)
        put("session_id", sessionId)
        put("session_status", state)
        put("timed_out", finished != true)
        put("pending_permissions", snapshot?.permissions?.let(::JsonPrimitive) ?: JsonNull)
        put("pending_questions", snapshot?.questions?.let(::JsonPrimitive) ?: JsonNull)
        put("latest_reply", if (state == "idle" && finished == true)
            snapshot?.latestReply?.let { voiceReadMessageEntry(sessionId, it, 0, 6000) } ?: JsonNull
            else JsonNull)
        put("instruction", "This is the observed session state and its latest reply, not completion " +
            "of a particular voice task. No task was sent or cancelled. Read any truncated reply " +
            "with read_session using its message_id and next_offset; a timeout does not stop server work.")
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
