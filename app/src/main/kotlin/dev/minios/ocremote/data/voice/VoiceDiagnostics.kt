package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import java.net.SocketTimeoutException
import java.io.ByteArrayOutputStream
import java.io.FilterReader
import java.io.Reader
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Closed vocabulary only. No model IDs, URLs, provider messages, credentials or media content. */
internal enum class VoiceStage {
    CATALOG, CALL_SETUP, CREDENTIAL, AUDIO_FOCUS, AUDIO_ROUTE, BROKER_DISCOVERY, BROKER_SESSION,
    PHONE_TOKEN, PHONE_SDP, RESPONSE_PARSE, SOCKET_REQUEST, SOCKET_CONNECT, SOCKET_SETUP,
    SOCKET_RECEIVE, SOCKET_SEND, RTC_INITIALIZE, RTC_PEER, RTC_OFFER, RTC_LOCAL_SDP,
    RTC_GATHER, RTC_REMOTE_SDP, RTC_CONNECT, RTC_SETUP, RTC_RECEIVE,
    AUDIO_OPEN, AUDIO_CAPTURE, AUDIO_PLAYBACK, DELEGATION_PREFLIGHT, DELEGATION_MEDIA,
    DELEGATION_READ, DELEGATION_ADMIT, DELEGATION_WAIT, DELEGATION_DELIVERY, CLEANUP,
}

internal enum class VoiceFault {
    AUTH, QUOTA, UNSUPPORTED, UNAVAILABLE, HTTP, NETWORK, TLS, TIMEOUT, PROTOCOL,
    MICROPHONE, AUDIO_FOCUS, AUDIO_PLAYBACK, AUDIO_ROUTE, SECURE_TRANSPORT, UNKNOWN,
}

internal enum class VoiceCorrelationSource { NONE, ERROR_EVENT_ID, ROOT_CLIENT_EVENT_ID, ERROR_CLIENT_EVENT_ID }
internal enum class VoiceCorrelationMatch { MISSING, UNMATCHED, MATCHED }
internal enum class VoiceRejectionDisposition { UNOWNED, STALE, ROUND_DISCARDED }
internal enum class VoiceWatchdog { UNFINISHED_RESPONSE, WAITING_CONTINUATION }
internal enum class VoiceSocketSendFailure { QUEUE_LIMIT, SEND_REJECTED }
/** Fixed endpoint/method labels only; never retain paths, session IDs or request bodies. */
internal enum class VoiceServerOperation {
    GET_INFO, GET_TARGET_SESSION, GET_REASONING_SESSION, GET_MESSAGES, GET_INBOX, GET_PROVIDERS, GET_MODELS,
    GET_BACKGROUND_JOBS, GET_CHILD_SESSION, GET_CHILDREN,
    POST_REASONING_SESSION, POST_ASSISTANT_PROMPT, STOP_ASSISTANT, POST_REASONING_GENERATE, POST_CODING_PROMPT, DELETE_REASONING_SESSION,
}
/** BEFORE_RESPONSE does not prove whether the request reached the server. */
internal enum class VoiceServerPhase { BEFORE_RESPONSE, RESPONSE_HEADERS, RESPONSE_BODY, RESPONSE_COMPLETE }
internal enum class VoiceErrorParameter { ABSENT, TOOLS, INSTRUCTIONS, RESPONSE, OTHER }
internal enum class VoiceProviderCodeSource { NONE, CODE, STATUS, TYPE }
internal enum class VoiceJsonShape { ABSENT, NULL, OBJECT, ARRAY, STRING, NUMBER, BOOLEAN }
internal enum class VoiceProviderReason {
    ABSENT, TOOL_SCHEMA, UNSUPPORTED_PARAMETER, UNKNOWN_PARAMETER, MODEL_UNAVAILABLE,
    MODEL_ACCESS, MODEL_ACCESS_DENIED, INPUT_LIMIT, RESPONSE_STATE, OTHER,
}
internal enum class VoiceProviderReasonSource { NONE, CODE, MESSAGE }
internal enum class VoiceLiveEventKind {
    CREATED, IN_PROGRESS, QUEUED, OUTPUT_ITEM_ADDED, OUTPUT_ITEM_DONE, ARGUMENTS_DELTA, ARGUMENTS_DONE,
    COMPLETED, FAILED, INCOMPLETE, CANCELLED, DONE, ERROR, CONTENT_PART_ADDED, CONTENT_PART_DONE,
    OUTPUT_TEXT_DELTA, OUTPUT_TEXT_DONE, OTHER, MISSING_TYPE,
}

