package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.util.concurrent.atomic.AtomicBoolean

/** Immutable, call-owned assistant route; credentials never cross the voice/text boundary. */
internal class VoiceReasoningLease private constructor(
    val agent: VoiceReasoningAgent,
    val backgroundNotices: Flow<VoiceBackgroundTaskNotice>,
    private val release: suspend () -> Unit,
) {
    private val closed = AtomicBoolean()
    suspend fun close() {
        if (closed.compareAndSet(false, true)) release()
    }

    companion object {
        suspend fun open(
            selection: VoiceReasoningSelection,
            target: VoiceCodingTarget?,
            repository: V2VoiceDelegationRepository,
            phone: OpenAiPhoneReasoningApi,
            json: Json,
            acquireKey: suspend () -> PhoneVoiceKey,
            current: () -> Boolean,
            subscription: PhoneSubscriptionRepository? = null,
            subscriptionApi: PhoneSubscriptionReasoningApi? = null,
            resolveTarget: (suspend () -> VoiceCodingTarget)? = null,
            codingCurrent: () -> Boolean = current,
            appLocation: () -> VoiceAppLocation? = { null },
            appTools: VoiceAppTools? = null,
            defaultServerId: String? = target?.serverId,
            callIdentity: VoiceCallIdentity? = null,
            originalSessionId: String? = target?.sessionId,
            endCall: () -> Boolean = { false },
        ): VoiceReasoningLease {
            if (!current()) throw CancellationException("Reasoning configuration changed")
            var key: PhoneVoiceKey? = null
            var server: VoiceServerAssistant? = null
            val backend: VoiceAssistantBackend = when (selection.source) {
                VoiceReasoningSource.PHONE_SUBSCRIPTION -> {
                    val accounts = requireNotNull(subscription)
                    val api = requireNotNull(subscriptionApi)
                    require(selection.subscriptionAccount.isNotBlank() && selection.subscriptionModel.isNotBlank())
                    VoiceResponsesAssistant(json, { history ->
                        accounts.withAccess(selection.subscriptionAccount) { access ->
                            api.assistantResponse(access, selection.subscriptionModel, history, current)
                        }
                    }, namespace = "voice")
                }
                VoiceReasoningSource.PHONE_RESPONSES -> {
                    require(selection.phoneModel.isNotBlank())
                    val ownedKey = acquireKey()
                    key = ownedKey
                    when (selection.phoneProtocol) {
                        VoiceTextProtocol.RESPONSES -> VoiceResponsesAssistant(json, { history ->
                            phone.assistantResponse(ownedKey, selection.phoneModel, history, current, selection.phoneEndpoint)
                        })
                        VoiceTextProtocol.CHAT_COMPLETIONS -> VoiceChatAssistant(json) { messages ->
                            phone.assistantChatResponse(ownedKey, selection.phoneModel, selection.phoneEndpoint, messages, current)
                        }
                    }
                }
                VoiceReasoningSource.SESSION_MODEL, VoiceReasoningSource.SERVER_MODEL -> {
                    val explicit = if (selection.source == VoiceReasoningSource.SERVER_MODEL) buildJsonObject {
                        require(selection.serverModel.isNotBlank() && selection.serverProvider.isNotBlank())
                        put("id", selection.serverModel); put("providerID", selection.serverProvider)
                    } else null
                    VoiceServerAssistant(repository, requireNotNull(target), explicit, json, current).also { server = it }
                }
            }
            VoiceRouteTrace.record(VoiceRouteStage.BACKEND_CONNECTED, VoiceRouteOutcome.ACCEPTED,
                server = target?.serverId, session = target?.sessionId,
                model = when (selection.source) {
                    VoiceReasoningSource.PHONE_SUBSCRIPTION -> selection.subscriptionModel
                    VoiceReasoningSource.PHONE_RESPONSES -> selection.phoneModel
                    else -> selection.serverModel
                }.takeIf { it.isNotBlank() }, source = selection.source)
            dev.minios.ocremote.logging.AppLogger.i("VoiceCascade", "assistant_source=${selection.source.name}")
            // A call creates one separate multi-session registry. Writes to the original session
            // must still go through its existing delegate binding and replay/quarantine ledger.
            val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val scopedTasks = if (callIdentity != null && appTools != null &&
                defaultServerId != null && originalSessionId != null)
                VoiceScopedTasks(taskScope, callIdentity, repository,
                    resolve = { serverId, sessionId ->
                        appTools.resolveCodingTarget(repository, serverId, sessionId,
                            defaultServerId, originalSessionId)
                    }, current = current, json = json)
            else null
            val queueLease = if (appTools != null && defaultServerId != null &&
                originalSessionId != null)
                appTools.queueLease(defaultServerId, originalSessionId, current) else null
            val sessionActions = if (appTools != null && defaultServerId != null &&
                originalSessionId != null)
                appTools.sessionActions(defaultServerId, originalSessionId, current) else null
            val interactions = if (appTools != null && defaultServerId != null &&
                originalSessionId != null)
                appTools.interactionActions(defaultServerId, originalSessionId, current) else null
            val globalActions = if (selection.source in setOf(
                VoiceReasoningSource.PHONE_SUBSCRIPTION, VoiceReasoningSource.PHONE_RESPONSES))
                appTools?.globalActions(current) else null
            val endRequested = AtomicBoolean()
            val worker = VoiceAssistantWorker(backend, read = { name, args ->
                if (name == "end_call") {
                    if (!current()) VoiceAssistantProtocol.error("call_closed")
                    else if (!endRequested.compareAndSet(false, true))
                        VoiceAssistantProtocol.error("end_already_requested")
                    else if (endCall()) """{"status":"end_requested","instruction":"Audio call is ending; previously submitted coding work remains active."}"""
                    else VoiceAssistantProtocol.error("end_unavailable")
                }
                // The old one-argument reader remains bound to its immutable original coding
                // target. Extended reads use explicit app-session routing, never prompt admission.
                else if (name in VoiceAppTools.NAMES &&
                    (name != "read_session" || args.keys != setOf("cursor"))) {
                    val app = appTools ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
                    val currentServer = defaultServerId
                        ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
                    app.execute(name, args, currentServer, scopedTasks, originalSessionId,
                        queueLease, sessionActions, interactions, globalActions, current)
                } else {
                if (!codingCurrent()) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                val original = target ?: resolveTarget?.invoke()
                    ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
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
            }, current = current)
            // Capture the current app view per incoming user turn. A call must not be torn down
            // or silently retargeted when NavGraph switches screens; the coding target stays
            // pinned to its original, separately validated tool binding.
            val withView = VoiceReasoningAgent { input ->
                worker.agent.decide(VoiceReasoningInput(
                    input.utterance, input.references, input.conversation, input.typed,
                    input.requestId, appLocation(),
                ))
            }
            return VoiceReasoningLease(withView, scopedTasks?.notices ?: emptyFlow()) {
                worker.close()
                queueLease?.close()
                sessionActions?.close()
                interactions?.close()
                globalActions?.close()
                scopedTasks?.close()
                taskScope.cancel()
                server?.close()
                key?.close()
            }
        }
    }
}
