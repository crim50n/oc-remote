package dev.minios.ocremote.ui.screens.home

/** Retain operation acknowledgement/uncertainty independently from automatic probe messages. */
internal fun HomeUiState.withLocalControlOutcome(message: String?, isError: Boolean = message != null,
    issue: dev.minios.ocremote.domain.model.LocalRuntimeIssue? = null): HomeUiState = copy(
    localControlOutcomeMessage = message,
    localControlOutcomeIsError = message != null && isError,
    localControlMessage = message,
    localControlIssue = issue.takeIf { message != null && isError },
)

internal fun HomeUiState.withLocalControlProbeMessage(message: String?): HomeUiState = copy(
    localControlMessage = localControlOutcomeMessage ?: message,
)