internal data class VoiceProviderDetail(
    val codeSource: VoiceProviderCodeSource,
    val codeShape: VoiceJsonShape,
    val reason: VoiceProviderReason,
    val reasonSource: VoiceProviderReasonSource,
) {
    fun fields() = "providerCodeSource=${codeSource.name} providerCodeShape=${codeShape.name}" +
        " providerReason=${reason.name} providerReasonSource=${reasonSource.name}"
}

internal data class VoiceLiveEventDiagnostic(
    val kind: VoiceLiveEventKind,
    val eventShape: VoiceJsonShape,
    val responseShape: VoiceJsonShape,
    val itemShape: VoiceJsonShape,
    val argumentsShape: VoiceJsonShape,
    val hasEventResponseId: Boolean,
    val hasNestedResponseId: Boolean,
    val functionItem: Boolean,
) {
    fun fields() = "lastIgnoredEvent=${kind.name} eventShape=${eventShape.name} responseShape=${responseShape.name}" +
        " itemShape=${itemShape.name} argumentsShape=${argumentsShape.name}" +
        " hasEventResponseId=$hasEventResponseId hasNestedResponseId=$hasNestedResponseId functionItem=$functionItem"
}

internal fun voiceJsonShape(value: JsonElement?): VoiceJsonShape = when (value) {
    null -> VoiceJsonShape.ABSENT
    JsonNull -> VoiceJsonShape.NULL
    is JsonObject -> VoiceJsonShape.OBJECT
    is JsonArray -> VoiceJsonShape.ARRAY
    is JsonPrimitive -> when {
        value.isString -> VoiceJsonShape.STRING
        value.content in setOf("true", "false") -> VoiceJsonShape.BOOLEAN
        else -> VoiceJsonShape.NUMBER
    }
}

/** Closed wire vocabulary, not arbitrary event names or a new event decoder. */
internal fun voiceLiveEventDiagnostic(root: JsonObject): VoiceLiveEventDiagnostic {
    val event = root["event"] as? JsonObject
    val type = (event?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
    val kind = when (type) {
        "response.created" -> VoiceLiveEventKind.CREATED
        "response.in_progress" -> VoiceLiveEventKind.IN_PROGRESS
        "response.queued" -> VoiceLiveEventKind.QUEUED
        "response.output_item.added" -> VoiceLiveEventKind.OUTPUT_ITEM_ADDED
        "response.output_item.done" -> VoiceLiveEventKind.OUTPUT_ITEM_DONE
        "response.function_call_arguments.delta" -> VoiceLiveEventKind.ARGUMENTS_DELTA
        "response.function_call_arguments.done" -> VoiceLiveEventKind.ARGUMENTS_DONE
        "response.completed" -> VoiceLiveEventKind.COMPLETED
        "response.failed" -> VoiceLiveEventKind.FAILED
        "response.incomplete" -> VoiceLiveEventKind.INCOMPLETE
        "response.cancelled" -> VoiceLiveEventKind.CANCELLED
        "response.done" -> VoiceLiveEventKind.DONE
        "error" -> VoiceLiveEventKind.ERROR
        "response.content_part.added" -> VoiceLiveEventKind.CONTENT_PART_ADDED
        "response.content_part.done" -> VoiceLiveEventKind.CONTENT_PART_DONE
        "response.output_text.delta" -> VoiceLiveEventKind.OUTPUT_TEXT_DELTA
        "response.output_text.done" -> VoiceLiveEventKind.OUTPUT_TEXT_DONE
        null -> VoiceLiveEventKind.MISSING_TYPE
        else -> VoiceLiveEventKind.OTHER
    }
    val response = event?.get("response") as? JsonObject
    val item = event?.get("item") as? JsonObject
    return VoiceLiveEventDiagnostic(kind, voiceJsonShape(root["event"]), voiceJsonShape(event?.get("response")),
        voiceJsonShape(event?.get("item")), voiceJsonShape(item?.get("arguments") ?: event?.get("arguments")),
        event?.containsKey("response_id") == true, response?.containsKey("id") == true,
        item?.get("type") == JsonPrimitive("function_call"))
}

/** Presence is not validity or ownership. Values and provider parameter strings are never retained. */
internal data class VoiceRejectionCorrelation(
    val source: VoiceCorrelationSource,
    val hasErrorEventId: Boolean,
    val hasRootClientEventId: Boolean,
    val hasErrorClientEventId: Boolean,
    val parameter: VoiceErrorParameter,
) {
    fun fields() = "correlationSource=${source.name} hasErrorEventId=$hasErrorEventId" +
        " hasRootClientEventId=$hasRootClientEventId hasErrorClientEventId=$hasErrorClientEventId" +
        " errorParameter=${parameter.name}"
}

/** A binding-scoped, lock-consistent count snapshot. No tool/target/prompt identifiers or outcomes. */
internal data class VoiceBridgeDiagnostic(
    val requests: Int,
    val attempted: Int,
    val admitted: Int,
    val uncertain: Int,
    val phases: Map<VoiceDelegationPhase, Int>,
) {
    fun fields() = "bridgeRequests=$requests admissionAttempted=$attempted admitted=$admitted" +
        " admissionUncertain=$uncertain bridgePhases=" +
        VoiceDelegationPhase.entries.joinToString(",") { "${it.name}:${phases[it] ?: 0}" }
}

internal class VoiceTrace(initial: VoiceStage) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VoiceTrace>
    @Volatile var stage = initial
}

