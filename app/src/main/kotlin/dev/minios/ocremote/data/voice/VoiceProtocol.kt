package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.util.Base64
import dev.minios.ocremote.data.api.readV2Response
import dev.minios.ocremote.data.api.V2ResponseLimits

// Wire sources beyond the broker's experimental/realtime.ts:
// OpenAI: developers.openai.com/api/docs/guides/voice-websockets and realtime-conversations (GA).
// xAI: docs.x.ai/developers/model-capabilities/audio/voice-agent (PCM JSON transport).
// Google: googleapis/js-genai src/live.ts + google-gemini/cookbook quickstarts/Get_started_LiveAPI.py.
// Keep the broker's advertised Gemini v1beta constrained URL; never substitute the SDK's v1alpha URL.

/** Matches the family resolution in @opencode/ai/experimental/realtime.ts (2.2.5). */
enum class VoiceEngine(val family: String, val transports: Set<String>, val inputRate: Int = 24000) {
    LIVE("gpt-live", setOf("webrtc")),
    REALTIME("gpt-realtime", setOf("webrtc", "websocket")),
    GROK("grok-voice", setOf("websocket")),
    GEMINI("gemini-3.8-live", setOf("websocket"), 16000);

    companion object {
        fun of(model: String): VoiceEngine? = entries.firstOrNull { model == it.family || model.startsWith("${it.family}-") }
    }
}

internal fun voiceSession(
    engine: VoiceEngine, instructions: String, options: VoiceOptions = VoiceOptions(),
): JsonObject = buildJsonObject {
    when (engine) {
        VoiceEngine.GEMINI -> {
            putJsonObject("generationConfig") { putJsonArray("responseModalities") { add("AUDIO") } }
            if (instructions.isNotBlank()) putJsonObject("systemInstruction") {
                putJsonArray("parts") { add(buildJsonObject { put("text", instructions) }) }
            }
        }
        VoiceEngine.LIVE -> {
            put("instructions", if (options.responsesEnabled) instructions else
                listOf(instructions, "Hold a spoken conversation. No backend or app tools are connected; " +
                    "do not delegate or claim to perform app actions.").filter(String::isNotBlank).joinToString("\n\n"))
            putJsonObject("audio") { putJsonObject("output") { put("voice", options.voice) } }
            if (options.standbyEnabled) {
                putJsonObject("wake_policy") { put("type", "speech") }
                put("idle_timeout_s", options.standbyIdleTimeoutSeconds)
            }
            // Client mode declares no auxiliary model. A standalone call does not run other work.
            putJsonObject("delegation") { put("type", "client") }
        }
        VoiceEngine.REALTIME, VoiceEngine.GROK -> {
            if (engine == VoiceEngine.REALTIME) put("type", "realtime")
            put("instructions", instructions)
            if (engine == VoiceEngine.GROK) {
                put("voice", "eve")
                putJsonObject("turn_detection") { put("type", "server_vad") }
            }
            putJsonObject("audio") {
                putJsonObject("input") {
                    put("format", pcmFormat())
                    if (engine == VoiceEngine.REALTIME) putJsonObject("turn_detection") {
                        put("type", "server_vad"); put("create_response", true); put("interrupt_response", true)
                    }
                }
                putJsonObject("output") {
                    put("format", pcmFormat())
                    if (engine == VoiceEngine.REALTIME) put("voice", "marin")
                }
            }
        }
    }
}

private fun pcmFormat() = buildJsonObject { put("type", "audio/pcm"); put("rate", 24000) }

