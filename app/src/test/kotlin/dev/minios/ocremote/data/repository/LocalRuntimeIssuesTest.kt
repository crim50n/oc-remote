package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeIssuesTest {
    @Test fun dispatchRefusalAndSecurityRetainStageWithoutExceptionPayload() {
        val refused = runCatching { dispatchLocalRuntimeCommand { false } }.exceptionOrNull()!!
        assertEquals(LocalRuntimeIssueStage.DISPATCH, localRuntimeIssue(refused).stage)
        assertEquals(LocalRuntimeIssueReason.SERVICE_UNAVAILABLE, localRuntimeIssue(refused).reason)
        val denied = runCatching { dispatchLocalRuntimeCommand { throw SecurityException("secret-command") } }.exceptionOrNull()!!
        assertEquals(LocalRuntimeIssueReason.PERMISSION_DENIED, localRuntimeIssue(denied).reason)
        assertFalse(denied.toString().contains("secret-command"))
        assertNull(denied.cause)
        val unknown = runCatching { dispatchLocalRuntimeCommand { error("secret-command") } }.exceptionOrNull()!!
        assertEquals(LocalRuntimeIssueReason.UNKNOWN, localRuntimeIssue(unknown).reason)
        assertFalse(localRuntimeFailureDiagnostic(unknown).contains("secret-command"))
    }

    @Test fun callbackExceptionIsConsumedBeforeAnyHealthyResponseCanConfirmStart() = runTest {
        val callback = CompletableDeferred<String?>()
        callback.completeExceptionally(LocalRuntimeProbeException(LocalRuntimeProbeFailure.COMMAND_REJECTED, 7, -1))
        val error = try {
            verifyLegacyRuntimeStart("2.2.7", 1500, { true }, {
                if (callback.isCompleted) consumeLocalRuntimeStartExit { callback.await() }
                false
            }, { error("Readiness must not erase an already received callback") })
            null
        } catch (e: Exception) { e }
        val issue = localRuntimeIssue(checkNotNull(error))
        assertEquals(LocalRuntimeIssueStage.PROCESS_EXIT, issue.stage)
        assertEquals(7, issue.exitCode)
        assertEquals(-1, issue.resultCode)
    }

    @Test fun installationInspectionKeepsDispatchEvidenceInsteadOfReplacingItWithUnavailable() = runTest {
        val result = inspectLocalRuntime(Json) {
            dispatchLocalRuntimeCommand { throw SecurityException("private command") }
            "{}"
        }
        val failure = result.exceptionOrNull() as LocalRuntimeProbeException
        assertEquals(LocalRuntimeProbeFailure.PERMISSION_DENIED, failure.reason)
        assertEquals(LocalRuntimeIssueStage.DISPATCH, failure.issue.stage)
        assertEquals(LocalRuntimeIssueReason.PERMISSION_DENIED, failure.issue.reason)
        assertFalse(failure.toString().contains("private command"))
        assertNull(failure.cause)
    }

    @Test fun zeroExitBeforeReadinessIsStillExitAndNeverASuccessReceipt() = runTest {
        val error = try {
            consumeLocalRuntimeStartExit { "private startup output\nOC_REMOTE_START_ISSUE SERVE PROCESS_EXITED 0\n" }
        } catch (e: Exception) { e }
        assertEquals(LocalRuntimeIssueStage.PROCESS_EXIT, localRuntimeIssue(error).stage)
        assertEquals(LocalRuntimeIssuePhase.SERVE, localRuntimeIssue(error).phase)
        assertEquals(0, localRuntimeIssue(error).exitCode)
        assertFalse(error.toString().contains("private startup output"))
    }

    @Test fun successfulTransportCannotSupplyAnInventedNonzeroExitInItsOutput() = runTest {
        val error = try {
            consumeLocalRuntimeStartExit { "OC_REMOTE_START_ISSUE VERSION_PROBE VERSION_PROBE_FAILED 7\n" }
        } catch (e: Exception) { e }
        val issue = localRuntimeIssue(error)
        assertEquals(LocalRuntimeIssueReason.PROCESS_EXITED, issue.reason)
        assertEquals(LocalRuntimeIssuePhase.UNKNOWN, issue.phase)
        assertEquals(0, issue.exitCode)
        assertEquals(-1, issue.resultCode)
    }

    @Test fun noCallbackAndNoReceiptStayUnknownRatherThanProcessOrPermissionFailures() = runTest {
        val error = try {
            awaitLocalRuntimeCommand(100) { CompletableDeferred<String?>().await() }
            error("Expected callback timeout")
        } catch (e: LocalRuntimeProbeException) { e }
        val issue = localRuntimeIssue(error)
        assertEquals(LocalRuntimeIssueStage.CALLBACK, issue.stage)
        assertEquals(LocalRuntimeIssueReason.NO_ACKNOWLEDGEMENT, issue.reason)
        assertNull(issue.exitCode)
        assertNull(issue.resultCode)
        assertEquals(LocalStartOutcome.TIMEOUT, verifyLegacyRuntimeStart("2.2.7", 100,
            { true }, { false }, { LocalHealthObservation(false) }))
    }

    @Test fun malformedAndRefusedReceiptsAreSafeAndDistinct() {
        fun issue(text: String) = localRuntimeIssue(runCatching {
            parseLocalStartAcknowledgement(Json, text, "request", LocalServerChannel.V2)
        }.exceptionOrNull()!!)
        assertEquals(LocalRuntimeIssueReason.INVALID_RECEIPT, issue("secret invalid json").reason)
        val refused = issue("""{"schemaVersion":1,"operation":"start","requestId":"request","result":"failed","reason":"secret stderr"}""")
        assertEquals(LocalRuntimeIssueReason.COMMAND_REFUSED, refused.reason)
        assertEquals(LocalRuntimeIssuePhase.RECEIPT, refused.phase)
        assertFalse(refused.diagnostic().contains("secret"))
        assertEquals(LocalRuntimeIssueReason.INVALID_RECEIPT, issue("""{"schemaVersion":1,"operation":"start","requestId":"another","result":"failed"}""").reason)
    }

    @Test fun arbitraryFooterTextNeverBecomesAnIssueReasonOrFailureType() {
        for (output in listOf("OC_REMOTE_START_ISSUE SERVE secret 7", "OC_REMOTE_START_ISSUE HTTP PROCESS_EXITED 7",
            "OC_REMOTE_START_ISSUE SERVE PROCESS_EXITED 999", "prefix OC_REMOTE_START_ISSUE SERVE PROCESS_EXITED 7")) {
            assertNull(parseLocalRuntimeStartIssue(output, 7))
        }
        assertEquals(LocalRuntimeIssueReason.UNKNOWN, localRuntimeIssue(IllegalArgumentException("private")).reason)
    }
}
