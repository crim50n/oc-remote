package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Call-owned native tool resources, independent of the model and its credentials. */
internal class VoiceAssistantToolsLease private constructor(
    private val executeNative: suspend (String, JsonObject) -> String,
    val submitOriginal: (suspend (String) -> String)?,
    val backgroundNotices: Flow<VoiceBackgroundTaskNotice>,
    private val captureInput: (VoiceReasoningInput) -> VoiceReasoningInput,
    private val currentContext: () -> JsonObject,
    private val release: suspend () -> Unit,
) {
    private val closed = AtomicBoolean()
    suspend fun execute(name: String, arguments: JsonObject): String {
        if (closed.get()) throw CancellationException("Voice tools ended")
        return executeNative(name, arguments)
    }
    fun contextualInput(input: VoiceReasoningInput): VoiceReasoningInput = captureInput(input)
    fun context(): JsonObject = currentContext()
    suspend fun close() {
        if (closed.compareAndSet(false, true)) release()
    }

    companion object {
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
            allowApplicationActions: Boolean = true,
            embeddedSessionTools: Boolean = false,
        ): VoiceAssistantToolsLease {
            if (!current()) throw CancellationException("Voice tools configuration changed")
            // LIVE's original delegate and all explicit session writes share one registry.
            // Each actual target still owns its audited bridge and immutable replay ledger.
            val originalServerId = target?.serverId ?: defaultServerId
            val originalTarget = AtomicReference<VoiceCodingTarget?>(target)
            fun viewed() = appLocation()?.let { scopedVoiceAppLocation(it, grant, codingCurrent()) }
            val discoveryTools = setOf("list_servers", "list_sessions", "search_sessions", "list_projects")
            val viewReadTools = setOf("read_session", "list_requests", "session_status")
            suspend fun soleDiscoveryServer(): String? {
                if (!embeddedSessionTools || defaultServerId != null || grant.serverId != null) return null
                return try {
                    withTimeoutOrNull(1_000) { appTools?.soleConnectedServer(grant) }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    dev.minios.ocremote.logging.AppLogger.w("Voice", "Voice discovery default unavailable")
                    null
                }
            }
            val discoveryServerIdAtStart = soleDiscoveryServer()
            val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            suspend fun resolveOriginal(): VoiceCodingTarget {
                if (!codingCurrent()) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                val selected = resolveTarget?.invoke() ?: originalTarget.get()?.let { captured ->
                    repository.select(captured.serverId, captured.connection, captured.directory, captured.sessionId)
                } ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
                // An explicit lazy resolver may be the only source of the original address.
                // Supplied launch IDs constrain it; otherwise the first result pins the identity.
                if (originalServerId != null && selected.serverId != originalServerId ||
                    originalSessionId != null && selected.sessionId != originalSessionId)
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
                originalTarget.compareAndSet(null, selected)
                if (!sameVoiceCodingScope(requireNotNull(originalTarget.get()), selected))
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
                if (!codingCurrent() || !repository.isCurrent(selected))
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                return selected
            }
            val scopedTasks = if (callIdentity != null && appTools != null)
                VoiceScopedTasks(taskScope, callIdentity, repository,
                    resolve = { serverId, sessionId ->
                        if (!grant.allowsSession(serverId, sessionId))
                            throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
                        if (serverId == originalServerId && sessionId == originalSessionId &&
                            (target != null || resolveTarget != null)) {
                            resolveOriginal()
                        } else appTools.resolveCodingTarget(repository, serverId, sessionId, grant)
                    }, current = current, json = json)
            else null
            val toolLeaseLock = Any()
            val toolsRetired = AtomicBoolean()
            val queueLeases = linkedMapOf<String, VoiceQueueCallLease>()
            val sessionActions = linkedMapOf<String, VoiceSessionActions>()
            val interactionActions = linkedMapOf<String, VoiceInteractionActions>()
            fun <T> callLease(cache: MutableMap<String, T>, id: String, create: () -> T): T =
                synchronized(toolLeaseLock) {
                    if (toolsRetired.get()) throw CancellationException("Voice tools ended")
                    cache.getOrPut(id, create)
                }
            fun originalFor(serverId: String) = originalSessionId.takeIf { serverId == originalServerId }
            val globalActions = if (grant.allowsApplicationActions && allowApplicationActions)
                appTools?.globalActions(current) else null
            fun actionCurrent() = !toolsRetired.get() && current() && (grant.scope != VoiceAssistantScope.SESSION || codingCurrent())
            val endRequested = AtomicBoolean()
            val execute: suspend (String, JsonObject) -> String = { name, args ->
                if (name == "end_call") {
                    if (!current()) VoiceAssistantProtocol.error("call_closed")
                    else if (!endRequested.compareAndSet(false, true))
                        VoiceAssistantProtocol.error("end_already_requested")
                    else if (endCall()) """{"status":"end_requested","instruction":"Audio call is ending; previously submitted coding work remains active."}"""
                    else VoiceAssistantProtocol.error("end_unavailable")
                }
                // The old one-argument reader remains bound to its immutable original coding
                // target. Extended reads use explicit app-session routing, never prompt admission.
                else if (name in VoiceAppTools.NAMES && when (name) {
                    "read_session" -> args.keys != setOf("cursor")
                    "session_status" -> appTools != null && args.isNotEmpty()
                    else -> true
                }) {
                    val app = appTools ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
                    if (name != "send_call_log" && !actionCurrent())
                        throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                    val view = if (embeddedSessionTools && name in viewReadTools) viewed() else null
                    val viewedReadTarget = view?.visibleSession ?: view?.lastViewedSession
                        ?.takeIf { view.page == VoiceAppPage.VOICE }
                    // A viewed session can supply the whole read target; it cannot supply
                    // the server half of a model-supplied ID that could exist on two servers.
                    val viewedServer = viewedReadTarget?.serverId
                        ?.takeIf { args["session_id"] == null || args["session_id"] == JsonNull }
                    val currentServer = args["server_id"]?.takeUnless { it == JsonNull }
                        ?.jsonPrimitive?.content ?: grant.serverId ?: viewedServer ?: defaultServerId
                        ?: if (name in discoveryTools) soleDiscoveryServer() else null
                    val allowed = currentServer?.takeIf(grant::allowsServer)
                    val queues = allowed?.let { id -> callLease(queueLeases, id) {
                        app.queueLease(id, originalFor(id).orEmpty(), ::actionCurrent)
                    } }
                    val actions = allowed?.let { id -> callLease(sessionActions, id) {
                        app.sessionActions(id, originalFor(id), ::actionCurrent, grant) { createdServer, session, text ->
                            scopedTasks?.let { registry ->
                                registry.sendAndObserveAdmission(createdServer, session, text, "steer")
                            }
                        }
                    } }
                    val approvals = allowed?.let { id -> callLease(interactionActions, id) {
                        app.interactionActions(id, originalFor(id).orEmpty(), ::actionCurrent)
                    } }
                    app.execute(name, args, currentServer, scopedTasks,
                        currentServer?.let(::originalFor), queues, actions, approvals,
                        globalActions, if (name == "send_call_log") current else ::actionCurrent, grant,
                        viewedReadTarget = viewedReadTarget)
                } else {
                val original = resolveOriginal()
                if (!grant.allowsSession(original.serverId, original.sessionId))
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
                val request = currentCoroutineContext()[VoiceRouteContext]?.request
                VoiceRouteTrace.record(VoiceRouteStage.CODING_TARGET, VoiceRouteOutcome.STARTED,
                    request = request, server = original.serverId, session = original.sessionId, tool = name)
                dev.minios.ocremote.logging.AppLogger.i("VoiceCascade", "session_read_started tool=$name")
                val result = try { repository.assistantRead(original, name, args) }
                catch (e: VoiceDelegationFailure) {
                    VoiceRouteTrace.record(VoiceRouteStage.CODING_TARGET, VoiceRouteOutcome.FAILED,
                        request = request, server = original.serverId, session = original.sessionId,
                        tool = name, reason = e.reason)
                    dev.minios.ocremote.logging.AppLogger.w("VoiceCascade", "session_read_failed reason=${e.reason.name}")
                    throw e
                }
                if (!codingCurrent() || !repository.isCurrent(original))
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                VoiceRouteTrace.record(VoiceRouteStage.CODING_TARGET, VoiceRouteOutcome.COMPLETED,
                    request = request, server = original.serverId, session = original.sessionId, tool = name)
                dev.minios.ocremote.logging.AppLogger.i("VoiceCascade", "session_read_completed tool=$name chars=${result.length}")
                result
                }
            }
            val submitOriginal: (suspend (String) -> String)? = scopedTasks?.let { registry ->
                { text ->
                    val originalServer = originalServerId
                    val originalSession = originalSessionId
                    if (originalServer == null || originalSession == null)
                        VoiceAssistantProtocol.error("explicit_session_required")
                    else if (!grant.allowsSession(originalServer, originalSession))
                        VoiceAssistantProtocol.error("scope_denied")
                    else registry.send(originalServer, originalSession, text, "steer")
                }
            }
            return VoiceAssistantToolsLease(
                execute, submitOriginal, scopedTasks?.notices ?: emptyFlow(),
                captureInput = { input ->
                    VoiceReasoningInput(input.utterance, input.references, input.conversation,
                        input.typed, input.requestId, viewed(), grant, input.admissionCurrent)
                },
                currentContext = {
                    buildJsonObject {
                        putJsonObject("accessScope") {
                            put("scope", grant.scope.name.lowercase())
                            put("server_id", grant.serverId?.let(::JsonPrimitive) ?: JsonNull)
                            put("session_id", grant.sessionId?.let(::JsonPrimitive) ?: JsonNull)
                        }
                        if (embeddedSessionTools) {
                            (grant.serverId ?: defaultServerId ?: discoveryServerIdAtStart)
                                ?.let { put("default_discovery_server_id", it) }
                            if (originalServerId != null && originalSessionId != null) putJsonObject("original_linked_session") {
                                put("server_id", originalServerId)
                                put("session_id", originalSessionId)
                            }
                        }
                        viewed()?.let { put("applicationView", voiceAppLocationContext(it)) }
                    }
                },
            ) {
                val retired = synchronized(toolLeaseLock) {
                    toolsRetired.set(true)
                    Triple(queueLeases.values.toList(), sessionActions.values.toList(),
                        interactionActions.values.toList()).also {
                        queueLeases.clear(); sessionActions.clear(); interactionActions.clear()
                    }
                }
                retired.first.forEach { it.close() }
                retired.second.forEach { it.close() }
                retired.third.forEach { it.close() }
                globalActions?.close()
                scopedTasks?.close()
                taskScope.cancel()
            }
        }
    }
}
