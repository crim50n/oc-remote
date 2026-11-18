package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*

/** Wire support, not a claim of provider/device acceptance. Client-append input is not resolved. */
data class VoiceRouteCapabilities(
    val standalone: Boolean,
    val delegation: Boolean,
    val endVoiceTool: Boolean,
    val liveClientAppend: Boolean = false,
)

fun voiceRouteCapabilities(engine: VoiceEngine?, transport: String): VoiceRouteCapabilities {
    val standalone = engine != null && transport in engine.transports
    val tools = standalone && engine in setOf(VoiceEngine.REALTIME, VoiceEngine.LIVE)
    return VoiceRouteCapabilities(standalone, tools, tools && engine == VoiceEngine.REALTIME,
        liveClientAppend = tools && engine == VoiceEngine.LIVE)
}

internal sealed interface VoiceToolEvent {
    val responseId: String
    val delegationId: String?
    data class Created(override val responseId: String, override val delegationId: String?) : VoiceToolEvent
    data class AudioProgress(override val responseId: String) : VoiceToolEvent {
        override val delegationId: String? = null
    }
    data class Call(val tool: VoiceDelegationToolCall) : VoiceToolEvent {
        override val responseId get() = requireNotNull(tool.responseId)
        override val delegationId get() = tool.delegationId
    }
    data class Finished(
        override val responseId: String,
        override val delegationId: String?,
        val completed: Boolean,
        val calls: List<VoiceDelegationToolCall>,
    ) : VoiceToolEvent
}

/**
 * Realtime GA: response.created / output_item.done / function_call_arguments.done / response.done.
 * Live Responses: upstream app/voice/protocol.ts, machine.ts:195–224 and transport.ts:23–30.
 * Never assigns a call to the "current" response by guesswork; a response ID is mandatory.
 */
internal class VoiceToolProtocol(private val tools: VoiceDelegationProtocol) {
    fun decode(engine: VoiceEngine, root: JsonObject): VoiceToolEvent? {
        if (!tools.supports(engine)) return null
        val live = engine == VoiceEngine.LIVE
        val event = if (live) {
            if (root.string("type") != "response.event") return null
            root["event"] as? JsonObject ?: bad()
        } else root
        val type = event.string("type") ?: return null
        val terminal = if (live) type in setOf("response.completed", "response.failed", "response.incomplete", "response.cancelled")
            else type == "response.done"
        // WebRTC carries speech over RTP, not JSON audio deltas. Its attributed output
        // transcript deltas are also real generation progress, not a heartbeat/retry.
        if (!live && type in setOf("response.output_audio.delta", "response.audio.delta",
                "response.output_audio_transcript.delta", "response.audio_transcript.delta")) {
            if (event.string("delta").isNullOrBlank()) return null
            val responseId = event.string("response_id") ?: return null
            checkedId(responseId)
            return VoiceToolEvent.AudioProgress(responseId)
        }
        if (type !in setOf("response.created", "response.output_item.done", "response.function_call_arguments.done") && !terminal)
            return null
        if (live && type == "response.function_call_arguments.done") return null
        val response = event["response"] as? JsonObject
        val id = event.string("response_id") ?: response?.string("id") ?: bad()
        checkedId(id)
        if (response?.string("id")?.let { it != id } == true) bad()
        val delegation = if (live) root.string("delegation_id") else null
        delegation?.let(::checkedId)
        if (type == "response.created") return VoiceToolEvent.Created(id, delegation)
        if (terminal) {
            val status = if (live) type.removePrefix("response.") else response?.string("status") ?: bad()
            if (status !in setOf("completed", "failed", "incomplete", "cancelled")) bad()
            val output = response?.get("output")
            if (output != null && output !is JsonArray) bad()
            val items = (output as? JsonArray).orEmpty()
            if (items.size > 64) bad()
            val calls = items.mapNotNull { value ->
                val item = value as? JsonObject ?: bad()
                if (item.string("type") == "function_call") call(item, id, delegation, live) else null
            }
            return VoiceToolEvent.Finished(id, delegation, status == "completed", calls)
        }
        if (type == "response.function_call_arguments.done") {
            // Unnamed variants are resolved only by the complete, named output item.
            if (event.string("name") == null) return null
            return VoiceToolEvent.Call(call(event, id, delegation, live))
        }
        val item = event["item"] as? JsonObject ?: bad()
        if (item.string("type") != "function_call") return null
        return VoiceToolEvent.Call(call(item, id, delegation, live))
    }

    private fun call(value: JsonObject, response: String, delegation: String?, live: Boolean): VoiceDelegationToolCall {
        val call = VoiceDelegationToolCall(
            value.string("call_id") ?: bad(), value.string("name") ?: bad(), value.string("arguments") ?: bad(),
            if (live) VoiceDelegationDialect.LIVE_RESPONSES_FUNCTION else VoiceDelegationDialect.REALTIME_FUNCTION,
            delegation, response,
        )
        checkedId(call.id)
        tools.validateTool(call)
        return call
    }
}

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun checkedId(value: String) { if (value.isBlank() || value.length > 256) bad() }
private fun bad(): Nothing = throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
