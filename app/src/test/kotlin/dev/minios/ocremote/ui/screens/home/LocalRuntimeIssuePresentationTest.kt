package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeIssuePresentationTest {
    @Test fun runningButUnreachableDoesNotClaimADeadlineExpired() {
        val issue = LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS, LocalRuntimeIssueReason.NOT_READY)
        assertEquals(R.string.local_runtime_running_unreachable, localRuntimeIssueLabel(issue))
        assertNotEquals(localRuntimeIssueLabel(issue), localRuntimeIssueLabel(issue.copy(reason = LocalRuntimeIssueReason.TIMEOUT)))
    }
    @Test fun probeRefreshKeepsEvidenceAndAnExplicitNewActionClearsIt() {
        val issue = LocalRuntimeIssue(LocalRuntimeIssueStage.PROCESS_EXIT, LocalRuntimeIssueReason.PROCESS_EXITED, exitCode = 7)
        val failed = HomeUiState().withLocalControlOutcome("failed", issue = issue)
        assertEquals(issue, failed.withLocalControlProbeMessage("fresh state").localControlIssue)
        assertNull(failed.withLocalControlOutcome(null).localControlIssue)
    }
}
