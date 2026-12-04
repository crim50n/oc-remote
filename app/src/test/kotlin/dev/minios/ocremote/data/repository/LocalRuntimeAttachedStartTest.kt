package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalRuntimeAttachedStartTest {
    private val owner = LocalRuntimeOwnedProcess("my-attempt", LocalServerChannel.V2, "2.2.7", 123L, "987",
        "12345678-1234-1234-1234-123456789abc", "a".repeat(64), "legacy-v1")
    private val healthy = LocalHealthObservation(true, owner.version, 200)

    @Test fun markerReadTreatsAbsentFileAsPendingAndRequiresExactContent() = runTest {
        val missing = LocalRuntimeProbeException(LocalRuntimeProbeFailure.COMMAND_REJECTED, 1, -1)
        assertFalse(readLocalRuntimeStartAcknowledgement { throw missing })
        assertTrue(readLocalRuntimeStartAcknowledgement { "acknowledged\n" })
        for (invalid in listOf("", "not acknowledged\n", "acknowledged\nextra\n")) {
            val failure = runCatching { readLocalRuntimeStartAcknowledgement { invalid } }.exceptionOrNull()
            assertEquals(LocalRuntimeProbeFailure.INVALID_STATUS, (failure as? LocalRuntimeProbeException)?.reason)
        }
        val rejected = LocalRuntimeProbeException(LocalRuntimeProbeFailure.COMMAND_REJECTED, 1, 2)
        assertSame(rejected, runCatching { readLocalRuntimeStartAcknowledgement { throw rejected } }.exceptionOrNull())
    }

    @Test fun confirmsReadinessWithoutWaitingForTermuxToExitAndIgnoresAnotherRequest() = runTest {
        val commandExit = CompletableDeferred<String?>()
        var processReads = 0
        var healthReads = 0
        val result = withLocalRuntimeStartDeadline(3_000) { deadline ->
            whileLocalRuntimeCommandRuns(commandExit) {
                verifyDispatchedLocalRuntimeStart(owner.attemptId, owner.channel, deadline, { true }, {
                    when (processReads++) {
                        0 -> owner.copy(attemptId = "other", pid = 124L)
                        1 -> null
                        else -> owner
                    }
                }) {
                    healthReads++
                    healthy
                }
            }
        }
        assertEquals(LocalStartOutcome.READY, result.outcome)
        assertEquals(owner, result.process)
        assertEquals(4, processReads)
        assertEquals(1, healthReads)
        assertFalse(commandExit.isCompleted)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test fun sameRequestWithDifferentProcessIdentityCannotReplaceAcknowledgedOwner() = runTest {
        var processReads = 0
        val failure = captureIssue {
            withLocalRuntimeStartDeadline(1_100) { deadline ->
                verifyDispatchedLocalRuntimeStart(owner.attemptId, owner.channel, deadline, { true }, {
                    if (processReads++ == 0) owner else owner.copy(pid = 4321L, startTicks = "9999")
                }) { healthy }
            }
        }
        assertEquals(LocalRuntimeIssueStage.READINESS, failure.stage)
        assertEquals(LocalRuntimeIssueReason.TIMEOUT, failure.reason)
        assertEquals(LocalRuntimeIssuePhase.PROCESS_CHECK, failure.phase)
        assertEquals(1_100L, testScheduler.currentTime)
    }

    @Test fun reportsEarlyExitImmediatelyEvenWhileStatusNeverReturns() = runTest {
        val commandExit = CompletableDeferred<String?>()
        val waitingInStatus = CompletableDeferred<Unit>()
        var probeReleased = false
        val launch = async {
            captureIssue {
                withLocalRuntimeStartDeadline(8_000) { deadline ->
                    whileLocalRuntimeCommandRuns(commandExit) {
                        verifyDispatchedLocalRuntimeStart(owner.attemptId, owner.channel, deadline, { true }, {
                            waitingInStatus.complete(Unit)
                            try { awaitCancellation() } finally { probeReleased = true }
                        }) { error("No acknowledged owner") }
                    }
                }
            }
        }
        waitingInStatus.await()
        delay(37)
        // Even a perfectly formatted receipt cannot make an exited Termux command a success.
        commandExit.complete("""{"schemaVersion":1,"operation":"start","result":"started"}""")
        val issue = launch.await()
        assertEquals(LocalRuntimeIssueReason.PROCESS_EXITED, issue.reason)
        assertEquals(0, issue.exitCode)
        assertEquals(37L, testScheduler.currentTime)
        assertTrue(probeReleased)
    }

    @Test fun termuxFailureDuringHealthPreemptsReadinessAndDoesNotInventTheCause() = runTest {
        val commandExit = CompletableDeferred<String?>()
        val termuxIssue = localRuntimeProbeIssue(LocalRuntimeProbeFailure.COMMAND_REJECTED, 7, -1)
        val issue = captureIssue {
            withLocalRuntimeStartDeadline(4_000) { deadline ->
                whileLocalRuntimeCommandRuns(commandExit) {
                    verifyDispatchedLocalRuntimeStart(owner.attemptId, owner.channel, deadline, { true }, { owner }) {
                        commandExit.completeExceptionally(LocalRuntimeIssueException(termuxIssue))
                        healthy
                    }
                }
            }
        }
        assertEquals(termuxIssue, issue)
    }

    @Test fun alreadyRejectedCommandDoesNotDispatchAStatusProbe() = runTest {
        val commandExit = CompletableDeferred<String?>()
        val failure = localRuntimeProbeIssue(LocalRuntimeProbeFailure.COMMAND_REJECTED, null, 2)
        commandExit.completeExceptionally(LocalRuntimeIssueException(failure))
        val issue = captureIssue {
            whileLocalRuntimeCommandRuns(commandExit) { error("No status probe after explicit rejection") }
        }
        assertEquals(failure, issue)
    }

    @Test fun transientStatusExitsBeforeAndAfterHealthAreRetriedWhileTheLauncherKeepsRunning() = runTest {
        val commandExit = CompletableDeferred<String?>()
        var statusReads = 0
        var healthReads = 0
        val result = withLocalRuntimeStartDeadline(3_000) { deadline ->
            whileLocalRuntimeCommandRuns(commandExit) {
                verifyDispatchedLocalRuntimeStart(owner.attemptId, owner.channel, deadline, { true }, {
                    if (statusReads++ in setOf(0, 2)) {
                        throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.COMMAND_REJECTED, 1, -1)
                    }
                    owner
                }) {
                    healthReads++
                    healthy
                }
            }
        }
        assertEquals(LocalStartOutcome.READY, result.outcome)
        assertEquals(owner, result.process)
        assertEquals(5, statusReads)
        assertEquals(2, healthReads)
        assertFalse(commandExit.isCompleted)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test fun repeatedStatusExitExpiresAtOriginalDeadlineWithoutReportingServerExit() = runTest {
        val commandExit = CompletableDeferred<String?>()
        var statusReads = 0
        val issue = captureIssue {
            withLocalRuntimeStartDeadline(1_100) { deadline ->
                whileLocalRuntimeCommandRuns(commandExit) {
                    verifyDispatchedLocalRuntimeStart(owner.attemptId, owner.channel, deadline, { true }, {
                        statusReads++
                        throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.COMMAND_REJECTED, 7, -1)
                    }) { error("No live owner; do not infer readiness from HTTP") }
                }
            }
        }
        assertEquals(3, statusReads)
        assertEquals(1_100L, testScheduler.currentTime)
        assertEquals(LocalRuntimeIssueStage.CALLBACK, issue.stage)
        assertEquals(LocalRuntimeIssueReason.PROCESS_UNAVAILABLE, issue.reason)
        assertEquals(LocalRuntimeIssuePhase.PROCESS_CHECK, issue.phase)
        assertEquals(7, issue.exitCode)
        assertFalse(commandExit.isCompleted)
    }

    @Test fun cancellingObservationLeavesTheIndependentTermuxTaskAlone() = runTest {
        val commandExit = CompletableDeferred<String?>()
        var cancelled = false
        val observer = async {
            whileLocalRuntimeCommandRuns(commandExit) {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        runCurrent()
        observer.cancelAndJoin()
        assertTrue(cancelled)
        assertFalse(commandExit.isCompleted)
    }

    private suspend fun captureIssue(block: suspend () -> Any?) = try {
        block()
        error("Expected an unconfirmed start")
    } catch (failure: LocalRuntimeIssueException) {
        failure.issue
    }
}
