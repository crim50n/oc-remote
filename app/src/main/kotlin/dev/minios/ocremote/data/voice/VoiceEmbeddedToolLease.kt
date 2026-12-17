package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean

/** Executes embedded Responses tools with the same native authority as the legacy assistant. */
internal class VoiceEmbeddedToolLease(
    private val current: () -> Boolean,
    private val nativeTool: suspend (String, JsonObject) -> String,
    private val submitOriginal: (suspend (String) -> String)? = null,
    private val context: () -> JsonObject = { buildJsonObject {} },
    val backgroundNotices: Flow<VoiceBackgroundTaskNotice> = emptyFlow(),
    private val release: suspend () -> Unit = {},
    private val useOriginalReader: Boolean = true,
    val definitions: JsonArray = JsonArray(VoiceAssistantProtocol.tools),
) {
    private class Request(val input: VoiceReasoningInput) {
        val lock = Mutex()
        var tools = 0
        var submitted = false
    }

    private val closed = AtomicBoolean()
    private val requestLock = Any()
    // Keep spent requests until End. Eviction would let a repeated provider request admit twice.
    private val requests = linkedMapOf<String, Request>()

    fun instructions(): String = POLICY + "\n\nCurrent call authority and app view: \n" + context()

    suspend fun execute(name: String, args: JsonObject, input: VoiceReasoningInput): String {
        if (closed.get() || !current()) return VoiceAssistantProtocol.error("call_closed")
        val id = input.requestId?.takeIf { value ->
            value.length in 1..256 && value.none(Char::isISOControl)
        }
        val mutating = name !in READ_ONLY_TOOLS
        if (mutating && (id == null || !validVoiceText(input.utterance)))
            return VoiceAssistantProtocol.error("user_request_context_required")
        val state = if (id == null) Request(input) else synchronized(requestLock) {
            if (closed.get()) return VoiceAssistantProtocol.error("call_closed")
            requests[id] ?: run {
                if (requests.size >= MAX_REQUESTS) return VoiceAssistantProtocol.error("request_capacity")
                Request(input).also { requests[id] = it }
            }
        }
        val request = id ?: VoiceRouteTrace.newRequestId()
        return state.lock.withLock {
            if (closed.get() || !current()) return@withLock VoiceAssistantProtocol.error("call_closed")
            if (state.input.utterance != input.utterance || state.input.typed != input.typed)
                return@withLock VoiceAssistantProtocol.error("request_context_changed")
            if (++state.tools > MAX_TOOLS) return@withLock VoiceAssistantProtocol.error("capacity")
            val admissionCurrent = {
                !closed.get() && current() && state.input.admissionCurrent() && input.admissionCurrent()
            }
            withContext(VoiceRouteContext(request) + VoiceAdmissionContext(admissionCurrent)) {
                VoiceRouteTrace.record(VoiceRouteStage.MODEL_TOOL_SELECTED, VoiceRouteOutcome.ACCEPTED,
                    request = request, tool = name)
                val arguments = try {
                    VoiceAssistantProtocol.normalizedEmbeddedArguments(name, args, useOriginalReader).also {
                        VoiceAssistantProtocol.validate(name, it)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val reason = (e as? VoiceToolArgumentFailure)?.reason
                    VoiceRouteTrace.record(VoiceRouteStage.TOOL_REJECTED, VoiceRouteOutcome.REJECTED,
                        request = request, tool = name, argumentReason = reason)
                    return@withContext VoiceAssistantProtocol.argumentError(reason)
                }
                when {
                    mutating && !admissionCurrent() ->
                        return@withContext VoiceAssistantProtocol.error("new_input_before_admission")
                    name == "end_call" && !VoiceAssistantProtocol.explicitlyEndsCall(input.utterance) ->
                        return@withContext VoiceAssistantProtocol.error("explicit_end_request_required")
                    name == "send_call_log" && !VoiceAssistantProtocol.explicitlyRequestsCallLog(input.utterance) ->
                        return@withContext VoiceAssistantProtocol.error("explicit_log_request_required")
                    codingSubmission(name, arguments) && state.submitted ->
                        return@withContext VoiceAssistantProtocol.error("one_coding_task_per_request")
                    name == "delegate" && VoiceAssistantProtocol.explicitlyOtherSession(input.utterance) ->
                        return@withContext VoiceAssistantProtocol.error("other_session_requires_send_message")
                    name == "delegate" && submitOriginal == null ->
                        return@withContext VoiceAssistantProtocol.error("explicit_session_required")
                }
                if (codingSubmission(name, arguments)) state.submitted = true
                VoiceRouteTrace.record(VoiceRouteStage.TOOL_STARTED, VoiceRouteOutcome.STARTED,
                    request = request, tool = name)
                try {
                    val result = if (name == "delegate")
                        requireNotNull(submitOriginal).invoke(arguments.getValue("text").jsonPrimitive.content)
                    else nativeTool(name, arguments)
                    if (result.length > VoiceAssistantProtocol.MAX_RESULT)
                        return@withContext VoiceAssistantProtocol.error("tool_result_too_large")
                    VoiceRouteTrace.record(VoiceRouteStage.TOOL_COMPLETED, VoiceRouteOutcome.COMPLETED,
                        request = request, tool = name)
                    result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VoiceDelegationFailure) {
                    VoiceRouteTrace.record(VoiceRouteStage.TOOL_COMPLETED, VoiceRouteOutcome.FAILED,
                        request = request, tool = name, reason = e.reason)
                    VoiceAssistantProtocol.error(e.reason.name.lowercase())
                } catch (e: Exception) {
                    VoiceRouteTrace.record(VoiceRouteStage.TOOL_COMPLETED, VoiceRouteOutcome.FAILED,
                        request = request, tool = name)
                    // Raw exception text can include API URLs, request bodies or credentials.
                    VoiceAssistantProtocol.error(if (mutating) "tool_failed" else "read_unavailable")
                }
            }
        }
    }

    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(requestLock) { requests.clear() }
        release()
    }

    companion object {
        private const val MAX_REQUESTS = 256
        private const val MAX_TOOLS = 32
        private val READ_ONLY_TOOLS = setOf("read_session", "session_status", "list_requests",
            "list_sessions", "search_sessions", "list_projects", "list_models", "list_queued",
            "list_servers", "local_runtime_status", "wait_for_session")
        private val POLICY = VoiceAssistantProtocol.POLICY
            .replace("You are the independently selected text assistant of a live voice conversation.",
                "You are the embedded Responses delegator of a GPT-Live voice conversation.")
            .replace("Global connection/runtime controls require application scope and an independent phone assistant.",
                "Global connection/runtime controls require application scope.")
            .replace(
                "Passing null\nidentifiers reads the ORIGINAL session at call start, not a different viewed session.",
                "An omitted read target uses the current view when available; use exact IDs for all writes.",
            ) + "\n\n" +
            """
When there is no linked original session, you can still manage existing OpenCode sessions.
Start with list_servers, then list_sessions or search_sessions to get exact IDs, and use those IDs
for status, history, navigation, or sending a task. Do not claim a session must be linked first.
The advertised tools and accessScope are the available capabilities, not the current screen.
If there is no default discovery server or the target is ambiguous, ask which server or session.
Use delegate only if it is advertised and the user intends the original linked session.
Use steer unless the user asks to queue the task.
""".trimIndent()

        private fun codingSubmission(name: String, args: JsonObject): Boolean =
            name in setOf("delegate", "send_message", "capture_app_screenshot") ||
                name == "create_session" && args["text"]?.takeUnless { it == JsonNull } != null

        suspend fun open(
            target: VoiceCodingTarget?,
            repository: V2VoiceDelegationRepository,
            json: Json,
            current: () -> Boolean,
            resolveTarget: (suspend () -> VoiceCodingTarget)? = null,
            codingCurrent: () -> Boolean = current,
            appLocation: () -> VoiceAppLocation? = { null },
            appTools: VoiceAppTools? = null,
            defaultServerId: String? = target?.serverId,
            callIdentity: VoiceCallIdentity? = null,
            originalSessionId: String? = target?.sessionId,
            endCall: () -> Boolean = { false },
            grant: VoiceAssistantGrant = defaultServerId?.let {
                VoiceAssistantGrant(VoiceAssistantScope.SERVER, it)
            } ?: VoiceAssistantGrant(VoiceAssistantScope.APPLICATION),
        ): VoiceEmbeddedToolLease {
            val tools = VoiceAssistantToolsLease.open(target, repository, json, current,
                resolveTarget, codingCurrent, appLocation, appTools, defaultServerId,
                callIdentity, originalSessionId, endCall, grant, embeddedSessionTools = true)
            val hasOriginal = target != null || resolveTarget != null
            val definitions = VoiceAssistantProtocol.tools.filter { tool ->
                when (tool.getValue("name").jsonPrimitive.content) {
                    "delegate" -> hasOriginal && appTools != null && callIdentity != null
                    "read_session", "session_status" -> hasOriginal || appTools != null
                    "end_call" -> true
                    else -> appTools != null
                }
            }
            return VoiceEmbeddedToolLease(current, tools::execute, tools.submitOriginal,
                tools::context, tools.backgroundNotices, tools::close, useOriginalReader = appTools == null,
                definitions = JsonArray(definitions))
        }
    }
}
