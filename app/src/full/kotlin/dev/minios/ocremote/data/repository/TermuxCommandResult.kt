package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueType

/** Termux Errno uses Activity.RESULT_OK (-1), not a POSIX zero exit code, for transport success. */
internal fun acceptedTermuxOutput(
    exitCode: Int?, resultCode: Int?, output: String, originalLength: Long?, lengthValid: Boolean = true,
): String {
    val exit = exitCode?.takeUnless { it == Int.MIN_VALUE }
    val result = resultCode?.takeUnless { it == Int.MIN_VALUE }
    val truncated = output.length > 65_536 ||
        (originalLength != null && originalLength != output.length.toLong())
    val failure = when {
        result == null || (result == -1 && (exit == null || !lengthValid)) -> LocalRuntimeProbeFailure.INVALID_STATUS
        result != -1 || exit != 0 -> LocalRuntimeProbeFailure.COMMAND_REJECTED
        truncated -> LocalRuntimeProbeFailure.INVALID_STATUS
        else -> null
    }
    if (failure != null) {
        val issue = when {
            result == null || (result == -1 && (exit == null || !lengthValid)) -> LocalRuntimeIssue(LocalRuntimeIssueStage.CALLBACK,
                LocalRuntimeIssueReason.MALFORMED_CALLBACK, type = LocalRuntimeIssueType.TERMUX,
                exitCode = exit, resultCode = result)
            result != -1 -> localRuntimeProbeIssue(failure, exit, result)
            truncated -> LocalRuntimeIssue(LocalRuntimeIssueStage.CALLBACK, LocalRuntimeIssueReason.OUTPUT_TRUNCATED,
                type = LocalRuntimeIssueType.TERMUX, exitCode = exit, resultCode = result)
            else -> parseLocalRuntimeStartIssue(output, exit, result) ?: localRuntimeProbeIssue(failure, exit, result)
        }
        throw LocalRuntimeProbeException(failure, exit, result, issue)
    }
    return output
}