/**
 * Safe at construction, not merely at logging time. Never retain the input throwable as a cause.
 * Application locations use a fixed filename allowlist and numeric lines, not arbitrary frame text.
 */
internal data class VoiceDiagnostic(
    val stage: VoiceStage? = null,
    val fault: VoiceFault = VoiceFault.UNKNOWN,
    val httpStatus: Int? = null,
    val providerCode: String? = null,
    val socketCode: Int? = null,
    val types: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val watchdog: VoiceWatchdog? = null,
    val elapsedMs: Long? = null,
    val providerDetail: VoiceProviderDetail? = null,
    val socketSendFailure: VoiceSocketSendFailure? = null,
    val scratchValidation: VoiceScratchValidation? = null,
    val serverOperation: VoiceServerOperation? = null,
    val serverPhase: VoiceServerPhase? = null,
    val subscriptionKind: PhoneSubscriptionFailure.Kind? = null,
    val subscriptionStage: PhoneSubscriptionStage? = null,
) {
    fun fields() = "stage=${stage?.name ?: "UNKNOWN"} fault=${fault.name}" +
        " http=${httpStatus ?: "-"} provider=${providerCode ?: "-"} socket=${socketCode ?: "-"}" +
        " types=${types.joinToString(">").ifEmpty { "-" }} locations=${locations.joinToString(",").ifEmpty { "-" }}" +
        (watchdog?.let { " watchdog=${it.name} elapsedMs=${elapsedMs?.coerceIn(0, 300_000) ?: 0}" } ?: "") +
        (providerDetail?.let { " ${it.fields()}" } ?: "") +
        (socketSendFailure?.let { " socketSend=${it.name}" } ?: "") +
        (scratchValidation?.let { " ${it.fields()}" } ?: "") +
        (serverOperation?.let { " serverOperation=${it.name} serverPhase=${serverPhase?.name ?: "UNKNOWN"}" } ?: "") +
        (subscriptionKind?.let { " subscriptionKind=${it.name}" } ?: "") +
        (subscriptionStage?.let { " subscriptionStage=${it.name}" } ?: "")
}

