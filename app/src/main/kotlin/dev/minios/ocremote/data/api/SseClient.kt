package dev.minios.ocremote.data.api

import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.domain.model.*
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.utils.io.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "SseClient"
private const val HEARTBEAT_TIMEOUT_MS = 90_000L
// V1 part/diff snapshots and V2 completed text/tool content are not small deltas. Bound the
// entire wire frame (including ignored fields), rather than Ktor's UTF-8 line character count.
internal const val MAX_GLOBAL_SSE_FRAME_BYTES = 8 * 1024 * 1024

data class ScopedSseEvent(
    val event: SseEvent,
    val directory: String? = null,
    val projectId: String? = null,
    val workspaceId: String? = null,
    val eventId: String? = null,
    val durableSeq: Long? = null,
)

internal fun sseEventData(payload: JsonObject): JsonObject =
    payload["properties"]?.jsonObject
        ?: payload["data"]?.jsonObject
        ?: JsonObject(emptyMap())

internal fun isHighFrequencySseEvent(event: SseEvent): Boolean = when (event) {
    is SseEvent.MessagePartDelta,
    is SseEvent.MessagePartUpdated,
    is SseEvent.NextTextDelta,
    is SseEvent.NextReasoningDelta,
    is SseEvent.NextToolInputDelta,
    is SseEvent.NextToolProgress,
    is SseEvent.ServerHeartbeat -> true
    else -> false
}

/**
 * SSE (Server-Sent Events) Client
 *
 * Stateless — all connection info comes from the [ServerConnection] parameter.
 * Safe to use for multiple servers concurrently.
 */
