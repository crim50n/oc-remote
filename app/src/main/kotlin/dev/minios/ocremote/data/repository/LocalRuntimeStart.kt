package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Validated live process acknowledgement, separate from an installed executable or an HTTP listener. */
internal data class LocalRuntimeOwnedProcess(
    val attemptId: String,
    val channel: LocalServerChannel,
    val version: String,
    val pid: Long,
    val startTicks: String,
    val bootId: String,
    val cmdlineSha256: String,
    val profile: String,
)

internal enum class LocalStartOutcome { READY, STALE, UNACKNOWLEDGED, TIMEOUT }

/** Evidence for the one enclosing startup timer; entering a new phase never starts another timer. */
internal class LocalRuntimeStartDeadline {
    var timeoutIssue = LocalRuntimeIssue(LocalRuntimeIssueStage.DISPATCH, LocalRuntimeIssueReason.TIMEOUT)
        private set
    private var lastHealth: LocalHealthObservation? = null
    private var expectedVersion: String? = null

    fun dispatching() {
        timeoutIssue = LocalRuntimeIssue(LocalRuntimeIssueStage.DISPATCH, LocalRuntimeIssueReason.TIMEOUT)
    }

    fun awaitingCallback(phase: LocalRuntimeIssuePhase = LocalRuntimeIssuePhase.RECEIPT) {
        timeoutIssue = LocalRuntimeIssue(LocalRuntimeIssueStage.CALLBACK, LocalRuntimeIssueReason.NO_ACKNOWLEDGEMENT,
            phase, LocalRuntimeIssueType.TERMUX, httpStatus = lastHealth?.httpStatus)
    }

    fun awaitingReadiness(expectedVersion: String, phase: LocalRuntimeIssuePhase = LocalRuntimeIssuePhase.HTTP) {
        this.expectedVersion = expectedVersion
        val health = lastHealth
        timeoutIssue = LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS, when {
            health?.httpStatus in listOf(401, 403) -> LocalRuntimeIssueReason.AUTHENTICATION
            health?.healthy == true && health.version != expectedVersion -> LocalRuntimeIssueReason.VERSION_MISMATCH
            else -> LocalRuntimeIssueReason.TIMEOUT
        }, phase, if (phase == LocalRuntimeIssuePhase.HTTP) LocalRuntimeIssueType.HTTP else LocalRuntimeIssueType.UNKNOWN,
            httpStatus = health?.httpStatus)
    }

    fun observedHealth(expectedVersion: String, health: LocalHealthObservation) {
        lastHealth = health
        awaitingReadiness(expectedVersion)
    }

    fun observedHealth(health: LocalHealthObservation) {
        lastHealth = health
        expectedVersion?.let { awaitingReadiness(it) }
    }
}

/** Only this timer owns configured startup expiry. Parent cancellation is not converted to a failure. */
internal suspend fun <T> withLocalRuntimeStartDeadline(
    timeoutMs: Long,
    start: suspend (LocalRuntimeStartDeadline) -> T,
): T {
    require(timeoutMs > 0)
    val deadline = LocalRuntimeStartDeadline()
    val completed = withTimeoutOrNull(timeoutMs) {
        Result.success(start(deadline).also { currentCoroutineContext().ensureActive() })
    }
    currentCoroutineContext().ensureActive()
    if (completed == null) throw LocalRuntimeIssueException(deadline.timeoutIssue)
    return completed.getOrThrow()
}

internal suspend fun awaitLocalRuntimeStartCallback(
    deadline: LocalRuntimeStartDeadline,
    phase: LocalRuntimeIssuePhase = LocalRuntimeIssuePhase.RECEIPT,
    result: suspend () -> String?,
): String {
    deadline.awaitingCallback(phase)
    currentCoroutineContext().ensureActive()
    val text = result() ?: throw LocalRuntimeProbeException(
        dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure.INVALID_STATUS)
    currentCoroutineContext().ensureActive()
    return text
}

internal data class LocalStartVerification(
    val outcome: LocalStartOutcome,
    val process: LocalRuntimeOwnedProcess? = null,
    val legacyVersion: String? = null,
    val issue: LocalRuntimeIssue? = when (outcome) {
        LocalStartOutcome.READY -> null
        LocalStartOutcome.STALE -> LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS,
            LocalRuntimeIssueReason.CONFIGURATION_CHANGED)
        LocalStartOutcome.UNACKNOWLEDGED -> LocalRuntimeIssue(LocalRuntimeIssueStage.CALLBACK,
            LocalRuntimeIssueReason.NO_ACKNOWLEDGEMENT)
        LocalStartOutcome.TIMEOUT -> LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS, LocalRuntimeIssueReason.TIMEOUT)
    },
)

/** A successful service dispatch is deliberately not one of the readiness inputs. */
internal suspend fun verifyLocalRuntimeStart(
    attemptId: String,
    channel: LocalServerChannel,
    timeoutMs: Long,
    acknowledgement: LocalRuntimeOwnedProcess?,
    isCurrent: () -> Boolean,
    observeOwnedProcess: suspend () -> LocalRuntimeOwnedProcess?,
    observeHealth: suspend () -> LocalHealthObservation,
): LocalStartVerification {
    val deadline = LocalRuntimeStartDeadline()
    return withTimeoutOrNull(timeoutMs) {
        verifyLocalRuntimeStart(attemptId, channel, deadline, acknowledgement, isCurrent, observeOwnedProcess, observeHealth)
    } ?: LocalStartVerification(LocalStartOutcome.TIMEOUT, issue = deadline.timeoutIssue)
}

internal suspend fun verifyLocalRuntimeStart(
    attemptId: String,
    channel: LocalServerChannel,
    deadline: LocalRuntimeStartDeadline,
    acknowledgement: LocalRuntimeOwnedProcess?,
    isCurrent: () -> Boolean,
    observeOwnedProcess: suspend () -> LocalRuntimeOwnedProcess?,
    observeHealth: suspend () -> LocalHealthObservation,
): LocalStartVerification {
    if (acknowledgement == null || acknowledgement.attemptId != attemptId || acknowledgement.channel != channel) {
        return LocalStartVerification(LocalStartOutcome.UNACKNOWLEDGED)
    }
    while (true) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
        deadline.awaitingReadiness(acknowledgement.version, LocalRuntimeIssuePhase.PROCESS_CHECK)
        val process = observeOwnedProcess()
        deadline.awaitingReadiness(acknowledgement.version, LocalRuntimeIssuePhase.PROCESS_CHECK)
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
        if (process != null && process == acknowledgement && process.channel == channel &&
            LocalServerChannel.fromVersion(process.version) == channel) {
            deadline.awaitingReadiness(process.version)
            val health = observeHealth()
            deadline.observedHealth(process.version, health)
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
            if (health.healthy && health.version == process.version) {
                // Reject replacement/exit while HTTP was in flight; disk identity is not used here.
                deadline.awaitingReadiness(process.version, LocalRuntimeIssuePhase.PROCESS_CHECK)
                val confirmed = observeOwnedProcess()
                deadline.awaitingReadiness(process.version, LocalRuntimeIssuePhase.PROCESS_CHECK)
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
                if (confirmed == process) return LocalStartVerification(LocalStartOutcome.READY, process)
            }
        }
        delay(500)
    }
}
