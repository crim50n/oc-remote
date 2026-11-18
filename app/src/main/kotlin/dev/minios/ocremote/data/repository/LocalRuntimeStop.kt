package dev.minios.ocremote.data.repository

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal enum class LocalStopOutcome { STOPPED, UNACKNOWLEDGED, STALE, TIMEOUT }

internal data class LocalStopVerification(
    val outcome: LocalStopOutcome,
    val snapshot: LocalRuntimeSnapshot? = null,
)

/** Both command acknowledgement and authoritative process absence are required; HTTP failure alone says nothing. */
internal suspend fun verifyLocalRuntimeStop(
    timeoutMs: Long,
    isCurrent: () -> Boolean,
    dispatch: suspend () -> Boolean,
    observeSnapshot: suspend () -> LocalRuntimeSnapshot?,
    observeHealth: suspend () -> LocalHealthObservation,
): LocalStopVerification = withTimeoutOrNull(timeoutMs) {
    if (!isCurrent()) return@withTimeoutOrNull LocalStopVerification(LocalStopOutcome.STALE)
    val acknowledged = dispatch()
    if (!isCurrent()) return@withTimeoutOrNull LocalStopVerification(LocalStopOutcome.STALE)
    if (!acknowledged) return@withTimeoutOrNull LocalStopVerification(LocalStopOutcome.UNACKNOWLEDGED)
    fun LocalRuntimeSnapshot?.stopped(): Boolean = this != null && runningState == "stopped" &&
        ownedProcess == null && !installation.lifecycleBusy
    while (true) {
        val snapshot = observeSnapshot()
        if (!isCurrent()) return@withTimeoutOrNull LocalStopVerification(LocalStopOutcome.STALE)
        if (snapshot.stopped()) {
            val health = observeHealth()
            if (!isCurrent()) return@withTimeoutOrNull LocalStopVerification(LocalStopOutcome.STALE)
            if (!health.healthy) {
                val confirmed = observeSnapshot()
                if (!isCurrent()) return@withTimeoutOrNull LocalStopVerification(LocalStopOutcome.STALE)
                if (confirmed.stopped()) return@withTimeoutOrNull LocalStopVerification(LocalStopOutcome.STOPPED, confirmed)
            }
        }
        delay(500)
    }
    @Suppress("UNREACHABLE_CODE")
    error("Unreachable")
} ?: LocalStopVerification(LocalStopOutcome.TIMEOUT)