private val voiceFiles = setOf(
    "VoiceController.kt", "VoiceViewModel.kt", "VoiceApi.kt", "OpenAiPhoneVoiceApi.kt",
    "VoiceCredentials.kt", "VoiceProtocol.kt", "VoiceWebSocket.kt", "VoiceSocketConnection.kt", "VoicePlaybackBuffer.kt",
    "VoiceWebRtc.kt", "VoiceRtcHandshake.kt", "VoiceMediaPlan.kt",
    "VoiceLiveClientProtocol.kt", "VoiceLiveClientCoordinator.kt",
    "VoiceAudio.kt", "VoiceMediaCoordinator.kt", "VoiceDelegationBridge.kt", "VoiceDelegation.kt", "VoicePhoneAccess.kt",
    "V2VoiceDelegationRepository.kt", "VoiceDiagnostics.kt",
    "PhoneSubscriptionReasoningApi.kt", "PhoneSubscriptionDiagnostics.kt", "PhoneSubscriptionRepository.kt",
)

internal fun voiceDiagnostic(error: Throwable, stage: VoiceStage? = null): VoiceDiagnostic {
    if (error is VoiceReadFailure) return voiceDiagnostic(error.failure, stage)
    if (error is PhoneVoiceKeyFailure) return VoiceDiagnostic(
        VoiceStage.CREDENTIAL, VoiceFault.AUTH, types = listOf(error.javaClass.name),
        locations = voiceLocations(listOf(error)),
    )
    if (error is dev.minios.ocremote.data.api.ServerAuthenticationException) return VoiceDiagnostic(
        stage, VoiceFault.AUTH, httpStatus = error.statusCode.takeIf { it in 100..599 },
        types = listOf(error.javaClass.name), locations = voiceLocations(listOf(error)),
    )
    if (error is PhoneSubscriptionFailure) {
        val fault = when (error.kind) {
            PhoneSubscriptionFailure.Kind.AUTHORIZATION, PhoneSubscriptionFailure.Kind.IDENTITY,
            PhoneSubscriptionFailure.Kind.PLAN_DISABLED, PhoneSubscriptionFailure.Kind.REFRESH -> VoiceFault.AUTH
            PhoneSubscriptionFailure.Kind.HTTP -> when (error.status) {
                401, 403 -> VoiceFault.AUTH
                404, 405, 501 -> VoiceFault.UNSUPPORTED
                429 -> VoiceFault.QUOTA
                503 -> VoiceFault.UNAVAILABLE
                else -> VoiceFault.HTTP
            }
            PhoneSubscriptionFailure.Kind.NETWORK, PhoneSubscriptionFailure.Kind.INTERRUPTED -> VoiceFault.NETWORK
            PhoneSubscriptionFailure.Kind.PROTOCOL, PhoneSubscriptionFailure.Kind.INCOMPLETE -> VoiceFault.PROTOCOL
            PhoneSubscriptionFailure.Kind.STORAGE, PhoneSubscriptionFailure.Kind.FAILED -> VoiceFault.UNAVAILABLE
        }
        return VoiceDiagnostic(stage, fault, httpStatus = error.status?.takeIf { it in 100..599 },
            providerCode = error.code?.takeIf(providerCodes::contains), types = listOf(error.javaClass.name),
            locations = voiceLocations(listOf(error)), subscriptionKind = error.kind, subscriptionStage = error.stage)
    }
    if (error is VoiceFailure) {
        val existing = error.diagnostic
        return existing.copy(stage = existing.stage ?: stage,
            fault = existing.fault.takeUnless { it == VoiceFault.UNKNOWN } ?: voiceFault(error.reason),
            types = existing.types.ifEmpty { listOf(error.javaClass.name) },
            locations = existing.locations.ifEmpty { voiceLocations(listOf(error)) })
    }
    if (error is VoiceDelegationFailure) {
        val existing = error.diagnostic
        return existing.copy(stage = existing.stage ?: stage,
            types = existing.types.ifEmpty { listOf(error.javaClass.name) },
            locations = existing.locations.ifEmpty { voiceLocations(listOf(error)) })
    }
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val chain = generateSequence(error) { it.cause }.takeWhile { seen.add(it) }.take(4).toList()
    val typed = chain.drop(1).firstOrNull { it is VoiceFailure || it is VoiceDelegationFailure || it is VoiceReadFailure || it is PhoneSubscriptionFailure }
    if (typed != null) {
        val known = voiceDiagnostic(typed, stage)
        return known.copy(
            types = (chain.takeWhile { it !== typed }.map { it.javaClass.name.take(160) } + known.types).take(4),
            locations = (known.locations + voiceLocations(chain)).distinct().take(6),
        )
    }
    val fault = when {
        chain.any { it is SSLException } -> VoiceFault.TLS
        chain.any { it is SocketTimeoutException || it.javaClass.simpleName in
            setOf("HttpRequestTimeoutException", "ConnectTimeoutException", "SocketTimeoutException") } -> VoiceFault.TIMEOUT
        chain.any { it is java.io.IOException } -> VoiceFault.NETWORK
        else -> VoiceFault.UNKNOWN
    }
    return VoiceDiagnostic(stage, fault, types = chain.map { it.javaClass.name.take(160) },
        locations = voiceLocations(chain))
}

