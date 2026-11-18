package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueType
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalRuntimeStartDeadlineTest {
    private val owner = LocalRuntimeOwnedProcess("request", LocalServerChannel.V2, "2.2.7", 123L, "987",
        "12345678-1234-1234-1234-123456789abc", "a".repeat(64), "legacy-v1")

    @Test fun delayedPreflightAndPermanentWrongVersionKeepMismatchAtTheOriginalDeadline() = runTest {
        var reads = 0
        val started = testScheduler.currentTime
        val issue = expiry {
            withLocalRuntimeStartDeadline(1000) { deadline ->
                // Existing-runtime HTTP and process preflight use the same scope as readiness.
                deadline.awaitingReadiness("2.2.7")
                delay(350)
                deadline.observedHealth("2.2.7", LocalHealthObservation(false))
                awaitLocalRuntimeStartCallback(deadline, LocalRuntimeIssuePhase.PROCESS_CHECK) {
                    delay(350)
                    "stopped"
                }
                verifyLegacyRuntimeStart("2.2.7", deadline, { true }, { false }) {
                    reads++
                    LocalHealthObservation(true, "2.2.6", 200)
                }
            }
        }
        assertEquals(1000L, testScheduler.currentTime - started)
        assertEquals(1, reads)
        assertEquals(LocalRuntimeIssueStage.READINESS, issue.stage)
        assertEquals(LocalRuntimeIssueReason.VERSION_MISMATCH, issue.reason)
        assertEquals(LocalRuntimeIssuePhase.HTTP, issue.phase)
        assertEquals(200, issue.httpStatus)
        assertNull(issue.exitCode)
        assertNull(issue.resultCode)
    }

    @Test fun managedCallbackWaitBelowThirtySecondsRetainsCallbackNoAcknowledgement() = runTest {
        val started = testScheduler.currentTime
        var readinessEntered = false
        var released = false
        val pending = CompletableDeferred<String?>()
        val issue = expiry {
            withLocalRuntimeStartDeadline(900) { deadline ->
                deadline.dispatching()
                delay(200)
                try {
                    awaitLocalRuntimeStartCallback(deadline) { pending.await() }
                    readinessEntered = true
                } finally {
                    released = true
                }
            }
        }
        assertEquals(900L, testScheduler.currentTime - started)
        assertEquals(LocalRuntimeIssueStage.CALLBACK, issue.stage)
        assertEquals(LocalRuntimeIssueReason.NO_ACKNOWLEDGEMENT, issue.reason)
        assertEquals(LocalRuntimeIssuePhase.RECEIPT, issue.phase)
        assertEquals(LocalRuntimeIssueType.TERMUX, issue.type)
        assertFalse(readinessEntered)
        assertFalse(pending.isCompleted)
        assertTrue(released)
        assertNull(issue.exitCode)
        assertNull(issue.resultCode)
    }

    @Test fun managedAcknowledgementDoesNotRestartTheBudgetForReadiness() = runTest {
        val started = testScheduler.currentTime
        var healthReads = 0
        val issue = expiry {
            withLocalRuntimeStartDeadline(1000) { deadline ->
                awaitLocalRuntimeStartCallback(deadline) {
                    delay(750)
                    "fixture receipt"
                }
                verifyLocalRuntimeStart("request", LocalServerChannel.V2, deadline, owner, { true }, { owner }) {
                    healthReads++
                    LocalHealthObservation(true, "2.2.6", 200)
                }
            }
        }
        assertEquals(1000L, testScheduler.currentTime - started)
        assertEquals(1, healthReads)
        assertEquals(LocalRuntimeIssueStage.READINESS, issue.stage)
        assertEquals(LocalRuntimeIssueReason.VERSION_MISMATCH, issue.reason)
        assertEquals(200, issue.httpStatus)
    }

    @Test fun configuredCallbackBudgetAboveThirtySecondsHasNoHiddenThirtySecondTimer() = runTest {
        val result = withLocalRuntimeStartDeadline(60_000) { deadline ->
            awaitLocalRuntimeStartCallback(deadline) {
                delay(31_000)
                "fixture receipt"
            }
            verifyLocalRuntimeStart("request", LocalServerChannel.V2, deadline, owner, { true }, { owner }) {
                LocalHealthObservation(true, "2.2.7", 200)
            }
        }
        assertEquals(31_000L, testScheduler.currentTime)
        assertEquals(LocalStartOutcome.READY, result.outcome)
        assertNull(result.issue)
    }

    @Test fun completedProcessStatusCallbackDoesNotLeaveAFalseNoAcknowledgement() = runTest {
        val issue = expiry {
            withLocalRuntimeStartDeadline(500) { deadline ->
                verifyLocalRuntimeStart("request", LocalServerChannel.V2, deadline, owner, { true }, {
                    awaitLocalRuntimeStartCallback(deadline, LocalRuntimeIssuePhase.PROCESS_CHECK) { "snapshot" }
                    null
                }, { error("No accepted live owner") })
            }
        }
        assertEquals(500L, testScheduler.currentTime)
        assertEquals(LocalRuntimeIssueStage.READINESS, issue.stage)
        assertEquals(LocalRuntimeIssueReason.TIMEOUT, issue.reason)
        assertEquals(LocalRuntimeIssuePhase.PROCESS_CHECK, issue.phase)
    }

    @Test fun expiryDuringNextHttpReadKeepsTheLastCompletedMismatchAndStatus() = runTest {
        var reads = 0
        val issue = expiry {
            withLocalRuntimeStartDeadline(1000) { deadline ->
                verifyLegacyRuntimeStart("2.2.7", deadline, { true }, { false }) {
                    if (reads++ == 0) LocalHealthObservation(true, "2.2.6", 200) else awaitCancellation()
                }
            }
        }
        assertEquals(2, reads)
        assertEquals(1000L, testScheduler.currentTime)
        assertEquals(LocalRuntimeIssueReason.VERSION_MISMATCH, issue.reason)
        assertEquals(LocalRuntimeIssuePhase.HTTP, issue.phase)
        assertEquals(200, issue.httpStatus)
    }

    @Test fun preflightCallbackExpiryIsNotReportedAsHttpReadiness() = runTest {
        val issue = expiry {
            withLocalRuntimeStartDeadline(275) { deadline ->
                deadline.awaitingReadiness("2.2.7")
                deadline.observedHealth("2.2.7", LocalHealthObservation(false, httpStatus = 503))
                awaitLocalRuntimeStartCallback(deadline, LocalRuntimeIssuePhase.PROCESS_CHECK) { awaitCancellation() }
            }
        }
        assertEquals(275L, testScheduler.currentTime)
        assertEquals(LocalRuntimeIssueStage.CALLBACK, issue.stage)
        assertEquals(LocalRuntimeIssueReason.NO_ACKNOWLEDGEMENT, issue.reason)
        assertEquals(LocalRuntimeIssuePhase.PROCESS_CHECK, issue.phase)
        assertEquals(503, issue.httpStatus)
    }

    @Test fun lateReadinessCannotExtendTheBudgetOrBecomeReady() = runTest {
        var reads = 0
        val issue = expiry {
            withLocalRuntimeStartDeadline(1000) { deadline ->
                deadline.awaitingReadiness("2.2.7")
                delay(900)
                verifyLegacyRuntimeStart("2.2.7", deadline, { true }, { false }) {
                    reads++
                    LocalHealthObservation(true, "2.2.7", 200)
                }
            }
        }
        assertEquals(1000L, testScheduler.currentTime)
        assertEquals(1, reads)
        assertEquals(LocalRuntimeIssueStage.READINESS, issue.stage)
        assertEquals(LocalRuntimeIssueReason.TIMEOUT, issue.reason)
        assertEquals(200, issue.httpStatus)
    }

    @Test fun externalCancellationIsRethrownAndReleasesTheWaitingLayer() = runTest {
        var released = false
        val task = async {
            withLocalRuntimeStartDeadline(1000) { deadline ->
                try {
                    awaitLocalRuntimeStartCallback(deadline) { awaitCancellation() }
                } finally {
                    released = true
                }
            }
        }
        runCurrent()
        task.cancel(CancellationException("caller cancelled"))
        val error = try { task.await(); null } catch (e: CancellationException) { e }
        assertNotNull(error)
        assertEquals("caller cancelled", error?.message)
        assertTrue(released)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun actualCallbackFailureIsNotReclassifiedAsExpiryByVerification() = runTest {
        val callbackFailure = LocalRuntimeIssueException(LocalRuntimeIssue(LocalRuntimeIssueStage.PROCESS_EXIT,
            LocalRuntimeIssueReason.PROCESS_EXITED, exitCode = 7, resultCode = -1))
        val error = try {
            verifyLegacyRuntimeStart("2.2.7", 1000, { true }, { throw callbackFailure }) {
                LocalHealthObservation(true, "2.2.7", 200)
            }
            null
        } catch (e: LocalRuntimeIssueException) { e }
        assertSame(callbackFailure, error)
        assertEquals(0L, testScheduler.currentTime)
    }

    private suspend fun expiry(start: suspend () -> Any?): LocalRuntimeIssue {
        try {
            start()
            fail("Expected the configured startup deadline to expire")
        } catch (e: LocalRuntimeIssueException) {
            return e.issue
        }
        error("Unreachable")
    }
}
