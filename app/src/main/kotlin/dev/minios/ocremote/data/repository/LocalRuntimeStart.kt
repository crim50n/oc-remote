package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueType
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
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

    fun observedOwnerProbeFailure(error: Exception) {
        // The probe is a different Termux command from the launcher. Its exit is not the server's.
        if (error !is LocalRuntimeProbeException && error !is LocalRuntimeIssueException) throw error
        val issue = localRuntimeIssue(error)
        val probeIssue = issue.copy(
            stage = if (issue.stage == LocalRuntimeIssueStage.DISPATCH) issue.stage else LocalRuntimeIssueStage.CALLBACK,
            reason = if (issue.stage == LocalRuntimeIssueStage.PROCESS_EXIT) LocalRuntimeIssueReason.PROCESS_UNAVAILABLE
                else issue.reason,
            phase = LocalRuntimeIssuePhase.PROCESS_CHECK,
        )
        if (probeIssue.reason == LocalRuntimeIssueReason.PERMISSION_DENIED) throw LocalRuntimeIssueException(probeIssue)
        timeoutIssue = probeIssue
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

/** cat exits 1 while the marker is absent/unreadable. Neither condition proves startup or exit. */
internal suspend fun readLocalRuntimeStartAcknowledgement(read: suspend () -> String): Boolean {
    val marker = try {
        read()
    } catch (e: LocalRuntimeProbeException) {
        if (e.reason == LocalRuntimeProbeFailure.COMMAND_REJECTED && e.exitCode == 1 && e.resultCode == -1) return false
        throw e
    }
    if (marker.trimEnd('\r', '\n') != "acknowledged") {
        throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.INVALID_STATUS)
    }
    return true
}

/** A tracked Termux command's callback is terminal, even with exit 0. Cancel only observation. */
internal suspend fun <T> whileLocalRuntimeCommandRuns(
    commandResult: Deferred<String?>,
    observe: suspend () -> T,
): T = supervisorScope {
    if (commandResult.isCompleted) consumeLocalRuntimeStartExit { commandResult.await() }
    val observation = async { observe() }
    try {
        select {
            commandResult.onAwait { consumeLocalRuntimeStartExit { it } }
            observation.onAwait {
                if (commandResult.isCompleted) consumeLocalRuntimeStartExit { commandResult.await() }
                it
            }
        }
    } finally {
        observation.cancel()
    }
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
    return verifyLocalRuntimeStartWithStatus(attemptId, channel, deadline, acknowledgement,
        isCurrent, observeOwnedProcess, observeHealth, retryProbeFailures = false)
}

/** [observeAcknowledgedOwner] has checked the exact attempt's controller acknowledgement on disk. */
internal suspend fun verifyDispatchedLocalRuntimeStart(
    attemptId: String,
    channel: LocalServerChannel,
    deadline: LocalRuntimeStartDeadline,
    isCurrent: () -> Boolean,
    observeAcknowledgedOwner: suspend () -> LocalRuntimeOwnedProcess?,
    observeHealth: suspend () -> LocalHealthObservation,
): LocalStartVerification = verifyLocalRuntimeStartWithStatus(attemptId, channel, deadline, null,
    isCurrent, observeAcknowledgedOwner, observeHealth, retryProbeFailures = true)

private suspend fun verifyLocalRuntimeStartWithStatus(
    attemptId: String,
    channel: LocalServerChannel,
    deadline: LocalRuntimeStartDeadline,
    initialOwner: LocalRuntimeOwnedProcess?,
    isCurrent: () -> Boolean,
    observeOwnedProcess: suspend () -> LocalRuntimeOwnedProcess?,
    observeHealth: suspend () -> LocalHealthObservation,
    retryProbeFailures: Boolean,
): LocalStartVerification {
    var acknowledged = initialOwner
    fun awaitingOwner() {
        val owner = acknowledged
        if (owner == null) deadline.awaitingCallback()
        else deadline.awaitingReadiness(owner.version, LocalRuntimeIssuePhase.PROCESS_CHECK)
    }
    suspend fun readOwner(): LocalRuntimeOwnedProcess? {
        awaitingOwner()
        return try {
            observeOwnedProcess().also { awaitingOwner() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!retryProbeFailures) throw e
            deadline.observedOwnerProbeFailure(e)
            null
        }
    }
    while (true) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
        val process = readOwner()
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
        if (process != null && process.attemptId == attemptId && process.channel == channel &&
            LocalServerChannel.fromVersion(process.version) == channel) {
            if (acknowledged == null) acknowledged = process
            if (process == acknowledged) {
                deadline.awaitingReadiness(process.version)
                val health = observeHealth()
                deadline.observedHealth(process.version, health)
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
                if (health.healthy && health.version == process.version) {
                    // Reject replacement/exit while HTTP was in flight; disk version is not used here.
                    val confirmed = readOwner()
                    currentCoroutineContext().ensureActive()
                    if (!isCurrent()) return LocalStartVerification(LocalStartOutcome.STALE)
                    if (confirmed == process) return LocalStartVerification(LocalStartOutcome.READY, process)
                }
            }
        }
        delay(500)
    }
}
