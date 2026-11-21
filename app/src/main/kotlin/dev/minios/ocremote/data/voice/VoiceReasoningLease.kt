package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.Flow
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
            grant: VoiceAssistantGrant = defaultServerId?.let {
                VoiceAssistantGrant(VoiceAssistantScope.SERVER, it)
            } ?: VoiceAssistantGrant(VoiceAssistantScope.APPLICATION),
            serverScope: VoiceReasoningServerScope? = null,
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
                VoiceReasoningSource.UNSELECTED -> error("Choose an assistant model source")
                VoiceReasoningSource.SERVER_MODEL -> {
                    val explicit = buildJsonObject {
                        require(selection.serverModel.isNotBlank() && selection.serverProvider.isNotBlank())
                        put("id", selection.serverModel); put("providerID", selection.serverProvider)
                    }
                    require(grant.scope != VoiceAssistantScope.APPLICATION)
                    (if (target != null) VoiceServerAssistant(repository, target, explicit, json, current)
                        else VoiceServerAssistant(repository, requireNotNull(serverScope), explicit, json, current))
                        .also { server = it }
                }
            }
            VoiceRouteTrace.record(VoiceRouteStage.BACKEND_CONNECTED, VoiceRouteOutcome.ACCEPTED,
                server = target?.serverId ?: serverScope?.serverId, session = target?.sessionId,
                model = when (selection.source) {
                    VoiceReasoningSource.PHONE_SUBSCRIPTION -> selection.subscriptionModel
                    VoiceReasoningSource.PHONE_RESPONSES -> selection.phoneModel
                    else -> selection.serverModel
                }.takeIf { it.isNotBlank() }, source = selection.source)
            dev.minios.ocremote.logging.AppLogger.i("VoiceCascade", "assistant_source=${selection.source.name}")
            val tools = VoiceAssistantToolsLease.open(
                target, repository, json, current, resolveTarget, codingCurrent, appLocation,
                appTools, defaultServerId, callIdentity, originalSessionId, endCall, grant,
                allowApplicationActions = selection.source in setOf(
                    VoiceReasoningSource.PHONE_SUBSCRIPTION, VoiceReasoningSource.PHONE_RESPONSES),
            )
            val worker = VoiceAssistantWorker(backend, tools::execute, current, tools.submitOriginal)
            val withView = VoiceReasoningAgent { input ->
                worker.agent.decide(tools.contextualInput(input))
            }
            return VoiceReasoningLease(withView, tools.backgroundNotices) {
                worker.close()
                tools.close()
                server?.close()
                key?.close()
            }
        }
    }
}