private fun voiceLocations(chain: List<Throwable>) = chain.asSequence().flatMap { it.stackTrace.asSequence() }
    .filter { it.className.startsWith("dev.minios.ocremote.") && it.fileName in voiceFiles && it.lineNumber in 1..100_000 }
    .map { "${it.fileName}:${it.lineNumber}" }.distinct().take(6).toList()

internal fun voiceFault(reason: VoiceFailure.Reason) = when (reason) {
    VoiceFailure.Reason.AUTH, VoiceFailure.Reason.MODEL_ACCESS_DENIED -> VoiceFault.AUTH
    VoiceFailure.Reason.UNSUPPORTED -> VoiceFault.UNSUPPORTED
    VoiceFailure.Reason.UNAVAILABLE -> VoiceFault.UNAVAILABLE
    VoiceFailure.Reason.BACKGROUND_UNAVAILABLE, VoiceFailure.Reason.NOTIFICATIONS_REQUIRED -> VoiceFault.UNAVAILABLE
    VoiceFailure.Reason.PROTOCOL -> VoiceFault.PROTOCOL
    VoiceFailure.Reason.MICROPHONE -> VoiceFault.MICROPHONE
    VoiceFailure.Reason.AUDIO_FOCUS -> VoiceFault.AUDIO_FOCUS
    VoiceFailure.Reason.SECURE_TRANSPORT -> VoiceFault.SECURE_TRANSPORT
    VoiceFailure.Reason.CONNECTION -> VoiceFault.UNKNOWN
}

internal fun voiceFailure(
    error: Throwable,
    stage: VoiceStage? = null,
    fallback: VoiceFailure.Reason = VoiceFailure.Reason.CONNECTION,
): VoiceFailure {
    if (error is CancellationException) throw error
    val typedReason = generateSequence(error) { it.cause }.take(4).mapNotNull {
        when (it) {
            is VoiceFailure -> it.reason
            is VoiceReadFailure -> it.failure.reason
            else -> null
        }
    }.firstOrNull()
    val reason = typedReason ?: when {
        error is VoiceReadFailure -> error.failure.reason
        error is PhoneVoiceKeyFailure -> VoiceFailure.Reason.AUTH
        error is dev.minios.ocremote.data.api.ServerAuthenticationException -> VoiceFailure.Reason.AUTH
        stage == VoiceStage.AUDIO_CAPTURE -> VoiceFailure.Reason.MICROPHONE
        stage in setOf(VoiceStage.AUDIO_FOCUS, VoiceStage.AUDIO_ROUTE) -> VoiceFailure.Reason.AUDIO_FOCUS
        else -> fallback
    }
    val diagnostic = voiceDiagnostic(error, stage)
    val localFault = if (typedReason != null) null else when (stage) {
        VoiceStage.RESPONSE_PARSE -> VoiceFault.PROTOCOL
        VoiceStage.AUDIO_CAPTURE -> VoiceFault.MICROPHONE
        VoiceStage.AUDIO_PLAYBACK -> VoiceFault.AUDIO_PLAYBACK
        VoiceStage.AUDIO_FOCUS -> VoiceFault.AUDIO_FOCUS
        VoiceStage.AUDIO_ROUTE -> VoiceFault.AUDIO_ROUTE
        else -> null
    }
    val fault = localFault ?: diagnostic.fault.takeUnless { it == VoiceFault.UNKNOWN } ?: when (stage) {
        VoiceStage.AUDIO_PLAYBACK -> VoiceFault.AUDIO_PLAYBACK
        VoiceStage.AUDIO_ROUTE -> VoiceFault.AUDIO_ROUTE
        else -> voiceFault(reason)
    }
    return VoiceFailure(reason, diagnostic.copy(fault = fault))
}

