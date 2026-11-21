package dev.minios.ocremote.data.voice

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

internal enum class VoiceLiveHangupResult { ACCEPTED, ALREADY_ABSENT }
internal enum class VoiceLiveCleanupOutcome { SESSION_CLOSED, HANGUP_ACCEPTED, ALREADY_ABSENT, UNCONFIRMED }

/** HTTP acceptance is not the session.closed finalization event. No provider identifiers are retained here. */
internal data class VoiceLiveCleanupResult(
    val outcome: VoiceLiveCleanupOutcome,
    val attempts: Int,
    val diagnostic: VoiceDiagnostic? = null,
) {
    fun fields(): String = "outcome=${outcome.name} attempts=$attempts" +
        (diagnostic?.let { " " + it.fields() } ?: "")
}

/**
 * One ticket-owned cleanup. A retry only repeats hangup for the same captured Live ID/key;
 * it never creates a session, retries user work, or changes credentials. VoiceTicket serializes close.
 */
internal class VoiceLiveCleanup(private val hangup: suspend () -> VoiceLiveHangupResult) {
    private val finalized = AtomicBoolean()

    fun confirmFinalized() { finalized.set(true) }

    suspend fun close(): VoiceLiveCleanupResult = withContext(NonCancellable) {
        var attempts = 0
        var failure: VoiceDiagnostic? = null
        while (attempts < MAX_ATTEMPTS) {
            if (finalized.get()) return@withContext confirmed(attempts)
            attempts++
            try {
                val result = withTimeout(ATTEMPT_TIMEOUT_MS) { hangup() }
                return@withContext if (finalized.get()) confirmed(attempts)
                else VoiceLiveCleanupResult(when (result) {
                    VoiceLiveHangupResult.ACCEPTED -> VoiceLiveCleanupOutcome.HANGUP_ACCEPTED
                    VoiceLiveHangupResult.ALREADY_ABSENT -> VoiceLiveCleanupOutcome.ALREADY_ABSENT
                }, attempts)
            } catch (error: Exception) {
                failure = if (error is TimeoutCancellationException)
                    VoiceDiagnostic(VoiceStage.CLEANUP, VoiceFault.TIMEOUT)
                else voiceDiagnostic(error, VoiceStage.CLEANUP).copy(stage = VoiceStage.CLEANUP)
            }
            if (finalized.get()) return@withContext confirmed(attempts)
            if (attempts == MAX_ATTEMPTS || !retryable(requireNotNull(failure))) break
            delay(RETRY_DELAY_MS)
        }
        VoiceLiveCleanupResult(VoiceLiveCleanupOutcome.UNCONFIRMED, attempts, failure)
    }

    private fun confirmed(attempts: Int) =
        VoiceLiveCleanupResult(VoiceLiveCleanupOutcome.SESSION_CLOSED, attempts)

    private fun retryable(failure: VoiceDiagnostic): Boolean {
        if (failure.providerCode in setOf("invalid_api_key", "authentication_error", "permission_denied",
                "permission_error", "insufficient_quota", "billing_hard_limit_reached",
                "UNAUTHENTICATED", "PERMISSION_DENIED")) return false
        if (failure.fault in setOf(VoiceFault.AUTH, VoiceFault.TLS, VoiceFault.UNSUPPORTED)) return false
        return failure.fault in setOf(VoiceFault.TIMEOUT, VoiceFault.NETWORK) ||
            failure.httpStatus in setOf(408, 429, 500, 502, 503, 504)
    }

    companion object {
        // A slow acknowledgement may exceed the former 5 s cutoff. Both attempts together
        // remain bounded to 30.5 s, with local audio already stopped by the media owner.
        internal const val ATTEMPT_TIMEOUT_MS = 15_000L
        internal const val RETRY_DELAY_MS = 500L
        private const val MAX_ATTEMPTS = 2
    }
}