@Singleton
class SseClient @Inject constructor(
    private val httpClient: HttpClient,
    private val json: Json
) {

    /**
     * Connect to the global event stream.
     * Returns a Flow that emits SSE events.
     * The flow does NOT auto-reconnect internally — callers should handle
     * reconnection themselves (the service already does exponential backoff).
     */
    fun connectToGlobalEvents(
        conn: ServerConnection,
        directory: String? = null,
        onOpen: suspend () -> Unit = {},
    ): Flow<ScopedSseEvent> = flow {
        val protocol = try {
            ServerProtocolRegistry.resolve(httpClient, json, conn)
        } catch (error: ServerAuthenticationException) {
            throw SseAuthException("Authentication failed (${error.statusCode})")
        } catch (error: ServerHealthHttpException) {
            if (error.statusCode == 403) throw SseConnectionException("HTTP 403", retryable = false)
            throw error
        }
        val sseUrl = "${conn.baseUrl}${sseEventPath(protocol)}"
        val toolNames = mutableMapOf<String, String>()
        Log.i(TAG, "Connecting to global SSE (auth=${conn.authHeader != null})")

        val statement = httpClient.prepareGet(sseUrl) {
            conn.authHeader?.let { header("Authorization", it) }
            header("Accept", "text/event-stream")
            directoryHeader(directory)

            timeout {
                requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                connectTimeoutMillis = 10_000
                // OkHttp reads the SSE body on a blocking source. A finite idle timeout also
                // bounds cleanup if cancellation cannot interrupt that source immediately.
                socketTimeoutMillis = HEARTBEAT_TIMEOUT_MS
            }
        }

        statement.execute { response ->
            try {
            val statusCode = response.status.value
            Log.i(TAG, "SSE response: status=$statusCode, contentType=${response.headers["content-type"]}")

            if (statusCode == 401) {
                Log.e(TAG, "SSE authentication failed ($statusCode).")
                throw SseAuthException("Authentication failed ($statusCode)")
            }

            if (statusCode !in 200..299) {
                Log.e(TAG, "SSE failed with HTTP $statusCode")
                throw SseConnectionException(
                    message = "HTTP $statusCode",
                    retryable = statusCode == 408 || statusCode == 429 || statusCode >= 500,
                )
            }

            val channel = response.bodyAsChannel()
            var eventCount = 0

            Log.i(TAG, "SSE stream opened, reading events...")
            onOpen()

            readSseFrames(channel) { frame ->
                // Global OpenCode streams carry their type/id in JSON. Wire id/retry fields
                // do not opt this endpoint into replay or override the service's backoff.
                eventCount += processFrame(frame.data, toolNames) { emit(it) }
            }

            if (currentCoroutineContext().isActive) {
                Log.w(TAG, "SSE stream closed after $eventCount events")
            } else if (BuildConfig.DEBUG) {
                Log.d(TAG, "SSE stream cancelled after $eventCount events")
            }
            } finally {
                // SSE does not reach EOF when a collector stops early or the heartbeat expires.
                // Cancel the response job before HttpStatement cleanup waits for its reader.
                response.coroutineContext.cancel()
            }
        }
    }

    private suspend fun processFrame(
        data: String,
        toolNames: MutableMap<String, String>,
        emitEvent: suspend (ScopedSseEvent) -> Unit,
    ): Int {
        val event = try {
            parseEvent(data, toolNames) ?: return 0
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "SSE event parse failed", e)
            return 0
        }
        if (event.event !is SseEvent.ServerHeartbeat) {
            if (BuildConfig.DEBUG && !isHighFrequencySseEvent(event.event)) {
                Log.d(TAG, "Event: ${event.event::class.simpleName}")
            }
            // Downstream failure/cancellation is not a parse error and must terminate the stream.
            emitEvent(event)
        }
        return 1
    }

    /**
     * Parse SSE event from raw JSON.
     * Global endpoint wraps events: {directory, payload: {type, properties}}
     * Per-instance endpoint sends directly: {type, properties}
     */
    internal fun parseEvent(
        data: String,
        toolNames: MutableMap<String, String> = mutableMapOf(),
    ): ScopedSseEvent? {
        val root = json.parseToJsonElement(data).jsonObject

        val payload = root["payload"]?.jsonObject ?: root
        val type = payload["type"]?.jsonPrimitive?.content ?: return null
        val properties = sseEventData(payload)
        val location = payload["location"] as? JsonObject
        val directory = location?.get("directory")?.jsonPrimitive?.contentOrNull
            ?: root["directory"]?.jsonPrimitive?.contentOrNull
        val workspace = location?.get("workspaceID")?.jsonPrimitive?.contentOrNull
            ?: root["workspace"]?.jsonPrimitive?.contentOrNull

        return ScopedSseEvent(
            event = (if (payload["data"] is JsonObject && payload["properties"] == null) {
                parseV2SseEvent(payload, json, toolNames)
            } else null) ?: parseEventByType(
                type,
                properties,
                directory,
                workspace,
            ) ?: return null,
            directory = directory,
            projectId = properties["projectID"]?.jsonPrimitive?.contentOrNull
                ?: root["project"]?.jsonPrimitive?.contentOrNull,
            workspaceId = workspace,
            eventId = payload["id"]?.jsonPrimitive?.contentOrNull,
            durableSeq = payload["durable"]?.jsonObject?.get("seq")?.jsonPrimitive?.longOrNull,
        )
    }

    private fun parseEventByType(
        type: String,
        props: JsonObject,
        envelopeDirectory: String? = null,
        envelopeWorkspace: String? = null,
    ): SseEvent? {
        return try {
            when (type) {
                "config.updated" -> SseEvent.ServerCatalogChanged
                "server.connected" -> SseEvent.ServerConnected
                "server.heartbeat" -> SseEvent.ServerHeartbeat
                "server.instance.disposed" -> SseEvent.ServerInstanceDisposed(
                    directory = props.str("directory").ifBlank { envelopeDirectory.orEmpty() },
                )
                "global.disposed" -> SseEvent.GlobalDisposed
                "workspace.status" -> SseEvent.WorkspaceStatus(
                    workspaceId = props.str("workspaceID"),
                    status = props.str("status"),
                )
                "workspace.ready" -> SseEvent.WorkspaceReady(envelopeWorkspace, props.str("name"))
                "workspace.failed" -> SseEvent.WorkspaceFailed(envelopeWorkspace, props.str("message"))
                "worktree.ready" -> SseEvent.WorktreeReady(
                    directory = envelopeDirectory,
                    name = props.str("name"),
                    branch = props["branch"]?.jsonPrimitive?.contentOrNull,
                )
                "worktree.failed" -> SseEvent.WorktreeFailed(envelopeDirectory, props.str("message"))

                "session.next.prompt.admitted" -> SseEvent.PromptAdmitted(
                    sessionId = props.str("sessionID"),
                    messageId = props.str("messageID"),
                    delivery = props.str("delivery"),
                    prompt = props["prompt"],
                    timestamp = props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.prompted" -> SseEvent.Prompted(
                    sessionId = props.str("sessionID"),
                    messageId = props.str("messageID"),
                    delivery = props.str("delivery"),
                    prompt = props["prompt"],
                    timestamp = props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.step.started" -> SseEvent.NextStepStarted(
                    sessionId = props.str("sessionID"),
                    assistantMessageId = props.str("assistantMessageID"),
                    agent = props.str("agent"),
                    model = props["model"] ?: JsonObject(emptyMap()),
                    timestamp = props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.step.ended" -> SseEvent.NextStepEnded(
                    sessionId = props.str("sessionID"),
                    assistantMessageId = props.str("assistantMessageID"),
                    finish = props.str("finish"),
                    cost = props["cost"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    tokens = props["tokens"] ?: JsonObject(emptyMap()),
                    timestamp = props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.step.failed" -> SseEvent.NextStepFailed(
                    props.str("sessionID"), props.str("assistantMessageID"),
                    props["error"] ?: JsonObject(emptyMap()), props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.agent.switched" -> SseEvent.NextAgentSwitched(
                    props.str("sessionID"), props.str("messageID"), props.str("agent"),
                )
                "session.next.model.switched" -> SseEvent.NextModelSwitched(
                    props.str("sessionID"), props.str("messageID"), props["model"] ?: JsonObject(emptyMap()),
                )
                "session.next.context.updated" -> SseEvent.NextContextUpdated(
                    props.str("sessionID"), props.str("messageID"), props.str("text"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.synthetic" -> SseEvent.NextSynthetic(
                    props.str("sessionID"), props.str("messageID"), props.str("text"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.shell.started" -> SseEvent.NextShellStarted(
                    props.str("sessionID"), props.str("messageID"), props.str("callID"), props.str("command"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.shell.ended" -> SseEvent.NextShellEnded(
                    props.str("sessionID"), props.str("callID"), props.str("output"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.text.started" -> SseEvent.NextTextStarted(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("textID"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.text.delta" -> SseEvent.NextTextDelta(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("textID"), props.str("delta"),
                )
                "session.next.text.ended" -> SseEvent.NextTextEnded(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("textID"), props.str("text"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.reasoning.started" -> SseEvent.NextReasoningStarted(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("reasoningID"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.reasoning.delta" -> SseEvent.NextReasoningDelta(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("reasoningID"), props.str("delta"),
                )
                "session.next.reasoning.ended" -> SseEvent.NextReasoningEnded(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("reasoningID"), props.str("text"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.tool.input.started" -> SseEvent.NextToolInputStarted(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("callID"), props.str("name"),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.tool.input.delta" -> SseEvent.NextToolInputDelta(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("callID"), props.str("delta"),
                )
                "session.next.tool.input.ended" -> SseEvent.NextToolInputEnded(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("callID"), props.str("text"),
                )
                "session.next.tool.called" -> SseEvent.NextToolCalled(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("callID"), props.str("tool"),
                    props["input"] ?: JsonObject(emptyMap()), props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.tool.progress" -> SseEvent.NextToolProgress(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("callID"),
                    props["structured"] ?: JsonObject(emptyMap()), props["content"] ?: JsonArray(emptyList()),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.tool.success" -> SseEvent.NextToolSuccess(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("callID"),
                    props["structured"] ?: JsonObject(emptyMap()), props["content"] ?: JsonArray(emptyList()),
                    props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                "session.next.tool.failed" -> SseEvent.NextToolFailed(
                    props.str("sessionID"), props.str("assistantMessageID"), props.str("callID"),
                    props["error"] ?: JsonObject(emptyMap()), props["timestamp"]?.jsonPrimitive?.longOrNull ?: 0,
                )

                "session.status" -> {
                    val sessionId = props.str("sessionID")
                    val statusObj = props["status"]?.jsonObject
                    val statusType = statusObj?.get("type")?.jsonPrimitive?.content ?: "idle"

                    val status = when (statusType) {
                        "idle" -> SessionStatus.Idle
                        "busy" -> SessionStatus.Busy
                        "retry" -> SessionStatus.Retry(
                            attempt = statusObj?.get("attempt")?.jsonPrimitive?.int ?: 0,
                            message = statusObj?.get("message")?.jsonPrimitive?.content ?: "",
                            next = statusObj?.get("next")?.jsonPrimitive?.long ?: 0
                        )
                        else -> SessionStatus.Idle
                    }

                    SseEvent.SessionStatus(sessionId = sessionId, status = status)
                }

                "session.idle" -> {
                    val sessionId = props.str("sessionID")
                    SseEvent.SessionIdle(sessionId = sessionId)
                }

                "session.compacted" -> SseEvent.SessionCompacted(props.str("sessionID"))

                "session.created" -> {
                    val infoObj = props["info"]?.jsonObject ?: props
                    val info = json.decodeFromJsonElement<Session>(infoObj)
                    SseEvent.SessionCreated(info)
                }

                "session.updated" -> {
                    val infoObj = props["info"]?.jsonObject ?: props
                    val info = json.decodeFromJsonElement<Session>(infoObj)
                    SseEvent.SessionUpdated(info)
                }

                "session.deleted" -> {
                    val infoObj = props["info"]?.jsonObject ?: props
                    val info = json.decodeFromJsonElement<Session>(infoObj)
                    SseEvent.SessionDeleted(info)
                }

                "session.error" -> {
                    parseSessionError(props, json)
                }

                "session.diff" -> {
                    val sessionId = props.str("sessionID")
                    val diffArr = props["diff"]?.jsonArray
                    val diffs = diffArr?.map { json.decodeFromJsonElement<FileDiff>(it) } ?: emptyList()
                    SseEvent.SessionDiff(sessionId = sessionId, diff = diffs)
                }

                "message.updated" -> {
                    val infoObj = props["info"]?.jsonObject ?: return null
                    val message = parseMessage(infoObj) ?: return null
                    SseEvent.MessageUpdated(info = message)
                }

                "message.removed" -> {
                    val sessionId = props.str("sessionID")
                    val messageId = props.str("messageID")
                    SseEvent.MessageRemoved(sessionId = sessionId, messageId = messageId)
                }

                "message.part.updated" -> {
                    val partObj = props["part"]?.jsonObject ?: return null
                    val part = parsePart(partObj) ?: return null
                    SseEvent.MessagePartUpdated(part = part)
                }

                "message.part.delta" -> {
                    val sessionId = props.str("sessionID")
                    val messageId = props.str("messageID")
                    val partId = props.str("partID")
                    val field = props.str("field", "text")
                    val delta = props.str("delta")
                    SseEvent.MessagePartDelta(
                        sessionId = sessionId,
                        messageId = messageId,
                        partId = partId,
                        field = field,
                        delta = delta
                    )
                }

                "message.part.removed" -> {
                    val sessionId = props.str("sessionID")
                    val messageId = props.str("messageID")
                    val partId = props.str("partID")
                    SseEvent.MessagePartRemoved(
                        sessionId = sessionId,
                        messageId = messageId,
                        partId = partId
                    )
                }

                "permission.asked" -> {
                    val id = props.str("id")
                    val sessionId = props.str("sessionID")
                    val permission = props.str("permission")
                    val patterns = props["patterns"]?.jsonArray
                        ?.map { it.jsonPrimitive.content } ?: emptyList()
                    val always = props["always"]?.jsonArray
                        ?.map { it.jsonPrimitive.content } ?: emptyList()
                    val metadata = props["metadata"]?.jsonObject?.let {
                        it.mapValues { (_, v) -> v }
                    }
                    val toolRef = props["tool"]?.jsonObject?.let { toolObj ->
                        ToolRef(
                            messageId = toolObj.str("messageID"),
                            callId = toolObj.str("callID")
                        )
                    }

                    Log.i(TAG, "Permission asked: $permission for session $sessionId")
                    SseEvent.PermissionAsked(
                        id = id,
                        sessionId = sessionId,
                        permission = permission,
                        patterns = patterns,
                        always = always,
                        metadata = metadata,
                        tool = toolRef
                    )
                }

                "permission.replied" -> {
                    val sessionId = props.str("sessionID")
                    val requestId = props.str("requestID")
                    SseEvent.PermissionReplied(sessionId = sessionId, requestId = requestId)
                }

                "question.asked" -> {
                    val id = props.str("id")
                    val sessionId = props.str("sessionID")
                    val toolRef = props["tool"]?.jsonObject?.let { toolObj ->
                        ToolRef(
                            messageId = toolObj.str("messageID"),
                            callId = toolObj.str("callID")
                        )
                    }
                    val questionsArr = props["questions"]?.jsonArray
                    val questions = questionsArr?.map { qElement ->
                        val qObj = qElement.jsonObject
                        val optionsArr = qObj["options"]?.jsonArray ?: JsonArray(emptyList())
                        val options = optionsArr.map { oElement ->
                            val oObj = oElement.jsonObject
                            SseEvent.QuestionAsked.Option(
                                label = oObj.str("label"),
                                description = oObj.str("description")
                            )
                        }
                        SseEvent.QuestionAsked.Question(
                            header = qObj.str("header"),
                            question = qObj.str("question"),
                            multiple = qObj["multiple"]?.jsonPrimitive?.booleanOrNull ?: false,
                            custom = qObj["custom"]?.jsonPrimitive?.booleanOrNull ?: true,
                            options = options
                        )
                    } ?: emptyList()
                    Log.i(
                        TAG,
                        "Question asked: session=$sessionId request=$id questions=${questions.size}",
                    )
                    SseEvent.QuestionAsked(
                        id = id,
                        sessionId = sessionId,
                        questions = questions,
                        tool = toolRef
                    )
                }

                "question.replied" -> {
                    val sessionId = props.str("sessionID")
                    val requestId = props.str("requestID")
                    SseEvent.QuestionReplied(sessionId = sessionId, requestId = requestId)
                }

                "question.rejected" -> {
                    val sessionId = props.str("sessionID")
                    val requestId = props.str("requestID")
                    SseEvent.QuestionRejected(sessionId = sessionId, requestId = requestId)
                }

                "todo.updated" -> {
                    val sessionId = props.str("sessionID")
                    val todosArr = props["todos"]?.jsonArray
                    val todos = todosArr?.map { tElement ->
                        val tObj = tElement.jsonObject
                        SseEvent.TodoUpdated.Todo(
                            content = tObj.str("content"),
                            status = tObj.str("status", "pending"),
                            priority = tObj.str("priority", "medium")
                        )
                    } ?: emptyList()
                    SseEvent.TodoUpdated(sessionId = sessionId, todos = todos)
                }

                "vcs.branch.updated" -> {
                    val branch = props.str("branch")
                    SseEvent.VcsBranchUpdated(branch = branch)
                }

                "lsp.updated" -> SseEvent.LspUpdated

                "project.updated" -> {
                    val infoObj = props["info"]?.jsonObject ?: props
                    val info = json.decodeFromJsonElement<Project>(infoObj)
                    SseEvent.ProjectUpdated(info)
                }

                "sync", "pty.updated" -> null

                else -> {
                    if (BuildConfig.DEBUG) Log.d(TAG, "Unhandled event: $type")
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse $type: ${e.message}", e)
            null
        }
    }

    // ============ Message Parsing ============

    /**
     * Parse a Message from JSON, dispatching on "role" field.
     */
    private fun parseMessage(obj: JsonObject): Message? {
        val role = obj["role"]?.jsonPrimitive?.content ?: return null
        return when (role) {
            "user" -> json.decodeFromJsonElement<Message.User>(obj)
            "assistant" -> json.decodeFromJsonElement<Message.Assistant>(obj)
            else -> {
                Log.w(TAG, "Unknown message role: $role")
                null
            }
        }
    }

    /**
     * Parse a Part from JSON, dispatching on "type" field.
     */
    private fun parsePart(obj: JsonObject): Part? {
        val type = obj["type"]?.jsonPrimitive?.content ?: return null
        return try {
            when (type) {
                "text" -> json.decodeFromJsonElement<Part.Text>(obj)
                "reasoning" -> json.decodeFromJsonElement<Part.Reasoning>(obj)
                "tool" -> json.decodeFromJsonElement<Part.Tool>(obj)
                "step-start" -> json.decodeFromJsonElement<Part.StepStart>(obj)
                "step-finish" -> json.decodeFromJsonElement<Part.StepFinish>(obj)
                "file" -> json.decodeFromJsonElement<Part.File>(obj)
                "snapshot" -> json.decodeFromJsonElement<Part.Snapshot>(obj)
                "patch" -> json.decodeFromJsonElement<Part.Patch>(obj)
                "subtask" -> json.decodeFromJsonElement<Part.Subtask>(obj)
                "compaction" -> json.decodeFromJsonElement<Part.Compaction>(obj)
                "retry" -> json.decodeFromJsonElement<Part.Retry>(obj)
                "agent" -> json.decodeFromJsonElement<Part.Agent>(obj)
                else -> {
                    Log.w(TAG, "Unknown part type: $type")
                    // Return an Unknown part so it's at least tracked
                    Part.Unknown(
                        id = obj.str("id"),
                        sessionId = obj.str("sessionID"),
                        messageId = obj.str("messageID")
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse part type=$type: ${e.message}", e)
            null
        }
    }

    // ============ Helpers ============

    /** Safe string extraction with default. */
    private fun JsonObject.str(key: String, default: String = ""): String =
        this[key]?.jsonPrimitive?.content ?: default
}

internal data class SseWireFrame(
    val data: String,
    val eventType: String,
    val lastEventId: String,
    val retryMillis: Long?,
)

/**
 * Owns the response body until EOF, cancellation or failure. Reads bytes, never Ktor lines:
 * a UTF-8 code point may span any number of network reads. Decode only complete lines.
 *
 * The budget counts UTF-8 wire bytes, including comments, unknown fields and line endings,
 * excluding the terminating blank line. A cap failure is terminal, not a skipped event:
 * continuing could leave the reducer silently missing an authoritative state update, while
 * automatic reconnect can replay the same oversized snapshot forever. Manual reconnect
 * starts a fresh parser after the server payload has been reduced / the client updated.
 */
internal suspend fun readSseFrames(
    channel: ByteReadChannel,
    maxFrameBytes: Int = MAX_GLOBAL_SSE_FRAME_BYTES,
    readTimeoutMillis: Long = HEARTBEAT_TIMEOUT_MS,
    onFrame: suspend (SseWireFrame) -> Unit,
) {
    require(maxFrameBytes > 0)
    val parser = SseByteFrameParser(maxFrameBytes)
    val bytes = ByteArray(8192)
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            // Idle timeout is refreshed by incoming bytes, including long lines/comments.
            val count = withTimeoutOrNull(readTimeoutMillis) { channel.readAvailable(bytes) }
                ?: throw SseConnectionException("SSE stream timed out waiting for bytes")
            if (count == -1) break
            parser.accept(bytes, count, onFrame)
        }
        // SSE dispatch requires a blank line. Never parse a truncated JSON event at EOF.
    } finally {
        channel.cancel()
    }
}

private class SseByteFrameParser(private val maxFrameBytes: Int) {
    private val line = ByteArrayOutputStream(minOf(4096, maxFrameBytes))
    private val data = StringBuilder()
    private var hasData = false
    private var eventType = ""
    private var lastEventId = ""
    private var retryMillis: Long? = null
    private var frameBytes = 0
    private var firstLine = true
    private var skipLf = false
    private var countSkippedLf = false

    suspend fun accept(bytes: ByteArray, count: Int, onFrame: suspend (SseWireFrame) -> Unit) {
        for (index in 0 until count) {
            val byte = bytes[index].toInt() and 0xff
            if (skipLf) {
                skipLf = false
                if (byte == 10) {
                    if (countSkippedLf) countByte()
                    continue
                }
            }
            if (byte == 13 || byte == 10) {
                val blank = line.size() == 0
                skipLf = byte == 13
                countSkippedLf = !blank
                if (blank) {
                    val frame = if (hasData) {
                        // Each data field appends one LF; dispatch removes only the last LF.
                        SseWireFrame(
                            data = data.substring(0, data.length - 1),
                            eventType = eventType.ifEmpty { "message" },
                            lastEventId = lastEventId,
                            retryMillis = retryMillis,
                        )
                    } else null
                    data.setLength(0)
                    hasData = false
                    eventType = ""
                    frameBytes = 0
                    if (frame != null) onFrame(frame)
                } else {
                    countByte()
                    val text = line.toString("UTF-8")
                    acceptLine(if (firstLine) text.removePrefix("\uFEFF") else text)
                    line.reset()
                }
                firstLine = false
            } else {
                countByte()
                line.write(byte)
            }
        }
    }

    private fun countByte() {
        if (frameBytes == maxFrameBytes) {
            throw SseConnectionException(
                "SSE frame exceeds the $maxFrameBytes-byte safety limit. " +
                    "Automatic reconnect stopped to avoid repeating the same oversized event. " +
                    "Reduce server event/tool/attachment payloads or update the client, then reconnect manually.",
                retryable = false,
            )
        }
        frameBytes++
    }

    private fun acceptLine(text: String) {
        if (text.startsWith(':')) return
        val separator = text.indexOf(':')
        val field = if (separator < 0) text else text.substring(0, separator)
        var value = if (separator < 0) "" else text.substring(separator + 1)
        if (value.startsWith(' ')) value = value.substring(1)
        when (field) {
            "data" -> {
                data.append(value).append('\n')
                hasData = true
            }
            "event" -> eventType = value
            "id" -> if ('\u0000' !in value) lastEventId = value
            "retry" -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
                value.toLongOrNull()?.let { retryMillis = it }
            }
        }
    }
}

internal fun sseEventPath(protocol: ServerProtocol): String = when (protocol) {
    ServerProtocol.V1 -> "/global/event"
    ServerProtocol.V2 -> "/api/event"
}

/** Adapts the released v2 event contract to the reducer's stable internal events. */
internal fun parseV2SseEvent(
    payload: JsonObject,
    json: Json,
    toolNames: MutableMap<String, String> = mutableMapOf(),
): SseEvent? {
    val type = payload["type"]?.jsonPrimitive?.contentOrNull ?: return null
    val data = payload["data"] as? JsonObject ?: return null
    fun str(key: String) = data[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    fun obj(key: String) = data[key] as? JsonObject ?: JsonObject(emptyMap())
    val sessionId = str("sessionID")
    val messageId = str("assistantMessageID")
    val timestamp = data["started"]?.jsonPrimitive?.longOrNull
        ?: payload["created"]?.jsonPrimitive?.longOrNull ?: 0L
    val ordinal = data["ordinal"]?.jsonPrimitive?.intOrNull ?: 0
    val textId = "$messageId:text:$ordinal"
    val reasoningId = "$messageId:reasoning:$ordinal"
    val callId = str("id")
    val toolKey = "$sessionId:$messageId:$callId"
    return when (type) {
        "config.updated", "credential.updated", "credential.switched", "integration.updated", "wellknown.updated",
        "provider.updated", "model.updated", "agent.updated", "command.updated", "skill.updated", "plugin.updated",
        "websearch.updated" -> SseEvent.ServerCatalogChanged
        "artifact.updated" -> SseEvent.ArtifactsChanged((payload["location"] as? JsonObject)?.get("directory")?.jsonPrimitive?.contentOrNull)
        "rpc.opencode.goal.changed" -> SseEvent.SessionDetailsChanged(sessionId)
        "reference.updated" -> SseEvent.SessionDetailsChanged(null)
        "shell.created", "shell.exited", "shell.deleted" -> SseEvent.SessionDetailsChanged(null)
        "experimental.job.updated" -> {
            val info = obj("info")
            fun text(key: String) = (info[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?.takeIf { it.isNotBlank() }
            val kind = text("kind")
            val shell = kind == "shell"
            val id = text("id")
            val jobSession = text("sessionID")
            val owner = if (kind == "subagent") text("childSessionID") else jobSession
            val started = ((info["time"] as? JsonObject)?.get("started") as? JsonPrimitive)
                ?.takeUnless { it.isString }?.longOrNull
            if (kind in familyBackgroundJobKinds && text("status") in setOf("completed", "error", "cancelled") &&
                id != null && owner != null && started != null
            ) SseEvent.BackgroundJobEnded(BackgroundJobRun(id, owner, started), shell)
            else if (kind in familyBackgroundJobKinds && text("status") == "running" && jobSession != null)
                SseEvent.BackgroundJobRunning(jobSession, shell)
            else if (shell) SseEvent.SessionDetailsChanged(null) else null
        }
        "server.connected" -> SseEvent.ServerConnected
        "filesystem.changed" -> SseEvent.FileSystemChanged(
            (payload["location"] as? JsonObject)?.get("directory")?.jsonPrimitive?.contentOrNull.orEmpty(),
            str("file"), str("event"),
        )
        "location.shutdown" -> SseEvent.ServerInstanceDisposed(
            (payload["location"] as? JsonObject)?.get("directory")?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
        "session.created" -> {
            val info = JsonObject(data + mapOf(
                "id" to JsonPrimitive(sessionId),
                "created" to JsonPrimitive(timestamp),
            ))
            SseEvent.SessionCreated(V2Protocol.session(json, info).copy(
                agent = data["agent"]?.jsonPrimitive?.contentOrNull,
                model = (data["model"] as? JsonObject)?.let { json.decodeFromJsonElement<Session.Model>(it) },
            ))
        }
        "session.deleted" -> SseEvent.SessionDeleted(V2Protocol.session(json,
            JsonObject(data + mapOf("id" to JsonPrimitive(sessionId), "created" to JsonPrimitive(timestamp))),
        ))
        "session.renamed" -> SseEvent.SessionRenamed(sessionId, str("title"), timestamp)
        "session.metadata.updated" -> {
            if (sessionId.isBlank()) return null
            val metadata = data["metadata"] as? JsonObject ?: return null
            SseEvent.SessionMetadataUpdated(sessionId,
                dev.minios.ocremote.domain.model.SessionMetadata.fromJson(metadata), timestamp)
        }
        "session.skill.activated" -> {
            val eventId = payload["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val message = JsonObject(data + mapOf(
                "id" to JsonPrimitive(eventId.replaceFirst(Regex("^evt_"), "msg_")),
                "type" to JsonPrimitive("skill"), "skill" to JsonPrimitive(str("id")),
                "time" to buildJsonObject { put("created", timestamp) },
            ))
            V2Protocol.message(json, message, sessionId)?.let { SseEvent.SkillActivated(it) }
        }
        "session.archived", "session.unarchived" -> SseEvent.SessionArchiveChanged(sessionId, type == "session.archived", timestamp)
        "persistent-pty.added", "persistent-pty.removed", "persistent-pty.updated" ->
            SseEvent.PersistentTerminalsChanged(sessionId)
        "session.agent.selected" -> SseEvent.SessionAgentSelected(sessionId, str("agent"), timestamp)
        "session.model.selected" -> SseEvent.SessionModelSelected(
            sessionId, json.decodeFromJsonElement<Session.Model>(obj("model")), timestamp,
        )
        "session.revert.staged" -> SseEvent.SessionRevertStaged(
            sessionId, json.decodeFromJsonElement<Session.Revert>(obj("revert")), timestamp,
        )
        "session.revert.cleared" -> SseEvent.SessionRevertCleared(sessionId, timestamp)
        "session.revert.committed" -> SseEvent.SessionRevertCommitted(sessionId, str("to"), timestamp)
        "session.moved" -> SseEvent.SessionMoved(
            sessionId,
            obj("location")["directory"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            obj("location")["workspaceID"]?.jsonPrimitive?.contentOrNull,
            str("projectID"),
            timestamp,
        )
        "session.status" -> SseEvent.SessionStatus(sessionId, V2Protocol.sessionStatus(obj("status")))
        "session.execution.started" -> SseEvent.SessionStatus(sessionId, SessionStatus.Busy, timestamp)
        "session.execution.succeeded" -> SseEvent.SessionIdle(sessionId, "succeeded", timestamp)
        "session.execution.interrupted" -> SseEvent.SessionIdle(sessionId, "interrupted", timestamp)
        "session.idle" -> SseEvent.SessionIdle(sessionId)
        "session.execution.failed" -> parseSessionError(data, json).copy(timestamp = timestamp)
        "session.retry.scheduled" -> SseEvent.SessionStatus(sessionId, SessionStatus.Retry(
            attempt = data["attempt"]?.jsonPrimitive?.intOrNull ?: 0,
            message = obj("error")["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            next = data["at"]?.jsonPrimitive?.longOrNull ?: 0,
        ))
        "session.compaction.ended" -> SseEvent.SessionCompacted(sessionId)
        "session.shell.started" -> {
            val shell = obj("shell")
            val eventId = payload["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            SseEvent.NextShellStarted(
                sessionId = sessionId,
                messageId = eventId.replaceFirst(Regex("^evt_"), "msg_"),
                callId = shell["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                command = shell["command"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                timestamp = timestamp,
                standalone = true,
                metadata = JsonObject(shell.filterKeys { it in setOf("status", "exit") }),
            )
        }
        "session.shell.ended" -> {
            val shell = obj("shell")
            SseEvent.NextShellEnded(
                sessionId, shell["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                obj("output")["output"]?.jsonPrimitive?.contentOrNull.orEmpty(), timestamp,
                metadata = JsonObject(shell.filterKeys { it in setOf("status", "exit") } +
                    mapOf("output" to obj("output"))),
            )
        }
        "session.message.content.updated" -> {
            val info = JsonObject(data + mapOf("id" to JsonPrimitive(str("messageID")),
                "type" to JsonPrimitive("assistant")))
            val message = V2Protocol.message(json, info, sessionId) ?: return null
            SseEvent.MessageContentUpdated(sessionId, message.info.id, message.parts)
        }
        "session.step.started" -> {
            val model = obj("model")
            SseEvent.NextStepStarted(sessionId, messageId, str("agent"),
                JsonObject(model + mapOf("modelID" to (model["id"] ?: JsonPrimitive("")))), timestamp)
        }
        "session.step.ended" -> SseEvent.NextStepEnded(
            sessionId, messageId, str("finish"), data["cost"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            obj("tokens"), timestamp,
        )
        "session.step.failed" -> {
            val error = obj("error")
            SseEvent.NextStepFailed(sessionId, messageId, buildJsonObject {
                put("name", error["type"] ?: JsonPrimitive("Error"))
                put("data", error)
            }, timestamp)
        }
        "session.text.started" -> SseEvent.NextTextStarted(sessionId, messageId, textId, timestamp)
        "session.text.delta" -> SseEvent.NextTextDelta(sessionId, messageId, textId, str("delta"))
        "session.text.ended" -> SseEvent.NextTextEnded(sessionId, messageId, textId, str("text"), timestamp)
        "session.reasoning.started" -> SseEvent.NextReasoningStarted(sessionId, messageId, reasoningId, timestamp)
        "session.reasoning.delta" -> SseEvent.NextReasoningDelta(sessionId, messageId, reasoningId, str("delta"))
        "session.reasoning.ended" -> SseEvent.NextReasoningEnded(sessionId, messageId, reasoningId, str("text"), timestamp)
        "session.tool.input.started" -> {
            toolNames[toolKey] = str("name")
            SseEvent.NextToolInputStarted(sessionId, messageId, callId, str("name"), timestamp)
        }
        "session.tool.input.delta" -> SseEvent.NextToolInputDelta(sessionId, messageId, callId, str("delta"))
        "session.tool.input.ended" -> SseEvent.NextToolInputEnded(sessionId, messageId, callId, str("text"))
        "session.tool.called" -> SseEvent.NextToolCalled(
            sessionId, messageId, callId, toolNames[toolKey].orEmpty(), obj("input"), timestamp,
        )
        "session.tool.progress" -> SseEvent.NextToolProgress(
            sessionId, messageId, callId, obj("metadata"), JsonArray(emptyList()), timestamp,
        )
        "session.tool.success" -> {
            toolNames.remove(toolKey)
            SseEvent.NextToolSuccess(sessionId, messageId, callId, obj("metadata"),
                data["content"] ?: JsonArray(emptyList()), timestamp)
        }
        "session.tool.failed" -> {
            toolNames.remove(toolKey)
            SseEvent.NextToolFailed(sessionId, messageId, callId, obj("error"), timestamp,
                structured = data["metadata"], content = data["content"])
        }
        "session.inbox.enqueued" -> {
            val item = obj("item")
            SseEvent.PromptEnqueued(sessionId, str("inboxID"),
                item["delivery"]?.jsonPrimitive?.contentOrNull.orEmpty(), item["payload"], timestamp,
                item["type"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
        "session.inbox.delivered" -> SseEvent.PromptDelivered(sessionId, str("inboxID"))
        "session.inbox.cancelled" -> SseEvent.PromptCancelled(sessionId, str("inboxID"))
        "session.inbox.delivery.changed" -> SseEvent.InboxDeliveryChanged(sessionId, str("inboxID"), str("delivery"))
        "permission.asked" -> V2Protocol.permission(json, data).let { request ->
            SseEvent.PermissionAsked(request.id, request.sessionId, request.permission, request.patterns,
                request.metadata, request.always, request.tool)
        }
        "permission.replied" -> SseEvent.PermissionReplied(sessionId, str("requestID"))
        "form.created" -> V2Protocol.question(json, obj("form"))?.let { request ->
            SseEvent.QuestionAsked(request.id, request.sessionId, request.questions.map { question ->
                SseEvent.QuestionAsked.Question(question.header, question.question, question.multiple,
                    question.custom, question.options.map { SseEvent.QuestionAsked.Option(it.label, it.description, it.value) },
                    question.key)
            }, request.tool, request.nativeForm)
        }
        "form.replied" -> SseEvent.QuestionReplied(sessionId, callId)
        "form.cancelled" -> SseEvent.QuestionRejected(sessionId, callId)
        else -> null
    }
}

internal fun parseSessionError(props: JsonObject, json: Json): SseEvent.SessionError {
    val sessionId = props["sessionID"]?.jsonPrimitive?.contentOrNull
    val error = when (val value = props["error"]) {
        is JsonObject -> if (value["name"] == null && value["message"] != null) {
            Message.Assistant.ErrorInfo(
                name = value["type"]?.jsonPrimitive?.contentOrNull ?: "Error",
                data = value,
            )
        } else json.decodeFromJsonElement<Message.Assistant.ErrorInfo>(value)
        is JsonPrimitive -> Message.Assistant.ErrorInfo(name = value.content)
        else -> Message.Assistant.ErrorInfo(name = "Unknown error")
    }
    return SseEvent.SessionError(sessionId = sessionId, error = error)
}

/** Thrown when SSE returns 401 */
class SseAuthException(message: String) : Exception(message)

/** Thrown for SSE transport and HTTP failures. */
class SseConnectionException(
    message: String,
    val retryable: Boolean = true,
) : Exception(message)