/** Innermost boundary wins, while the trace lets the whole-call watchdog name the stalled phase. */
internal suspend inline fun <T> voiceStage(stage: VoiceStage, block: () -> T): T {
    currentCoroutineContext()[VoiceTrace]?.stage = stage
    return voiceBoundary(stage, block)
}

internal inline fun <T> voiceBoundary(stage: VoiceStage, block: () -> T): T {
    try { return block() }
    catch (e: CancellationException) { throw e }
    catch (e: VoiceDelegationFailure) { throw e }
    catch (e: Exception) { throw voiceFailure(e, stage,
        if (stage == VoiceStage.RESPONSE_PARSE) VoiceFailure.Reason.PROTOCOL else VoiceFailure.Reason.CONNECTION) }
}

/**
 * Shared V2 parsing intentionally replaces IOException messages/causes. Preserve a reader's
 * transport failure as already-safe metadata before it crosses that parser boundary.
 */
private class VoiceReadFailure(val failure: VoiceFailure) : RuntimeException("Voice response read failed")

internal fun voiceResponseReader(input: Reader, stage: VoiceStage): Reader = object : FilterReader(input) {
    override fun read(): Int = readSafely { super.read() }
    override fun read(buffer: CharArray, offset: Int, length: Int): Int =
        readSafely { super.read(buffer, offset, length) }

    private fun <T> readSafely(block: () -> T): T = try { block() }
    catch (e: CancellationException) { throw e }
    catch (e: dev.minios.ocremote.data.api.V2ResponseLimitException) { throw e }
    catch (e: java.io.IOException) { throw VoiceReadFailure(voiceFailure(e, stage)) }
}

internal fun voiceHttpFailure(status: Int, stage: VoiceStage): VoiceFailure {
    val reason = when (status) {
        401, 403 -> VoiceFailure.Reason.AUTH
        404, 405, 501 -> VoiceFailure.Reason.UNSUPPORTED
        429, 503 -> VoiceFailure.Reason.UNAVAILABLE
        else -> VoiceFailure.Reason.CONNECTION
    }
    val fault = when (status) {
        401, 403 -> VoiceFault.AUTH
        404, 405, 501 -> VoiceFault.UNSUPPORTED
        429 -> VoiceFault.QUOTA
        503 -> VoiceFault.UNAVAILABLE
        else -> VoiceFault.HTTP
    }
    return VoiceFailure(reason, VoiceDiagnostic(stage, fault, httpStatus = status.takeIf { it in 100..599 }))
}

/**
 * The body is bounded and discarded; only an exact known error code can survive.
 * Rejecting/oversize responses cancel their own response job, not the shared HTTP client.
 */
internal suspend fun voiceHttpFailure(response: HttpResponse, stage: VoiceStage, json: Json): VoiceFailure {
    val http = voiceHttpFailure(response.status.value, stage)
    try {
        val root = withTimeoutOrNull(1000) {
            withContext(Dispatchers.IO) {
                val channel = response.bodyAsChannel()
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(2048)
                while (true) {
                    val count = channel.readAvailable(buffer, 0, buffer.size)
                    if (count < 0) break
                    require(bytes.size() + count <= 32 * 1024)
                    bytes.write(buffer, 0, count)
                }
                readV2Response(json, bytes.toString("UTF-8").reader(), "voice-error",
                    V2ResponseLimits(512, 32 * 1024, 12, 16_384, rejectDuplicateKeys = true)) as? JsonObject
            }
        }
        val provider = root?.let(::voiceProviderFailure)?.diagnostic ?: return http
        if (provider.providerCode == null) return http
        // HTTP auth/quota/endpoint status remains authoritative over a contradictory body.
        val fault = if (http.diagnostic.fault == VoiceFault.HTTP) provider.fault else http.diagnostic.fault
        return VoiceFailure(http.reason, http.diagnostic.copy(providerCode = provider.providerCode, fault = fault))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val safe = voiceDiagnostic(e, stage)
        return VoiceFailure(http.reason, http.diagnostic.copy(types = safe.types, locations = safe.locations))
    } finally {
        response.coroutineContext[Job]?.cancel()
    }
}