/** Exact upstream provider endpoints only; no server credentials, redirects, cookies or interceptors. */
internal fun voiceSocketRequest(engine: VoiceEngine, model: String, ticket: VoiceTicket, now: Long): Request {
    try {
        require(ticket.type == "websocket" && ticket.expiresAt!! > now / 1000)
        val raw = requireNotNull(ticket.url)
        require(raw.startsWith("wss://"))
        val url = raw.replaceFirst("wss://", "https://").toHttpUrl()
        require(url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
        val host = when (engine) {
            VoiceEngine.REALTIME -> "api.openai.com"
            VoiceEngine.GROK -> "api.x.ai"
            VoiceEngine.GEMINI -> "generativelanguage.googleapis.com"
            else -> error("Unsupported")
        }
        require(url.host == host)
        val builder = Request.Builder()
        val token = requireNotNull(ticket.token)
        if (engine == VoiceEngine.GEMINI) {
            require(url.encodedPath == "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained")
            require(url.query == null && token.startsWith("auth_tokens/"))
            builder.url(url.newBuilder().addQueryParameter("access_token", token).build())
        } else {
            require(url.encodedPath == "/v1/realtime" && url.queryParameterNames == setOf("model"))
            require(url.queryParameterValues("model") == listOf(model))
            builder.url(url)
            if (engine == VoiceEngine.GROK) builder.header("Sec-WebSocket-Protocol", "xai-client-secret.$token")
            else builder.header("Authorization", "Bearer $token")
        }
        return builder.build()
    } catch (e: Exception) { throw voiceFailure(e, VoiceStage.SOCKET_REQUEST, VoiceFailure.Reason.PROTOCOL) }
}

internal fun voiceSetup(engine: VoiceEngine, model: String, session: JsonObject): JsonObject =
    if (engine == VoiceEngine.GEMINI) buildJsonObject {
        put("setup", JsonObject(session + ("model" to JsonPrimitive("models/$model"))))
    } else buildJsonObject { put("type", "session.update"); put("session", session) }

/** GA WebRTC negotiates media through SDP/RTP, not the WebSocket PCM-format fields. */
internal fun voiceRealtimeRtcSession(session: JsonObject): JsonObject {
    if (session["type"] != JsonPrimitive("realtime")) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
    val audio = session["audio"] as? JsonObject ?: return session
    val updated = audio.toMutableMap()
    for (direction in listOf("input", "output")) {
        val value = audio[direction] ?: continue
        val config = value as? JsonObject ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        updated[direction] = JsonObject(config - "format")
    }
    return JsonObject(session + ("audio" to JsonObject(updated)))
}

internal fun voiceAudio(engine: VoiceEngine, bytes: ByteArray): JsonObject = buildJsonObject {
    val data = Base64.getEncoder().encodeToString(bytes)
    if (engine == VoiceEngine.GEMINI) putJsonObject("realtimeInput") {
        putJsonObject("audio") { put("mimeType", "audio/pcm;rate=16000"); put("data", data) }
    } else { put("type", "input_audio_buffer.append"); put("audio", data) }
}

internal data class VoiceEvent(
    val ready: Boolean = false,
    val interrupted: Boolean = false,
    val audio: List<ByteArray> = emptyList(),
    val transcript: List<VoiceTranscriptUpdate> = emptyList(),
    val itemId: String? = null,
    val contentIndex: Int = 0,
    val rejection: VoiceClientRejection? = null,
)

/** Ephemeral correlation only. Neither arbitrary IDs nor provider messages belong in diagnostics. */
internal class VoiceClientRejection(
    val requestId: String?,
    val diagnostic: VoiceDiagnostic,
    val correlation: VoiceRejectionCorrelation,
    val responsesUnavailable: Boolean = false,
) {
    fun atStage(stage: VoiceStage) =
        VoiceClientRejection(requestId, diagnostic.copy(stage = diagnostic.stage ?: stage), correlation,
            responsesUnavailable)

    override fun toString() = "VoiceClientRejection(redacted)"
}

/**
 * Live Envelope.error is optional/nullable (upstream app/voice/protocol.ts).
 * Upstream transport-machine.ts distinguishes fatal session errors from request rejections;
 * machine.ts correlates error.event_id, falling back to root client_event_id. The retained
 * official Android 0.7.0 LiveServerEvent.Envelope.ErrorPayload serializer (o66) additionally
 * declares nested error.client_event_id. Use that alias only after the existing two fields.
 *
 * Recover only the known invalid_request_error class. Unknown classes/malformed envelopes remain
 * fail-closed, rather than guessing that a service/session failure is harmless. Ordinary
 * command rejections require readiness and an owner. Documented asynchronous configuration
 * failures can also be handled before readiness by the owning direct Responses session.
 */
internal fun voiceClientRejection(
    engine: VoiceEngine,
    root: JsonObject,
    allowLiveRejections: Boolean = false,
    allowLiveResponsesUnavailable: Boolean = false,
): VoiceClientRejection? {
    val type = (root["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val value = root["error"]
    if (value == null || value == JsonNull) {
        if (type == "error") throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        return null
    }
    val error = value as? JsonObject ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
    if (engine != VoiceEngine.LIVE) throw voiceProviderFailure(root)
    if (type != "error") throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
    fun nullableString(key: String, limit: Int): String? {
        val field = error[key]
        if (field == null || field == JsonNull) return null
        val text = (field as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        if (text.length > limit) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        return text
    }
    val errorType = nullableString("type", 256)
    val code = nullableString("code", 256)
    nullableString("message", 512 * 1024) // Validate the schema, never retain the message.
    val eventId = nullableString("event_id", 256)
    val nestedClientId = nullableString("client_event_id", 256)
    val fallback = root["client_event_id"]?.let {
        (it as? JsonPrimitive)?.takeIf { field -> field.isString }?.content
            ?.takeIf { id -> id.length in 1..256 }
            ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
    }
    // Validate even lower-priority present fields. Malformed values must not silently fall
    // through to another identifier and retire a different request.
    if (eventId?.isBlank() == true || nestedClientId?.isBlank() == true || fallback?.isBlank() == true)
        throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
    val failure = voiceProviderFailure(root)
    // Managed validation happens after session creation and is explicitly non-fatal to audio.
    // Only the owner of embedded Responses may handle it; never downgrade an audio-model error.
    val responsesUnavailable = allowLiveResponsesUnavailable &&
        (code == "responses_validation_failed" && errorType in setOf(null, "invalid_request_error") ||
            rejectsEmbeddedLiveModel(error))
    // Handshake/standalone errors already fail closed; retain an actionable classification
    // for the exact credential/project model-access denial instead of calling it a network fault.
    if (!responsesUnavailable && !allowLiveRejections &&
        failure.diagnostic.providerDetail?.reason == VoiceProviderReason.MODEL_ACCESS_DENIED)
        throw VoiceFailure(VoiceFailure.Reason.MODEL_ACCESS_DENIED, voiceDiagnostic(failure))
    if (!responsesUnavailable && (!allowLiveRejections || code in setOf("responses_validation_failed",
             "session_expired", "invalid_api_key", "insufficient_quota",
             "billing_hard_limit_reached") || errorType in setOf("authentication_error", "permission_error") ||
        errorType != "invalid_request_error")) throw failure
    val source = when {
        eventId != null -> VoiceCorrelationSource.ERROR_EVENT_ID
        fallback != null -> VoiceCorrelationSource.ROOT_CLIENT_EVENT_ID
        nestedClientId != null -> VoiceCorrelationSource.ERROR_CLIENT_EVENT_ID
        else -> VoiceCorrelationSource.NONE
    }
    val parameter = when ((error["param"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
        "tools", "delegation.responses.tools" -> VoiceErrorParameter.TOOLS
        "instructions", "delegation.responses.instructions" -> VoiceErrorParameter.INSTRUCTIONS
        "item", "response", "response_id" -> VoiceErrorParameter.RESPONSE
        else -> if (error["param"] == null || error["param"] == JsonNull)
            VoiceErrorParameter.ABSENT else VoiceErrorParameter.OTHER
    }
    return VoiceClientRejection(eventId ?: fallback ?: nestedClientId, voiceDiagnostic(failure),
        VoiceRejectionCorrelation(source, error.containsKey("event_id"), root.containsKey("client_event_id"),
            error.containsKey("client_event_id"), parameter), responsesUnavailable)
}

/** Unknown events are ignored; provider errors and bodies never escape into UI or logs. */
internal fun voiceEvent(
    json: Json,
    engine: VoiceEngine,
    raw: String,
    allowLiveRejections: Boolean = false,
    rejectionCapture: VoiceRejectionCapture.Session? = null,
    allowLiveResponsesUnavailable: Boolean = false,
): VoiceEvent {
    try {
        require(raw.length <= 512 * 1024)
        val root = voiceEnvelope(json, raw)
        rejectionCapture?.capture(engine, root)
        voiceClientRejection(engine, root, allowLiveRejections, allowLiveResponsesUnavailable)?.let {
            return VoiceEvent(rejection = it)
        }
        if (engine == VoiceEngine.GEMINI) {
            if (root["goAway"] != null) throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
            val content = root["serverContent"] as? JsonObject
            val parts = ((content?.get("modelTurn") as? JsonObject)?.get("parts") as? JsonArray).orEmpty()
            require(parts.size <= 64)
            val audio = parts.mapNotNull { part ->
                val inline = (part as? JsonObject)?.get("inlineData") as? JsonObject ?: return@mapNotNull null
                val mime = inline["mimeType"]?.jsonPrimitive?.content.orEmpty()
                require(mime == "audio/pcm;rate=24000" || mime == "audio/pcm;rate=24000;channels=1")
                decodePcm(inline.getValue("data").jsonPrimitive.content)
            }
            return VoiceEvent(ready = root["setupComplete"] != null,
                interrupted = content?.get("interrupted")?.jsonPrimitive?.booleanOrNull == true, audio = audio,
                transcript = voiceTranscriptUpdates(engine, root))
        }
        val type = root["type"]?.jsonPrimitive?.content.orEmpty()
        if (type == "error") throw voiceProviderFailure(root)
        if (type == "session.closed") throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
        return VoiceEvent(
            ready = type == if (engine == VoiceEngine.LIVE) "session.started" else "session.updated",
            interrupted = type == "input_audio_buffer.speech_started",
            audio = if (type in setOf("response.output_audio.delta", "response.audio.delta"))
                listOf(decodePcm(root.getValue("delta").jsonPrimitive.content)) else emptyList(),
            transcript = voiceTranscriptUpdates(engine, root),
            itemId = root["item_id"]?.jsonPrimitive?.content,
            contentIndex = root["content_index"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    } catch (e: VoiceFailure) { throw e }
    catch (e: Exception) { throw voiceFailure(e, fallback = VoiceFailure.Reason.PROTOCOL) }
}

internal fun voiceEnvelope(json: Json, raw: String): JsonObject {
    require(raw.length <= 512 * 1024)
    return readV2Response(json, raw.reader(), "voice",
        V2ResponseLimits(8192, 512 * 1024, 24, 350_000, rejectDuplicateKeys = true)).jsonObject
}

private fun decodePcm(data: String): ByteArray {
    require(data.length <= 350_000)
    return Base64.getDecoder().decode(data).also { require(it.size % 2 == 0 && it.size <= 256 * 1024) }
}
