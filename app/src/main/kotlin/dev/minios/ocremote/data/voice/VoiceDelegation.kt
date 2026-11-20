package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** Coding scope, never the voice provider/account/key. Created by an explicit target preflight. */
internal class VoiceCodingTarget(
    val serverId: String,
    val connection: ServerConnection,
    val revision: ServerConnectionSnapshot,
    val sessionId: String,
    val identity: VoiceCodingIdentity,
) {
    val directory get() = identity.directory
    // A move/configuration change must not create a second local writer for the same session.
    val key get() = serverId to sessionId
    override fun toString() = "VoiceCodingTarget(redacted)"
}

internal data class VoiceCodingIdentity(
    val directory: String,
    val projectId: String,
    val created: Long,
    val agent: String?,
    val model: JsonObject?,
)

internal class VoicePendingRequests(
    val permissions: List<PermissionRequest> = emptyList(),
    val questions: List<QuestionRequest> = emptyList(),
) {
    val isEmpty get() = permissions.isEmpty() && questions.isEmpty()
    override fun toString() = "VoicePendingRequests(permissions=${permissions.size}, questions=${questions.size})"
}

internal data class VoicePromptAdmission(val sessionId: String, val promptId: String)

internal sealed interface VoiceCodingReply {
    data object Waiting : VoiceCodingReply
    class Final(val text: String) : VoiceCodingReply {
        override fun toString() = "Final(redacted)"
    }
}

/** No abort, credential activation, model switch, permission reply or session creation capability. */
internal interface VoiceDelegationRepository {
    fun isCurrent(target: VoiceCodingTarget): Boolean
    /** Exact identity/steer-contract validation. Legacy requireIdle no longer rejects running work. */
    suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean)
    suspend fun pending(target: VoiceCodingTarget): VoicePendingRequests
    /** Exactly one mutation attempt. Transport failures may have admitted the supplied ID. */
    suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission
    /** Explicit delivery policy. Old delegates retain steer; a different mode must never
     * silently degrade to steer on an adapter that lacks queue support. */
    suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String, delivery: String): VoicePromptAdmission {
        if (delivery != "steer") throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
        return admit(target, promptId, text)
    }
    suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply
}

internal class VoiceDelegationFailure(
    val reason: Reason,
    val diagnostic: VoiceDiagnostic = VoiceDiagnostic(),
) : IOException("Voice delegation failed: ${reason.name}") {
    enum class Reason {
        UNSUPPORTED, INVALID_TOOL, INVALID_ARGUMENTS, STALE_SCOPE, TARGET_DELETED, TARGET_CHANGED, TARGET_BUSY,
        AUTH, NETWORK, REJECTED, PROTOCOL, HISTORY_LIMIT, AMBIGUOUS_REPLY, RUN_FAILED, NO_FINAL_REPLY,
        CAPACITY, DUPLICATE_MISMATCH, TIMEOUT, UNCERTAIN_ADMISSION, DELIVERY,
    }
}

internal data class VoiceCallIdentity(val id: String, val epoch: Long)

internal enum class VoiceDelegationDialect {
    REALTIME_FUNCTION,
    LIVE_RESPONSES_FUNCTION,
    // Only for an explicitly normalized client-delegation callback; not inferred from transcripts.
    LIVE_CLIENT_APPEND,
}

internal class VoiceDelegationToolCall(
    val id: String,
    val name: String,
    val arguments: String,
    val dialect: VoiceDelegationDialect,
    val delegationId: String? = null,
    val responseId: String? = null,
    val delivery: String = "steer",
) {
    override fun toString() = "VoiceDelegationToolCall(redacted)"
}

internal sealed interface VoiceDelegationOutcome {
    class Completed(val text: String) : VoiceDelegationOutcome {
        override fun toString() = "Completed(redacted)"
    }
    /** Terminal refusal BEFORE admission only; no coding prompt was sent for this call. */
    class NeedsInput(val requests: VoicePendingRequests) : VoiceDelegationOutcome
    data class Failed(val reason: VoiceDelegationFailure.Reason) : VoiceDelegationOutcome
}

internal enum class VoiceDelegationPhase { QUEUED, PREFLIGHT, ADMITTING, WAITING, WAITING_FOR_INPUT, DELIVERED, FAILED, CANCELLED }

/**
 * Nonterminal app/UI notification, NOT a provider function output or permission/form answer.
 * An empty request set clears a previously observed input need. Terminal state also clears it.
 */
internal class VoiceDelegationInputEvent(
    val call: VoiceCallIdentity,
    val toolCallId: String,
    val serverId: String,
    val sessionId: String,
    val promptId: String,
    val requests: VoicePendingRequests,
) {
    override fun toString() = "VoiceDelegationInputEvent(redacted)"
}

/** Process-local bounded state. Pending request objects can be handed to the existing request UI. */
internal data class VoiceDelegationRequestState(
    val call: VoiceCallIdentity,
    val toolCallId: String,
    val serverId: String,
    val sessionId: String,
    val promptId: String,
    val phase: VoiceDelegationPhase,
    val admissionAttempted: Boolean = false,
    val admitted: Boolean = false,
    val admissionUncertain: Boolean = false,
    val replyUncertain: Boolean = false,
    val pendingInput: VoicePendingRequests? = null,
    val outcome: VoiceDelegationOutcome? = null,
    /** Verified coding result retained even when media delivery fails; never implies audible delivery. */
    val observedResult: VoiceDelegationOutcome.Completed? = null,
)

internal data class VoiceDelegationState(val requests: List<VoiceDelegationRequestState> = emptyList())

internal sealed interface VoiceDelegationDispatch {
    data class Accepted(val promptId: String) : VoiceDelegationDispatch
    data class Duplicate(val promptId: String) : VoiceDelegationDispatch
    data class Rejected(val reason: VoiceDelegationFailure.Reason) : VoiceDelegationDispatch
}