private val providerCodes = setOf(
    "invalid_api_key", "invalid_request_error", "authentication_error", "permission_denied", "permission_error",
    "insufficient_quota", "rate_limit_exceeded", "billing_hard_limit_reached", "model_not_found", "unsupported_model",
    "server_error", "session_expired", "token_expired",
    "UNAUTHENTICATED", "PERMISSION_DENIED", "RESOURCE_EXHAUSTED", "INVALID_ARGUMENT",
    "NOT_FOUND", "UNAVAILABLE", "INTERNAL",
     "conversation_already_has_active_response", "responses_validation_failed",
)

/** Exact allowlist: even plausible-looking arbitrary provider codes may contain credentials. */
internal fun voiceProviderFailure(root: JsonObject): VoiceFailure {
    val error = root["error"] as? JsonObject
    val detail = voiceProviderDetail(error)
    val code = sequenceOf(error?.get("code"), error?.get("status"), error?.get("type"))
        .mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(providerCodes::contains) }.firstOrNull()
    val fault = if (detail.reason == VoiceProviderReason.MODEL_ACCESS_DENIED) VoiceFault.AUTH else when (code) {
        "invalid_api_key", "authentication_error", "permission_denied", "permission_error", "UNAUTHENTICATED",
        "PERMISSION_DENIED", "session_expired", "token_expired" -> VoiceFault.AUTH
        "insufficient_quota", "rate_limit_exceeded", "billing_hard_limit_reached", "RESOURCE_EXHAUSTED" -> VoiceFault.QUOTA
        "model_not_found", "unsupported_model", "NOT_FOUND" -> VoiceFault.UNSUPPORTED
        "server_error", "UNAVAILABLE", "INTERNAL" -> VoiceFault.UNAVAILABLE
        else -> VoiceFault.PROTOCOL
    }
    // Ownership-aware Live parsing decides whether this diagnostic becomes an actionable failure.
    return VoiceFailure(VoiceFailure.Reason.CONNECTION,
        VoiceDiagnostic(fault = fault, providerCode = code, providerDetail = detail))
}

/**
 * Exact, bounded signature evidenced by the initial Live Responses rejection. Identifiers are
 * matched only to recognize the provider grammar, never captured or retained in diagnostics.
 * This is NOT a generic search for "access"/"model" in arbitrary provider text.
 */
private val projectModelAccessDenied = Regex(
    "^Project (?:`[A-Za-z0-9_.:-]{1,256}`|[A-Za-z0-9_.:-]{1,256}) does not have access to model " +
        "(`([A-Za-z0-9_./:-]{1,256})`|'([A-Za-z0-9_./:-]{1,256})'|\"([A-Za-z0-9_./:-]{1,256})\")\\.?$",
)

