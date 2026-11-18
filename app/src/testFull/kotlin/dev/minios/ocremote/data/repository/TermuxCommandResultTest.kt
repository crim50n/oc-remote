package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import org.junit.Assert.*
import org.junit.Test

class TermuxCommandResultTest {
    @Test fun successfulTermuxCallbackUsesMinusOneAndPreservesOutput() {
        assertEquals("1.19.3\n", acceptedTermuxOutput(0, -1, "1.19.3\n", 7))
        assertEquals("", acceptedTermuxOutput(0, -1, "", 0))
    }
    @Test fun cancellationAndMissingResultAreNotSuccessfulEvenWithZeroExit() {
        for (resultCode in listOf(0, 1, 2, Int.MIN_VALUE)) {
            val error = failure(0, resultCode, "{}", 2)
            assertEquals(if (resultCode == Int.MIN_VALUE) LocalRuntimeProbeFailure.INVALID_STATUS
                else LocalRuntimeProbeFailure.COMMAND_REJECTED, error.reason)
        }
        val error = failure(2, -1, "private output must not escape", null)
        assertEquals("stage=PROCESS_EXIT reason=PROCESS_EXITED phase=UNKNOWN type=TERMUX exitCode=2 err=-1",
            localRuntimeFailureDiagnostic(error))
        assertNull(error.cause)
    }
    @Test fun truncatedAndOversizedOutputRemainRejected() {
        assertEquals(LocalRuntimeProbeFailure.INVALID_STATUS, failure(0, -1, "{}", 20).reason)
        assertEquals(LocalRuntimeProbeFailure.INVALID_STATUS, failure(0, -1, "x".repeat(65_537), null).reason)
    }
    private fun failure(exit: Int, result: Int, output: String, length: Long?): LocalRuntimeProbeException {
        val error = runCatching { acceptedTermuxOutput(exit, result, output, length) }.exceptionOrNull()
        assertTrue(error is LocalRuntimeProbeException)
        return (error as LocalRuntimeProbeException).also {
            assertEquals(exit, it.exitCode)
            assertEquals(result.takeUnless { it == Int.MIN_VALUE }, it.resultCode)
        }
    }

    @Test fun refusedMalformedAndMissingExitHaveDifferentSafeEvidence() {
        val refused = failure(0, 3, "secret command output", null)
        assertEquals(LocalRuntimeIssueStage.CALLBACK, refused.issue.stage)
        assertEquals(LocalRuntimeIssueReason.COMMAND_REFUSED, refused.issue.reason)
        assertEquals(3, refused.issue.resultCode)
        val noExitRefusal = runCatching { acceptedTermuxOutput(null, 5, "secret", null) }.exceptionOrNull()!!
        assertEquals(LocalRuntimeIssueReason.COMMAND_REFUSED, localRuntimeIssue(noExitRefusal).reason)
        assertEquals(5, localRuntimeIssue(noExitRefusal).resultCode)
        assertNull(localRuntimeIssue(noExitRefusal).exitCode)
        val missing = runCatching { acceptedTermuxOutput(null, -1, "secret", null) }.exceptionOrNull()!!
        assertEquals(LocalRuntimeIssueReason.MALFORMED_CALLBACK, localRuntimeIssue(missing).reason)
        assertNull(localRuntimeIssue(missing).exitCode)
        assertFalse(localRuntimeFailureDiagnostic(missing).contains("secret"))
        val length = runCatching { acceptedTermuxOutput(0, -1, "secret", null, lengthValid = false) }.exceptionOrNull()!!
        assertEquals(LocalRuntimeIssueReason.MALFORMED_CALLBACK, localRuntimeIssue(length).reason)
    }

    @Test fun matchingFooterSurvivesNonzeroExitButMalformedOrTruncatedTextCannotInventCause() {
        val footer = "password=secret\nOC_REMOTE_START_ISSUE SERVE PROCESS_EXITED 7\n"
        val issue = failure(7, -1, footer, footer.length.toLong()).issue
        assertEquals("SERVE", issue.phase.name)
        assertEquals(7, issue.exitCode)
        assertFalse(issue.diagnostic().contains("secret"))
        assertEquals("UNKNOWN", failure(8, -1, footer, null).issue.phase.name)
        assertEquals(LocalRuntimeIssueReason.OUTPUT_TRUNCATED, failure(7, -1, footer, 999).issue.reason)
        assertEquals(LocalRuntimeIssueReason.COMMAND_REFUSED, failure(7, 3, footer, null).issue.reason)
    }
}
