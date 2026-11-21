package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.repository.DiagnosticLogEntry
import dev.minios.ocremote.logging.AppLogger
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Bounded, content-free diagnostics, retained only while DEBUG logging is selected. */
internal enum class VoiceRouteStage {
    CALL_START, CALL_READY, CALL_END, INPUT_RECEIVED, TYPED_SENT, TYPED_RESULT, RESPONSES_BOUND,
    ASSISTANT_STARTED, MODEL_REQUEST,
    MODEL_RESPONSE, MODEL_TOOL_SELECTED, MODEL_ANSWER, TOOL_STARTED, TOOL_COMPLETED,
    TOOL_REJECTED, CODING_TARGET, CODING_QUEUED, CODING_PREFLIGHT, CODING_ADMIT,
    CODING_ACK, CODING_WAIT, CODING_INPUT_REQUIRED, CODING_FINISHED,
    CODING_RESULT_DELIVERY, BACKEND_CONNECTED, MCP_REQUEST, MCP_RESULT, TURN_FINISHED,
}
internal enum class VoiceRouteOutcome { STARTED, ACCEPTED, COMPLETED, WAITING, REJECTED, FAILED, CANCELLED }
internal enum class VoiceResponsesCorrelation {
    EXACT_CLIENT, EXACT_RESPONSE, DELEGATION, SERIAL_INFERENCE, AMBIGUOUS,
}

/**
 * Requests and call identities are hashed independently, not persisted verbatim. The raw
 * transcript, file paths, URLs, model prompts, arguments and tool results never enter this API.
 * One DEBUG event per transition (never per audio frame or 750 ms poll).
 * Uses the existing log-level setting; ERROR is reserved for actual failures elsewhere.
 */
internal object VoiceRouteTrace {
    internal fun newRequestId(): String = UUID.randomUUID().toString()

    internal fun fingerprint(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }

    internal fun entry(
        stage: VoiceRouteStage,
        outcome: VoiceRouteOutcome,
        request: String? = null,
        call: String? = null,
        prompt: String? = null,
        server: String? = null,
        session: String? = null,
        model: String? = null,
        tool: String? = null,
        source: VoiceReasoningSource? = null,
        reason: VoiceDelegationFailure.Reason? = null,
        argumentReason: VoiceToolArgumentReason? = null,
        delegation: String? = null,
        response: String? = null,
        correlation: VoiceResponsesCorrelation? = null,
    ): DiagnosticLogEntry {
        val fields = linkedMapOf<String, String>()
        if (request != null) fields["request"] = fingerprint(request)
        if (call != null) fields["call"] = fingerprint(call)
        if (prompt != null) fields["prompt"] = fingerprint(prompt)
        if (server != null) fields["server"] = fingerprint(server)
        if (session != null) fields["session"] = fingerprint(session)
        if (model != null) fields["model"] = fingerprint(model)
        if (delegation != null) fields["delegation"] = fingerprint(delegation)
        if (response != null) fields["response"] = fingerprint(response)
        if (correlation != null) fields["correlation"] = correlation.name
        if (tool != null) fields["tool"] = when (tool) {
            "delegate", "read_session", "session_status", "list_sessions", "search_sessions" -> tool
            else -> "other"
        }
        if (source != null) fields["source"] = source.name
        if (reason != null) fields["reason"] = reason.name
        if (argumentReason != null) fields["reason"] = "ARG_" + argumentReason.name
        return DiagnosticLogEntry(
            timestamp = System.currentTimeMillis(),
            level = "DEBUG",
            category = "VoiceRoute",
            message = "${stage.name}:${outcome.name}",
            details = fields,
        )
    }

    internal fun record(
        stage: VoiceRouteStage,
        outcome: VoiceRouteOutcome,
        request: String? = null,
        call: String? = null,
        prompt: String? = null,
        server: String? = null,
        session: String? = null,
        model: String? = null,
        tool: String? = null,
        source: VoiceReasoningSource? = null,
        reason: VoiceDelegationFailure.Reason? = null,
        argumentReason: VoiceToolArgumentReason? = null,
        delegation: String? = null,
        response: String? = null,
        correlation: VoiceResponsesCorrelation? = null,
    ) = AppLogger.voiceRoute(entry(stage, outcome, request, call, prompt, server, session, model, tool,
        source, reason, argumentReason, delegation, response, correlation))
}

/** Existing suspension points inherit the same opaque turn identifier, even after resumption. */
internal class VoiceRouteContext(val request: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VoiceRouteContext>
}