/** Inspect only the bounded known message shape; never expose or persist the reported model/project. */
internal fun rejectsEmbeddedLiveModel(error: JsonObject): Boolean {
    val message = (error["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
    if (error["type"] != JsonPrimitive("invalid_request_error") ||
        error["code"] != JsonPrimitive("invalid_request_error") || message.length > 1024) return false
    val match = projectModelAccessDenied.matchEntire(message.trim()) ?: return false
    return (2..4).any { match.groupValues[it] == VoiceLiveResponsesConfig.INTERNAL_MODEL }
}

/** Generic hints stay diagnostic-only; only the exact MODEL_ACCESS_DENIED signature is policy input. */
private fun voiceProviderDetail(error: JsonObject?): VoiceProviderDetail {
    val codeSource = when {
        (error?.get("code") as? JsonPrimitive)?.content in providerCodes -> VoiceProviderCodeSource.CODE
        (error?.get("status") as? JsonPrimitive)?.content in providerCodes -> VoiceProviderCodeSource.STATUS
        (error?.get("type") as? JsonPrimitive)?.content in providerCodes -> VoiceProviderCodeSource.TYPE
        else -> VoiceProviderCodeSource.NONE
    }
    val code = (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
    val type = (error?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
    val fullMessage = (error?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (code == "invalid_request_error" && type == "invalid_request_error" &&
        fullMessage != null && fullMessage.length <= 1024 && projectModelAccessDenied.matches(fullMessage.trim())) {
        return VoiceProviderDetail(codeSource, voiceJsonShape(error?.get("code")),
            VoiceProviderReason.MODEL_ACCESS_DENIED, VoiceProviderReasonSource.MESSAGE)
    }
    val knownReason = when (code) {
        "invalid_function_parameters", "invalid_tool_schema", "invalid_schema" -> VoiceProviderReason.TOOL_SCHEMA
        "unsupported_parameter" -> VoiceProviderReason.UNSUPPORTED_PARAMETER
        "unknown_parameter" -> VoiceProviderReason.UNKNOWN_PARAMETER
        "model_not_found", "unsupported_model" -> VoiceProviderReason.MODEL_UNAVAILABLE
        "context_length_exceeded", "max_tokens_exceeded" -> VoiceProviderReason.INPUT_LIMIT
        "conversation_already_has_active_response" -> VoiceProviderReason.RESPONSE_STATE
        else -> null
    }
    if (knownReason != null) return VoiceProviderDetail(codeSource, voiceJsonShape(error?.get("code")),
        knownReason, VoiceProviderReasonSource.CODE)
    val message = fullMessage?.take(8192)?.trimStart()
    fun starts(prefix: String) = message?.startsWith(prefix, ignoreCase = true) == true
    val reason = when {
        starts("Invalid schema for function") || starts("Invalid schema for tool") ||
            starts("Invalid function parameters") -> VoiceProviderReason.TOOL_SCHEMA
        starts("Unsupported parameter:") -> VoiceProviderReason.UNSUPPORTED_PARAMETER
        starts("Unknown parameter:") || starts("Unrecognized request argument supplied:") -> VoiceProviderReason.UNKNOWN_PARAMETER
        starts("You do not have access to the model") || starts("You don't have access to the model") -> VoiceProviderReason.MODEL_ACCESS
        starts("The model ") && (message?.contains("does not exist", ignoreCase = true) == true ||
            message?.contains("is not supported", ignoreCase = true) == true) -> VoiceProviderReason.MODEL_UNAVAILABLE
        starts("This model's maximum context length") || starts("Your input exceeds the context window") -> VoiceProviderReason.INPUT_LIMIT
        message.isNullOrBlank() && code == null -> VoiceProviderReason.ABSENT
        else -> VoiceProviderReason.OTHER
    }
    return VoiceProviderDetail(codeSource, voiceJsonShape(error?.get("code")), reason,
        if (reason !in setOf(VoiceProviderReason.ABSENT, VoiceProviderReason.OTHER))
            VoiceProviderReasonSource.MESSAGE else VoiceProviderReasonSource.NONE)
}

/** Message-only ERROR enters the persistent logger without its unsafe throwable formatter. */
internal fun voiceFailureLog(error: Throwable, trace: VoiceTrace, correlation: String,
    source: VoiceCredentialSource, engine: VoiceEngine?, transport: String, coding: Boolean): String {
    val id = correlation.takeIf { it.matches(Regex("[a-f0-9-]{36}")) } ?: "unassigned"
    val media = transport.takeIf { it in setOf("webrtc", "websocket") } ?: "unknown"
    val delegation = (error as? VoiceDelegationFailure)?.reason?.name ?: "-"
    return "Voice operation failed call=$id source=${source.name} engine=${engine?.name ?: "UNKNOWN"}" +
        " transport=$media coding=$coding delegation=$delegation ${voiceDiagnostic(error, trace.stage).fields()}"
}
