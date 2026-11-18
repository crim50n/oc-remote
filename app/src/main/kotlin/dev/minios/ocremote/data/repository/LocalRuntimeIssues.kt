package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueType
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure

internal class LocalRuntimeIssueException(val issue: LocalRuntimeIssue) : Exception(issue.diagnostic())

/** Unknown stays unknown. Never copy arbitrary class names, messages, output or nested causes. */
internal fun localRuntimeIssue(error: Throwable, stage: LocalRuntimeIssueStage = LocalRuntimeIssueStage.READINESS): LocalRuntimeIssue = when (error) {
    is LocalRuntimeIssueException -> error.issue
    is LocalRuntimeProbeException -> error.issue
    is LocalRuntimeActionException -> error.issue
    is SecurityException -> LocalRuntimeIssue(stage, LocalRuntimeIssueReason.PERMISSION_DENIED,
        type = LocalRuntimeIssueType.SECURITY)
    is IllegalStateException -> LocalRuntimeIssue(stage, LocalRuntimeIssueReason.UNKNOWN,
        type = LocalRuntimeIssueType.ILLEGAL_STATE)
    is IllegalArgumentException -> LocalRuntimeIssue(stage, LocalRuntimeIssueReason.UNKNOWN,
        type = LocalRuntimeIssueType.ILLEGAL_ARGUMENT)
    is java.io.IOException -> LocalRuntimeIssue(stage, LocalRuntimeIssueReason.UNKNOWN,
        type = LocalRuntimeIssueType.IO)
    else -> LocalRuntimeIssue(stage, LocalRuntimeIssueReason.UNKNOWN)
}

internal fun localRuntimeProbeIssue(reason: LocalRuntimeProbeFailure, exit: Int?, result: Int?): LocalRuntimeIssue =
    LocalRuntimeIssue(LocalRuntimeIssueStage.CALLBACK, when (reason) {
        LocalRuntimeProbeFailure.PERMISSION_DENIED -> LocalRuntimeIssueReason.PERMISSION_DENIED
        LocalRuntimeProbeFailure.TIMEOUT -> LocalRuntimeIssueReason.NO_ACKNOWLEDGEMENT
        LocalRuntimeProbeFailure.COMMAND_REJECTED -> if (result == -1 && exit != null && exit != 0)
            LocalRuntimeIssueReason.PROCESS_EXITED else LocalRuntimeIssueReason.COMMAND_REFUSED
        LocalRuntimeProbeFailure.INVALID_STATUS -> LocalRuntimeIssueReason.MALFORMED_CALLBACK
        LocalRuntimeProbeFailure.UNAVAILABLE -> LocalRuntimeIssueReason.UNKNOWN
    }, type = LocalRuntimeIssueType.TERMUX, exitCode = exit, resultCode = result).let {
        if (it.reason == LocalRuntimeIssueReason.PROCESS_EXITED) it.copy(stage = LocalRuntimeIssueStage.PROCESS_EXIT) else it
    }

/** Only exact bridge-generated phase/reason pairs are retained; arbitrary CLI text is discarded. */
internal fun parseLocalRuntimeStartIssue(output: String, exitCode: Int?, resultCode: Int? = null): LocalRuntimeIssue? {
    if (output.length > 65_536) return null
    val match = Regex("OC_REMOTE_START_ISSUE ([A-Z_]+) ([A-Z_]+) ([0-9]{1,3})")
        .matchEntire(output.trimEnd('\r', '\n').substringAfterLast('\n')) ?: return null
    val code = match.groupValues[3].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
    if (exitCode != null && code != exitCode) return null
    val phase = LocalRuntimeIssuePhase.entries.find { it.name == match.groupValues[1] } ?: return null
    val reason = LocalRuntimeIssueReason.entries.find { it.name == match.groupValues[2] } ?: return null
    val allowed = when (phase) {
        LocalRuntimeIssuePhase.VERSION_PROBE -> reason in listOf(LocalRuntimeIssueReason.VERSION_PROBE_FAILED,
            LocalRuntimeIssueReason.VERSION_CHANGED, LocalRuntimeIssueReason.BINARY_MISSING)
        LocalRuntimeIssuePhase.PROCESS_CHECK -> reason in listOf(LocalRuntimeIssueReason.CONTROLLER_CHANGED,
            LocalRuntimeIssueReason.PROCESS_BUSY, LocalRuntimeIssueReason.PORT_IN_USE)
        LocalRuntimeIssuePhase.SERVE, LocalRuntimeIssuePhase.PROOT -> reason == LocalRuntimeIssueReason.PROCESS_EXITED
        else -> false
    }
    return if (allowed) LocalRuntimeIssue(LocalRuntimeIssueStage.PROCESS_EXIT, reason, phase,
        LocalRuntimeIssueType.SHELL, code, resultCode) else null
}

/** Direct serve has no finite success receipt: even a zero exit before readiness is a process exit. */
internal suspend fun consumeLocalRuntimeStartExit(result: suspend () -> String?): Nothing {
    val output = result()
        ?: throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.INVALID_STATUS)
    // A returned string passed the Termux validator: its actual exit/Errno are 0/-1.
    throw LocalRuntimeIssueException(parseLocalRuntimeStartIssue(output, 0, -1)
        ?: LocalRuntimeIssue(LocalRuntimeIssueStage.PROCESS_EXIT, LocalRuntimeIssueReason.PROCESS_EXITED,
            type = LocalRuntimeIssueType.TERMUX, exitCode = 0, resultCode = -1))
}

internal fun dispatchLocalRuntimeCommand(dispatch: () -> Boolean) {
    val accepted = try {
        dispatch()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        throw LocalRuntimeIssueException(localRuntimeIssue(e, LocalRuntimeIssueStage.DISPATCH))
    }
    if (!accepted) throw LocalRuntimeIssueException(LocalRuntimeIssue(LocalRuntimeIssueStage.DISPATCH,
        LocalRuntimeIssueReason.SERVICE_UNAVAILABLE, type = LocalRuntimeIssueType.SERVICE))
}
