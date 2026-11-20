package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.v2PromptBody
import dev.minios.ocremote.data.api.OpenCodeV2Api
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerAuthenticationException
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.V2Protocol
import dev.minios.ocremote.data.api.V2LimitedInputStream
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.directoryHeader
import dev.minios.ocremote.data.api.readV2Response
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.logging.AppLogger as Log
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.*
import io.ktor.client.plugins.websocket.*
import kotlinx.coroutines.delay
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/**
 * Actual V2 admission and projected-timeline contract, NOT the voice credential broker.
 * References: upstream protocol/groups/session.ts:342, message.ts; schema/session-message.ts.
 * Uses an owned no-redirect/no-retry client so a failed POST is never implicitly reissued.
 */
internal class V2VoiceDelegationRepository(
    private val json: Json,
    private val snapshot: (String, ServerConnection) -> ServerConnectionSnapshot,
    engineFactory: HttpClientEngineFactory<*> = OkHttp,
) : VoiceDelegationRepository, AutoCloseable {
    private val client = voiceBrokerClient(engineFactory)

    /** Only explicit selection can construct a production target. No create/fallback/current-server lookup. */
    suspend fun select(serverId: String, connection: ServerConnection, directory: String, sessionId: String): VoiceCodingTarget = selection {
        require(serverId.isNotBlank() && serverId.length <= 256)
        require(sessionId.startsWith("ses_") && sessionId.length <= 256)
        require(directory.isNotBlank() && directory.length <= 4096)
        if (!VoiceServerTransport.allows(connection.baseUrl))
            fail(VoiceDelegationFailure.Reason.UNSUPPORTED)
        val revision = snapshot(serverId, connection)
        if (!revision.matchesConfiguration || !revision.connected) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        if (ServerProtocolRegistry.resolve(client, json, connection) != ServerProtocol.V2)
            fail(VoiceDelegationFailure.Reason.UNSUPPORTED)
        // Major-version discovery alone also accepts unknown/dev contracts. Do not silently send
        // a follow-up as ordinary queued input on a server without the audited steer semantics.
        val info = call(connection, "/api/info", operation = VoiceServerOperation.GET_INFO)
        if (!supportsVoiceSteer(info.string("version"))) fail(VoiceDelegationFailure.Reason.UNSUPPORTED)
        if (snapshot(serverId, connection) != revision) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        val raw = call(connection, sessionPath(sessionId), directory = directory,
            operation = VoiceServerOperation.GET_TARGET_SESSION)
        if (snapshot(serverId, connection) != revision) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        val data = raw.dataObject()
        checkVoiceTarget(data)
        if (data.string("id") != sessionId) fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val identity = identity(data)
        if (identity.directory != directory) fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        if (data.obj("time")?.get("archived") !in listOf(null, JsonNull))
            fail(VoiceDelegationFailure.Reason.TARGET_DELETED)
        VoiceCodingTarget(serverId, connection, revision, sessionId, identity)
    }

    override fun isCurrent(target: VoiceCodingTarget): Boolean =
        target.revision.connected && target.revision.matchesConfiguration &&
            snapshot(target.serverId, target.connection) == target.revision

    override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) =
        preflightSession(target, requireRoute = true)

    override suspend fun preflightObservation(target: VoiceCodingTarget) =
        preflightSession(target, requireRoute = false)

    private suspend fun preflightSession(target: VoiceCodingTarget, requireRoute: Boolean) {
        val data = scoped(target, sessionPath(target.sessionId),
            operation = VoiceServerOperation.GET_TARGET_SESSION).dataObject()
        checkVoiceTarget(data)
        val observed = identity(data)
        if (data.string("id") != target.sessionId || !sameVoiceSessionIdentity(observed, target.identity) ||
            requireRoute && observed != target.identity)
            fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val time = data.obj("time") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
        if (time["archived"] !in listOf(null, JsonNull)) fail(VoiceDelegationFailure.Reason.TARGET_DELETED)
        // New admissions retain the exact route snapshot. An acknowledged prompt remains observable
        // after a later model/agent selection; its session identity and connection must stay unchanged.
        // Legacy requireIdle permits active work; pending approvals are checked before admission.
    }

    override suspend fun pending(target: VoiceCodingTarget): VoicePendingRequests = guarded(target) {
        // Reuse the existing request/form adapters, not a second approval interpretation.
        // This read-only adapter is short-lived: don't accumulate its reply-form cache across polls.
        val requests = OpenCodeV2Api(client, json)
        val permissions = requests.permissions(target.connection, target.directory)
            .filter { it.sessionId == target.sessionId }
        checkCurrent(target)
        val questions = requests.questions(target.connection, target.directory)
            .filter { it.sessionId == target.sessionId }
        if (permissions.size + questions.size > 32 ||
            permissions.any { it.id.length !in 1..256 } || questions.any { it.id.length !in 1..256 })
            fail(VoiceDelegationFailure.Reason.CAPACITY)
        val retainedChars = permissions.sumOf {
            json.encodeToJsonElement(dev.minios.ocremote.data.api.PermissionRequest.serializer(), it).toString().length
        } + questions.sumOf {
            json.encodeToJsonElement(dev.minios.ocremote.data.api.QuestionRequest.serializer(), it).toString().length +
                (it.nativeForm?.toString()?.length ?: 0)
        }
        if (retainedChars > 64 * 1024) fail(VoiceDelegationFailure.Reason.CAPACITY)
        VoicePendingRequests(permissions, questions)
    }

    /** Launch-context seam: read-only bounded facts, with exact identity checks on both sides. */
    suspend fun context(target: VoiceCodingTarget): VoiceCodingContext {
        preflight(target, requireIdle = false)
        val session = scoped(target, sessionPath(target.sessionId),
            operation = VoiceServerOperation.GET_TARGET_SESSION).dataObject()
        checkVoiceTarget(session)
        if (session.string("id") != target.sessionId || identity(session) != target.identity)
            fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val history = scoped(target, "${sessionPath(target.sessionId)}/message", query =
            mapOf("order" to "desc", "limit" to VoiceCodingContext.HISTORY_MESSAGES.toString()),
            operation = VoiceServerOperation.GET_MESSAGES).dataArray()
        if (history.size > VoiceCodingContext.HISTORY_MESSAGES) fail(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
        val messages = history.map { it as? JsonObject ?: fail(VoiceDelegationFailure.Reason.PROTOCOL) }
        preflight(target, requireIdle = false)
        return voiceCodingContext(target, session, messages)
    }

    fun isCurrent(scope: VoiceReasoningServerScope): Boolean =
        scope.revision.connected && scope.revision.matchesConfiguration &&
            snapshot(scope.serverId, scope.connection) == scope.revision

    private suspend fun serverPreflight(scope: VoiceReasoningServerScope) {
        if (!isCurrent(scope)) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        if (!VoiceServerTransport.allows(scope.connection.baseUrl) ||
            ServerProtocolRegistry.resolve(client, json, scope.connection) != ServerProtocol.V2)
            fail(VoiceDelegationFailure.Reason.UNSUPPORTED)
        val info = serverScoped(scope, "/api/info", operation = VoiceServerOperation.GET_INFO)
        if (!supportsVoiceSteer(info.string("version"))) fail(VoiceDelegationFailure.Reason.UNSUPPORTED)
    }

    /** Explicit server/project catalog without choosing an existing coding session. */
    suspend fun reasoningProviders(scope: VoiceReasoningServerScope): List<ProviderInfo> {
        serverPreflight(scope)
        val providers = serverScoped(scope, "/api/provider",
            operation = VoiceServerOperation.GET_PROVIDERS).dataArray()
        val models = JsonArray(serverScoped(scope, "/api/model", query = mapOf("types" to "chat"),
            operation = VoiceServerOperation.GET_MODELS).dataArray().filter {
            (it as? JsonObject)?.string("type") in setOf(null, "chat")
        })
        val catalog = V2Protocol.providers(json, providers, models)
        return catalog.all.filter { it.id in catalog.connected }.map {
            ProviderInfo(id = it.id, name = it.name, models = it.models)
        }
    }

    suspend fun reasoningSession(scope: VoiceReasoningServerScope, selectedModel: JsonObject,
        toolsNamespace: String? = null): VoiceServerReasoning {
        serverPreflight(scope)
        val model = voiceReasoningRequestModel(selectedModel)
        val id = "ses_" + java.util.UUID.randomUUID().toString().replace("-", "")
        val permissions = reasoningPermissions(toolsNamespace)
        val created = serverScoped(scope, "/api/session", HttpMethod.Post, buildJsonObject {
            put("id", id); put("title", "Voice reasoning"); put("model", model)
            putJsonObject("location") { put("directory", scope.directory) }
            put("permissions", permissions)
            putJsonObject("metadata") { put("ocRemoteVoiceReasoning", true) }
        }, expectedStatus = HttpStatusCode.OK, operation = VoiceServerOperation.POST_REASONING_SESSION)
        validateScratch(created, id, model, scope.directory, VoiceScratchOperation.CREATE_ACK, permissions)
        val confirmed = serverScoped(scope, sessionPath(id), expectedStatus = HttpStatusCode.OK,
            operation = VoiceServerOperation.GET_REASONING_SESSION)
        validateScratch(confirmed, id, model, scope.directory, VoiceScratchOperation.CREATED_READ, permissions)
        val identity = identity(confirmed.dataObject())
        if (scope.projectId != null && identity.projectId != scope.projectId)
            fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val observer = VoiceCodingTarget(scope.serverId, scope.connection, scope.revision, id, identity)
        return VoiceServerReasoning(id, model, permissions, observer)
    }

    private fun ownedReasoning(scope: VoiceReasoningServerScope, session: VoiceServerReasoning): VoiceCodingTarget {
        val owned = session.observer ?: fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        if (owned.serverId != scope.serverId || owned.connection != scope.connection ||
            owned.revision != scope.revision || owned.directory != scope.directory ||
            owned.sessionId != session.id || !session.id.startsWith("ses_") || !isCurrent(scope))
            fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        return owned
    }

    suspend fun askAssistant(scope: VoiceReasoningServerScope, session: VoiceServerReasoning, prompt: String): String {
        require(prompt.length <= 32 * 1024)
        val observer = ownedReasoning(scope, session)
        val read = serverScoped(scope, sessionPath(session.id),
            operation = VoiceServerOperation.GET_REASONING_SESSION)
        validateScratch(read, session.id, session.model, scope.directory,
            VoiceScratchOperation.GENERATE_READ, session.permissions)
        if (identity(read.dataObject()) != observer.identity) fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val promptId = "msg_" + java.util.UUID.randomUUID().toString().replace("-", "")
        val ack = serverScoped(scope, sessionPath(session.id) + "/prompt", HttpMethod.Post, buildJsonObject {
            put("id", promptId); put("text", prompt); put("resume", true); put("delivery", "steer")
        }, operation = VoiceServerOperation.POST_ASSISTANT_PROMPT).dataObject()
        if (ack.string("id") != promptId || ack.string("sessionID") != session.id ||
            ack.string("type") != "user" || ack.obj("payload")?.string("text") != prompt ||
            ack.string("delivery") != "steer")
            fail(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION)
        while (true) {
            currentCoroutineContext().ensureActive()
            when (val answer = reply(observer, promptId, requireRoute = true)) {
                is VoiceCodingReply.Final -> return answer.text
                VoiceCodingReply.Waiting -> delay(300)
            }
        }
    }

    suspend fun assistantSocket(scope: VoiceReasoningServerScope, name: String): DefaultClientWebSocketSession {
        require(name.matches(Regex("voice_[a-f0-9]{24}")))
        if (!isCurrent(scope)) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        val base = scope.connection.baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        return client.webSocketSession {
            url(base + "/api/experimental/client-mcp")
            scope.connection.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(scope.directory); parameter("name", name)
        }.also { socket ->
            if (!isCurrent(scope)) {
                socket.coroutineContext[Job]?.cancel()
                fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
            }
        }
    }

    suspend fun stopAssistant(scope: VoiceReasoningServerScope, session: VoiceServerReasoning) {
        ownedReasoning(scope, session)
        serverScoped(scope, sessionPath(session.id) + "/interrupt", HttpMethod.Post,
            operation = VoiceServerOperation.STOP_ASSISTANT)
    }

    suspend fun closeReasoning(scope: VoiceReasoningServerScope, session: VoiceServerReasoning) {
        ownedReasoning(scope, session)
        serverScoped(scope, sessionPath(session.id), HttpMethod.Delete,
            operation = VoiceServerOperation.DELETE_REASONING_SESSION)
    }

    private suspend fun serverScoped(
        scope: VoiceReasoningServerScope, path: String, method: HttpMethod = HttpMethod.Get,
        body: JsonObject? = null, query: Map<String, String?> = emptyMap(),
        expectedStatus: HttpStatusCode? = null, operation: VoiceServerOperation,
    ): JsonObject {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(scope)) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        return try {
            call(scope.connection, path, method, body, scope.directory, query, expectedStatus, operation).also {
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope)) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: VoiceDelegationFailure) { throw failure }
        catch (error: Exception) { throw sanitized(error) }
    }

    /** Same V2 provider/model catalog adapters as chat; chat models only, no defaults or secrets. */
    suspend fun reasoningProviders(target: VoiceCodingTarget): List<ProviderInfo> {
        preflight(target, requireIdle = false)
        val providers = scoped(target, "/api/provider", operation = VoiceServerOperation.GET_PROVIDERS).dataArray()
        val models = JsonArray(scoped(target, "/api/model", query = mapOf("types" to "chat"),
            operation = VoiceServerOperation.GET_MODELS).dataArray().filter {
            (it as? JsonObject)?.string("type") in setOf(null, "chat")
        })
        val catalog = V2Protocol.providers(json, providers, models)
        preflight(target, requireIdle = false)
        return catalog.all.filter { it.id in catalog.connected }.map { provider ->
            ProviderInfo(id = provider.id, name = provider.name, models = provider.models)
        }
    }

    override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission =
        admit(target, promptId, text, "steer")

    override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String, delivery: String): VoicePromptAdmission =
        admit(target, promptId, text, delivery, emptyList())

    override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String, delivery: String,
        attachments: List<PromptPart>): VoicePromptAdmission {
        require(promptId.startsWith("msg_") && promptId.length <= 256)
        require(text.isNotBlank() && text.length <= VoiceDelegationProtocol.MAX_TEXT)
        require(delivery in setOf("steer", "queue"))
        require(validVoiceAttachments(attachments))
        val body = if (attachments.isEmpty()) buildJsonObject {
            put("id", promptId); put("text", text); put("delivery", delivery); put("resume", true)
        } else JsonObject(v2PromptBody(promptId, listOf(PromptPart(type = "text", text = text)) + attachments) +
            ("delivery" to JsonPrimitive(delivery)))
        // No model/agent/account changes. Files follow the native chat adapter.
        val ack = scoped(target, "${sessionPath(target.sessionId)}/prompt", HttpMethod.Post, body,
            operation = VoiceServerOperation.POST_CODING_PROMPT).dataObject()
        if (ack.string("id") != promptId || ack.string("sessionID") != target.sessionId ||
            ack.string("type") != "user" || ack.obj("payload")?.string("text") != text ||
            ack.string("delivery") != delivery ||
            attachments.isNotEmpty() && ack.obj("payload")?.get("files") != body["files"])
            fail(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION)
        return VoicePromptAdmission(target.sessionId, promptId)
    }

    /**
     * Call-start only. No parentID: linked children automatically report/wake the coding parent.
     * Generate is transient and never runs the session prompt/tool loop. Permissions add defense in
     * depth; they are not a substitute for avoiding that loop. No account activation/export occurs.
     */
    suspend fun reasoningSession(target: VoiceCodingTarget, selectedModel: JsonObject? = null,
        toolsNamespace: String? = null): VoiceServerReasoning {
        preflight(target, requireIdle = false)
        val original = scoped(target, sessionPath(target.sessionId),
            operation = VoiceServerOperation.GET_TARGET_SESSION).dataObject()
        checkVoiceTarget(original)
        if (original.string("id") != target.sessionId || identity(original) != target.identity ||
            original.obj("time")?.get("archived") !in listOf(null, JsonNull))
            fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val model = voiceReasoningRequestModel(selectedModel ?: (original["model"] as? JsonObject)
            ?: fail(VoiceDelegationFailure.Reason.UNSUPPORTED))
        // Refuse a changed current selection rather than copying a stale launch/message/global model.
        preflight(target, requireIdle = false)
        val id = "ses_" + java.util.UUID.randomUUID().toString().replace("-", "")
        val created = scoped(target, "/api/session", HttpMethod.Post, buildJsonObject {
            put("id", id)
            put("title", "Voice reasoning")
            put("model", model)
            putJsonObject("location") { put("directory", target.directory) }
            put("permissions", reasoningPermissions(toolsNamespace))
            putJsonObject("metadata") { put("ocRemoteVoiceReasoning", true) }
        }, expectedStatus = HttpStatusCode.OK, operation = VoiceServerOperation.POST_REASONING_SESSION)
        validateScratch(created, id, model, target.directory, VoiceScratchOperation.CREATE_ACK, reasoningPermissions(toolsNamespace))
        // Bind the documented full create acknowledgement to one authoritative read of that ID.
        // No retry/replayed create, envelope fallback or generation before exact validation.
        val confirmed = scoped(target, sessionPath(id), expectedStatus = HttpStatusCode.OK,
            operation = VoiceServerOperation.GET_REASONING_SESSION)
        validateScratch(confirmed, id, model, target.directory, VoiceScratchOperation.CREATED_READ, reasoningPermissions(toolsNamespace))
        val observer = VoiceCodingTarget(target.serverId, target.connection, target.revision, id, identity(confirmed.dataObject()))
        return VoiceServerReasoning(id, model, reasoningPermissions(toolsNamespace), observer)
    }

    suspend fun reason(target: VoiceCodingTarget, session: VoiceServerReasoning, prompt: String): String {
        require(session.id != target.sessionId && session.id.startsWith("ses_"))
        require(prompt.length <= 16 * 1024)
        preflight(target, requireIdle = false)
        validateScratch(scoped(target, sessionPath(session.id), expectedStatus = HttpStatusCode.OK,
            operation = VoiceServerOperation.GET_REASONING_SESSION),
            session.id, session.model, target.directory, VoiceScratchOperation.GENERATE_READ)
        val text = scoped(target, "${sessionPath(session.id)}/generate", HttpMethod.Post,
            buildJsonObject { put("prompt", prompt) },
            operation = VoiceServerOperation.POST_REASONING_GENERATE).dataObject().string("text")
            ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
        preflight(target, requireIdle = false)
        if (text.length > VoiceReasoningProtocol.MAX_OUTPUT) fail(VoiceDelegationFailure.Reason.CAPACITY)
        return text
    }

    /** Read-only assistant tools. Never wake the coding agent to obtain its existing history. */
    suspend fun assistantRead(target: VoiceCodingTarget, name: String, arguments: JsonObject): String {
        VoiceAssistantProtocol.validate(name, arguments)
        require(name != "delegate")
        val session = scoped(target, sessionPath(target.sessionId),
            operation = VoiceServerOperation.GET_TARGET_SESSION).dataObject()
        checkVoiceTarget(session)
        if (session.string("id") != target.sessionId || identity(session) != target.identity ||
            session.obj("time")?.get("archived") !in listOf(null, JsonNull))
            fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val result = if (name == "session_status") {
            val requests = pending(target)
            buildJsonObject {
                put("session", voiceCodingContext(target, session, emptyList()).facts)
                put("pendingPermissions", requests.permissions.size)
                put("pendingQuestions", requests.questions.size)
                put("instruction", "Pending permissions and questions require the existing application controls.")
            }
        } else {
            val cursor = arguments.string("cursor")
            val page = scoped(target, "${sessionPath(target.sessionId)}/message", query =
                if (cursor == null) mapOf("order" to "desc", "limit" to "8")
                else mapOf("cursor" to cursor, "limit" to "8"), operation = VoiceServerOperation.GET_MESSAGES)
            val messages = page.dataArray()
            require(messages.size <= 8)
            buildJsonObject {
                put("sessionID", target.sessionId); put("order", "newest_first")
                put("historyIsPartial", true)
                put("nextCursor", page.obj("cursor")?.get("next") ?: JsonNull)
                putJsonArray("messages") { messages.forEach { value ->
                    add(voiceAssistantMessage(value as? JsonObject ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)))
                } }

            }
        }
        checkCurrent(target)
        return result.toString().also { require(it.length <= VoiceAssistantProtocol.MAX_RESULT) }
    }

    /** Native agent prompt/tool loop, not the stateless /generate JSON-router seam. */
    suspend fun askAssistant(target: VoiceCodingTarget, session: VoiceServerReasoning, prompt: String): String {
        require(session.id != target.sessionId && prompt.length <= 32 * 1024)
        val observer = session.observer ?: fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        if (observer.serverId != target.serverId || observer.connection != target.connection ||
            observer.revision != target.revision || observer.directory != target.directory || observer.sessionId != session.id)
            fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
        val read = scoped(target, sessionPath(session.id), operation = VoiceServerOperation.GET_REASONING_SESSION)
        validateScratch(read, session.id, session.model, target.directory, VoiceScratchOperation.GENERATE_READ, session.permissions)
        if (identity(read.dataObject()) != observer.identity) fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        val promptId = "msg_" + java.util.UUID.randomUUID().toString().replace("-", "")
        val ack = scoped(target, "${sessionPath(session.id)}/prompt", HttpMethod.Post, buildJsonObject {
            put("id", promptId); put("text", prompt); put("resume", true); put("delivery", "steer")
        }, operation = VoiceServerOperation.POST_ASSISTANT_PROMPT).dataObject()
        if (ack.string("id") != promptId || ack.string("sessionID") != session.id ||
            ack.string("type") != "user" || ack.obj("payload")?.string("text") != prompt)
            fail(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION)
        // Observe only the confirmed app-owned scratch identity, never the original coding route.
        while (true) {
            currentCoroutineContext().ensureActive()
            when (val answer = reply(observer, promptId, requireRoute = true)) {
                is VoiceCodingReply.Final -> return answer.text
                VoiceCodingReply.Waiting -> delay(300)
            }
        }
    }

    /** Ephemeral reverse MCP; no server config, global account or project file is modified. */
    suspend fun assistantSocket(target: VoiceCodingTarget, name: String): DefaultClientWebSocketSession {
        require(name.matches(Regex("voice_[a-f0-9]{24}")))
        checkCurrent(target)
        // Native clients can authenticate the upgrade directly; no browser cookie/ticket flow is needed.
        val base = target.connection.baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        return client.webSocketSession {
            url("$base/api/experimental/client-mcp")
            target.connection.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(target.directory); parameter("name", name)
        }.also { socket ->
            try { checkCurrent(target) }
            catch (e: Exception) { socket.coroutineContext[Job]?.cancel(); throw e }
        }
    }

    /**
     * Read-only finalization fence for a task that invoked subagents or background shells.
     * Jobs may remain unconsumed, children may have live descendants, or reports may not yet wake the parent.
     * Keep those cases pending; neither an empty/failed read nor an old idle is completion.
     * These bounded reads are not an atomic server snapshot, so scope is rechecked on return.
     */
    private suspend fun backgroundSettled(target: VoiceCodingTarget, observation: VoiceReplyObservation,
        requireRoute: Boolean): Boolean {
        val finalAt = observation.idleAt ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
        suspend fun hasJobs(): Boolean {
            val jobs = scoped(target, "/api/experimental/job", query = mapOf(
                "sessionID" to target.sessionId, "descendants" to "true"),
                operation = VoiceServerOperation.GET_BACKGROUND_JOBS).dataArray()
            if (jobs.size > 512) fail(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
            return jobs.isNotEmpty() // Includes completed jobs whose report is still unconsumed.
        }
        if (hasJobs()) return false
        val queue = ArrayDeque<Pair<JsonObject, String>>()
        for (child in observation.children) {
            queue.addLast(scoped(target, sessionPath(child), operation = VoiceServerOperation.GET_CHILD_SESSION)
                .dataObject().also {
                    if (it.string("id") != child) fail(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY)
                } to target.sessionId)
        }
        val seen = hashSetOf<String>()
        while (queue.isNotEmpty()) {
            val (child, parentId) = queue.removeFirst()
            val id = child.string("id") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
            if (!id.startsWith("ses_") || child.string("parentID") != parentId || !seen.add(id))
                fail(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY)
            if (seen.size > 64) fail(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
            val time = child.obj("time") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
            val busy = time.number("busy") ?: 0L
            val idle = time.number("idle") ?: return false
            if (busy > idle || idle > finalAt) return false
            val descendants = scoped(target, "/api/session", query = mapOf(
                "parentID" to id, "limit" to "65", "order" to "desc"),
                operation = VoiceServerOperation.GET_CHILDREN)
            val children = descendants.dataArray()
            if (children.size + seen.size + queue.size > 64 ||
                descendants.obj("cursor")?.get("next") !in listOf(null, JsonNull))
                fail(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
            children.forEach { queue.addLast((it as? JsonObject ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)) to id) }
        }
        val parent = scoped(target, sessionPath(target.sessionId),
            operation = VoiceServerOperation.GET_TARGET_SESSION).dataObject()
        val observed = identity(parent)
        if (parent.string("id") != target.sessionId || !sameVoiceSessionIdentity(observed, target.identity) ||
            requireRoute && observed != target.identity)
            fail(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        if (!requireRoute) checkVoiceTarget(parent)
        val time = parent.obj("time") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
        if (time["archived"] !in listOf(null, JsonNull)) fail(VoiceDelegationFailure.Reason.TARGET_DELETED)
        if ((time.number("busy") ?: 0L) > (time.number("idle") ?: 0L)) return false
        return !hasJobs()
    }

    /** May interrupt only the app-owned assistant, never the linked coding session. */
    suspend fun stopAssistant(target: VoiceCodingTarget, session: VoiceServerReasoning) {
        require(session.id != target.sessionId && session.id.startsWith("ses_"))
        scoped(target, "${sessionPath(session.id)}/interrupt", HttpMethod.Post,
            operation = VoiceServerOperation.STOP_ASSISTANT)
    }

    /** Delete only the app-created scratch session, never the original target or admitted coding. */
    suspend fun closeReasoning(target: VoiceCodingTarget, session: VoiceServerReasoning) {
        require(session.id != target.sessionId && session.id.startsWith("ses_"))
        scoped(target, sessionPath(session.id), HttpMethod.Delete,
            operation = VoiceServerOperation.DELETE_REASONING_SESSION)
    }

    override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply =
        reply(target, promptId, requireRoute = false)

    private suspend fun reply(target: VoiceCodingTarget, promptId: String, requireRoute: Boolean): VoiceCodingReply {
        val descending = mutableListOf<JsonObject>()
        val ids = hashSetOf<String>()
        val cursors = hashSetOf<String>()
        var cursor: String? = null
        repeat(4) {
            val page = scoped(target, "${sessionPath(target.sessionId)}/message", query =
                if (cursor == null) mapOf("order" to "desc", "limit" to "100")
                else mapOf("cursor" to cursor, "limit" to "100"), operation = VoiceServerOperation.GET_MESSAGES)
            val values = page.dataArray()
            if (values.size > 100) fail(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
            for (value in values) {
                val message = value as? JsonObject ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
                val id = message.string("id") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
                if (!ids.add(id)) fail(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY)
                descending += message
            }
            cursor = page.obj("cursor")?.string("next")
            val anchor = descending.indexOfFirst { it.string("id") == promptId }
            // Include the preceding message to detect inputs co-promoted in the same step.
            if (anchor >= 0 && (anchor < descending.lastIndex || cursor == null)) {
                val observation = observeVoiceCodingReply(descending.asReversed(), promptId)
                if (observation.reply is VoiceCodingReply.Final &&
                    (observation.children.isNotEmpty() || observation.shells.isNotEmpty()) &&
                    !backgroundSettled(target, observation, requireRoute)) return VoiceCodingReply.Waiting
                return observation.reply
            }
            if (cursor == null) {
                val inbox = scoped(target, "${sessionPath(target.sessionId)}/inbox",
                    operation = VoiceServerOperation.GET_INBOX).dataArray()
                val pending = inbox.filter { (it as? JsonObject)?.string("id") == promptId }
                if (pending.size > 1) fail(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY)
                pending.singleOrNull()?.let {
                    val item = it as? JsonObject ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
                    if (item.string("sessionID") != target.sessionId || item.string("type") != "user" ||
                        item.string("delivery") !in setOf("queue", "steer"))
                        fail(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY)
                }
                // Projection and inbox reads are not atomic: consumption may move our admitted ID
                // into history between these reads. Absence in both snapshots is not ambiguity.
                // The call owns further exact-ID observation; never re-admit.
                return VoiceCodingReply.Waiting
            }
            if (!cursors.add(requireNotNull(cursor))) fail(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
        }
        fail(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
    }

    private suspend fun scoped(
        target: VoiceCodingTarget,
        path: String,
        method: HttpMethod = HttpMethod.Get,
        body: JsonObject? = null,
        query: Map<String, String?> = emptyMap(),
        expectedStatus: HttpStatusCode? = null,
        operation: VoiceServerOperation,
    ) = guarded(target) {
        try {
            call(target.connection, path, method, body, target.directory, query, expectedStatus, operation)
        } catch (failure: VoiceDelegationFailure) {
            // One recovery of this immutable GET only, never a replay of reason()/generation.
            // OkHttp retires a failed HTTP/1 connection before delivering its header EOF; a new
            // call can use another healthy connection without evicting unrelated calls/pools.
            if (method != HttpMethod.Get || body != null || !failure.isBeforeResponseEof()) throw failure
            currentCoroutineContext().ensureActive()
            checkCurrent(target)
            Log.w("VoiceDelegation", "Recovering coding GET once ${failure.diagnostic.fields()}")
            call(target.connection, path, method, body, target.directory, query, expectedStatus, operation)
        }
    }

    private suspend fun <T> guarded(target: VoiceCodingTarget, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        checkCurrent(target)
        try {
            val result = block()
            currentCoroutineContext().ensureActive()
            checkCurrent(target)
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: VoiceDelegationFailure) {
            throw e
        } catch (e: Exception) {
            // Never retain a request exception's URL, auth, form answers or raw server body.
            val failure = sanitized(e)
            Log.e("VoiceDelegation", "Coding request read failed reason=${failure.reason} ${voiceDiagnostic(failure, VoiceStage.DELEGATION_READ).fields()}")
            throw failure
        }
    }

    private suspend fun selection(block: suspend () -> VoiceCodingTarget): VoiceCodingTarget = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: VoiceDelegationFailure) {
        throw e
    } catch (e: Exception) {
        val failure = sanitized(e)
        Log.e("VoiceDelegation", "Coding target selection failed reason=${failure.reason} ${voiceDiagnostic(failure, VoiceStage.DELEGATION_PREFLIGHT).fields()}")
        throw failure
    }

    private fun sanitized(error: Exception) = VoiceDelegationFailure(when (error) {
        is ServerAuthenticationException -> VoiceDelegationFailure.Reason.AUTH
        is OpenCodeHttpException -> when (error.statusCode) {
            401, 403 -> VoiceDelegationFailure.Reason.AUTH
            404, 405, 501 -> VoiceDelegationFailure.Reason.UNSUPPORTED
            in 400..499 -> VoiceDelegationFailure.Reason.REJECTED
            else -> VoiceDelegationFailure.Reason.NETWORK
        }
        else -> VoiceDelegationFailure.Reason.NETWORK
    }, voiceDiagnostic(error))

    private fun checkCurrent(target: VoiceCodingTarget) {
        if (!isCurrent(target)) fail(VoiceDelegationFailure.Reason.STALE_SCOPE)
    }

    private fun checkVoiceTarget(session: JsonObject) {
        if (dev.minios.ocremote.domain.model.SessionMetadata.fromJson(session["metadata"]).ocRemoteVoiceReasoning)
            fail(VoiceDelegationFailure.Reason.UNSUPPORTED)
    }

    private fun validateScratch(
        response: JsonObject,
        id: String,
        model: JsonObject,
        directory: String,
        operation: VoiceScratchOperation,
        permissions: JsonArray = reasoningPermissions(),
    ) {
        val validation = voiceScratchValidation(response, id, model, directory, permissions, operation)
        if (!validation.valid) throw VoiceDelegationFailure(
            if (operation == VoiceScratchOperation.GENERATE_READ) VoiceDelegationFailure.Reason.TARGET_CHANGED
            else VoiceDelegationFailure.Reason.PROTOCOL,
            VoiceDiagnostic(stage = if (operation == VoiceScratchOperation.CREATE_ACK) VoiceStage.DELEGATION_ADMIT
                else VoiceStage.DELEGATION_READ, fault = VoiceFault.PROTOCOL, httpStatus = 200,
                scratchValidation = validation),
        )
    }

    private suspend fun call(
        connection: ServerConnection,
        path: String,
        method: HttpMethod = HttpMethod.Get,
        body: JsonObject? = null,
        directory: String? = null,
        query: Map<String, String?> = emptyMap(),
        expectedStatus: HttpStatusCode? = null,
        operation: VoiceServerOperation,
    ): JsonObject {
        var phase = VoiceServerPhase.BEFORE_RESPONSE
        var status: Int? = null
        try {
            return client.prepareRequest("${connection.baseUrl}$path") {
                this.method = method
                connection.authHeader?.let { header(HttpHeaders.Authorization, it) }
                directoryHeader(directory)
                query.forEach { (key, value) -> value?.let { parameter(key, it) } }
                body?.let { contentType(ContentType.Application.Json); setBody(it.toString()) }
            }.execute { response ->
                status = response.status.value
                phase = VoiceServerPhase.RESPONSE_HEADERS
                if (!response.status.isSuccess()) {
                    val reason = when (response.status.value) {
                        401, 403 -> VoiceDelegationFailure.Reason.AUTH
                        404 -> VoiceDelegationFailure.Reason.TARGET_DELETED
                        405, 501 -> VoiceDelegationFailure.Reason.UNSUPPORTED
                        in 400..499 -> VoiceDelegationFailure.Reason.REJECTED
                        else -> VoiceDelegationFailure.Reason.NETWORK
                    }
                    throw VoiceDelegationFailure(reason,
                        voiceHttpFailure(response.status.value, if (method == HttpMethod.Post)
                            VoiceStage.DELEGATION_ADMIT else VoiceStage.DELEGATION_READ).diagnostic)
                }
                if (response.status == HttpStatusCode.NoContent && method == HttpMethod.Delete) {
                    phase = VoiceServerPhase.RESPONSE_COMPLETE
                    return@execute JsonObject(emptyMap())
                }
                if (expectedStatus != null && response.status != expectedStatus)
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.PROTOCOL,
                        VoiceDiagnostic(stage = if (method == HttpMethod.Post) VoiceStage.DELEGATION_ADMIT
                            else VoiceStage.DELEGATION_READ, fault = VoiceFault.PROTOCOL, httpStatus = response.status.value))
                phase = VoiceServerPhase.RESPONSE_BODY
                readVoiceServerObject(response.bodyAsChannel(), json,
                    if (method == HttpMethod.Post) VoiceStage.DELEGATION_ADMIT else VoiceStage.DELEGATION_READ).also {
                    phase = VoiceServerPhase.RESPONSE_COMPLETE
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VoiceDelegationFailure) {
            val failure = VoiceDelegationFailure(e.reason, e.diagnostic.copy(
                serverOperation = operation, serverPhase = phase,
                httpStatus = e.diagnostic.httpStatus ?: status,
            ))
            Log.e("VoiceDelegation", "Coding request failed reason=${failure.reason} ${failure.diagnostic.fields()}")
            throw failure
        } catch (e: Exception) {
            val failure = VoiceDelegationFailure(VoiceDelegationFailure.Reason.NETWORK, voiceDiagnostic(e,
                if (method == HttpMethod.Post) VoiceStage.DELEGATION_ADMIT else VoiceStage.DELEGATION_READ).copy(
                    serverOperation = operation, serverPhase = phase, httpStatus = status,
                ))
            Log.e("VoiceDelegation", "Coding request failed reason=${failure.reason} ${failure.diagnostic.fields()}")
            throw failure
        }
    }

    override fun close() = client.close()
}

internal class VoiceServerReasoning(val id: String, val model: JsonObject,
    val permissions: JsonArray = reasoningPermissions(),
    val observer: VoiceCodingTarget? = null) {
    override fun toString() = "VoiceServerReasoning(redacted)"
}

/** Shared server response seam: keep blocked reads cancellable while retaining byte/JSON budgets. */
internal suspend fun readVoiceServerObject(
    body: ByteReadChannel,
    json: Json,
    stage: VoiceStage = VoiceStage.DELEGATION_READ,
): JsonObject = withContext(Dispatchers.IO) {
    V2LimitedInputStream(body.toInputStream(currentCoroutineContext()[Job]), 1024L * 1024)
        .reader(Charsets.UTF_8).use {
            readV2Response(json, voiceResponseReader(it, stage), "voice-coding",
                V2ResponseLimits(32_000, 1024 * 1024, 32, 256 * 1024, rejectDuplicateKeys = true)) as JsonObject
        }
}

internal fun reasoningPermissions(namespace: String? = null) = buildJsonArray {
    add(buildJsonObject { put("action", "*"); put("resource", "*"); put("effect", "deny") })
    if (namespace != null) {
        require(namespace.matches(Regex("voice_[a-f0-9]{24}")))
        for (tool in VoiceAssistantProtocol.tools) add(buildJsonObject {
            put("action", namespace + "_" + tool.getValue("name").jsonPrimitive.content)
            put("resource", "*"); put("effect", "allow")
        })
    }
}

/**
 * V2 has no assistant parentID. The audited projector inserts our prompt on InboxDelivered and
 * assistants on Step.Started, ordered by immutable insertion seq (NOT completion time or ID).
 * Thus an already-running assistant stays BEFORE our prompt even when it finishes later.
 * Require a new assistant after consumption and a successful terminal idle. Co-promoted/interleaved
 * inputs cannot be attributed exclusively and fail closed; never substitute the preceding answer.
 */
internal fun correlateVoiceCodingReply(timeline: List<JsonObject>, promptId: String): VoiceCodingReply =
    observeVoiceCodingReply(timeline, promptId).reply

private fun sessionPath(id: String) = "/api/session/${id.encodeURLPathPart()}"
/** Steer promotion/ordered projection audited at 2.2.5 and latest stable 2.3.0. */
internal fun supportsVoiceSteer(version: String?): Boolean {
    val match = Regex("^v?2\\.(\\d+)\\.(\\d+)(?:\\+[A-Za-z0-9.-]+)?$").matchEntire(version.orEmpty()) ?: return false
    val minor = match.groupValues[1].toIntOrNull() ?: return false
    val patch = match.groupValues[2].toIntOrNull() ?: return false
    return minor > 2 || minor == 2 && patch >= 5
}
private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.dataObject() = obj("data") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
private fun JsonObject.dataArray() = this["data"] as? JsonArray ?: fail(VoiceDelegationFailure.Reason.PROTOCOL)
private fun identity(data: JsonObject): VoiceCodingIdentity {
    val agent = data["agent"]
    val model = data["model"]
    if (agent != null && agent != JsonNull && (agent !is JsonPrimitive || !agent.isString) ||
        model != null && model != JsonNull && model !is JsonObject)
        fail(VoiceDelegationFailure.Reason.PROTOCOL)
    return VoiceCodingIdentity(
        data.obj("location")?.string("directory") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL),
        data.string("projectID") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL),
        data.obj("time")?.number("created") ?: fail(VoiceDelegationFailure.Reason.PROTOCOL),
        data.string("agent"), data.obj("model"),
    )
}
private fun fail(reason: VoiceDelegationFailure.Reason): Nothing = throw VoiceDelegationFailure(reason)

/** No HTTP/body/parser/TLS/timeout recovery, and no dependence on exception message text. */
private fun VoiceDelegationFailure.isBeforeResponseEof(): Boolean =
    reason == VoiceDelegationFailure.Reason.NETWORK &&
        diagnostic.fault == VoiceFault.NETWORK &&
        diagnostic.serverPhase == VoiceServerPhase.BEFORE_RESPONSE &&
        diagnostic.httpStatus == null &&
        "java.io.EOFException" in diagnostic.types

/** Bounded read-only history projection. Include observed tool outcomes, never private reasoning. */
internal fun voiceAssistantMessage(message: JsonObject): JsonObject {
    val type = message.string("type").orEmpty()
    val content = (message["content"] as? JsonArray).orEmpty()
    val text = if (type == "user") message.string("text") ?: message.obj("payload")?.string("text").orEmpty()
        else content.mapNotNull { (it as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text") }.joinToString("\n")
    val tools = content.mapNotNull { (it as? JsonObject)?.takeIf { it.string("type") == "tool" } }
    return buildJsonObject {
        put("id", message.string("id")); put("type", type)
        put("text", text.take(2500)); put("textTruncated", text.length > 2500)
        message.string("outcome")?.let { put("outcome", it) }
        put("toolCount", tools.size); put("toolsTruncated", tools.size > 3)
        putJsonArray("tools") { tools.take(3).forEach { tool -> add(buildJsonObject {
            val state = tool.obj("state")
            put("name", tool.string("name")?.take(256)); put("status", state?.string("status"))
            val input = state?.get("input")?.toString().orEmpty()
            put("input", input.take(256)); put("inputTruncated", input.length > 256)
            val output = (state?.get("content") as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text")
            }.joinToString("\n")
            put("output", output.take(384)); put("outputTruncated", output.length > 384)
        }) } }
    }
}
