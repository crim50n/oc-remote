package dev.minios.ocremote.domain.model

/** Safe runtime evidence for UI and diagnostics. No command, path, output or exception message. */
enum class LocalRuntimeIssueStage { DISPATCH, CALLBACK, PROCESS_EXIT, READINESS }
enum class LocalRuntimeIssuePhase { UNKNOWN, PROCESS_CHECK, VERSION_PROBE, PROOT, SERVE, RECEIPT, HTTP }
enum class LocalRuntimeIssueType { UNKNOWN, SECURITY, ILLEGAL_STATE, ILLEGAL_ARGUMENT, IO, SERVICE, TERMUX, SHELL, HTTP }
enum class LocalRuntimeIssueReason {
    UNKNOWN, PERMISSION_DENIED, SERVICE_UNAVAILABLE, COMMAND_REFUSED, MALFORMED_CALLBACK,
    OUTPUT_TRUNCATED, NO_ACKNOWLEDGEMENT, INVALID_RECEIPT, PROCESS_EXITED, VERSION_PROBE_FAILED,
    VERSION_CHANGED, VERSION_MISMATCH, CONTROLLER_CHANGED, BINARY_MISSING, PROCESS_BUSY, PROCESS_UNAVAILABLE,
    AMBIGUOUS_PROCESS, PORT_IN_USE, AUTHENTICATION, NOT_READY, TIMEOUT, CONFIGURATION_CHANGED,
}

data class LocalRuntimeIssue(
    val stage: LocalRuntimeIssueStage,
    val reason: LocalRuntimeIssueReason,
    val phase: LocalRuntimeIssuePhase = LocalRuntimeIssuePhase.UNKNOWN,
    val type: LocalRuntimeIssueType = LocalRuntimeIssueType.UNKNOWN,
    val exitCode: Int? = null,
    /** Termux Errno; -1 is success, independently of the process exit code. */
    val resultCode: Int? = null,
    val httpStatus: Int? = null,
) {
    fun diagnostic(): String = buildString {
        append("stage=").append(stage.name).append(" reason=").append(reason.name)
        append(" phase=").append(phase.name).append(" type=").append(type.name)
        exitCode?.let { append(" exitCode=").append(it) }
        resultCode?.let { append(" err=").append(it) }
        httpStatus?.let { append(" httpStatus=").append(it) }
    }
}
