package dev.minios.ocremote

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.ui.screens.home.LocalRuntimeErrorDialog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class LocalRuntimeErrorDialogTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun processFailureShowsEvidenceInsteadOfGeneralManagement() {
        val issue = LocalRuntimeIssue(LocalRuntimeIssueStage.PROCESS_EXIT, LocalRuntimeIssueReason.PROCESS_EXITED,
            LocalRuntimeIssuePhase.SERVE, LocalRuntimeIssueType.SHELL, exitCode = 7, resultCode = -1)
        var checks = 0
        compose.setContent { MaterialTheme { LocalRuntimeErrorDialog(issue, "generic failure", { checks++ }, {}, {}) } }
        compose.onNodeWithText("generic failure").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.local_issue_process_exited)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.local_issue_exit_code, 7)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.local_runtime_check)).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, checks) }
    }

    @Test fun longErrorBodyDoesNotPushTitleOrActionsOffScreen() {
        var dismissals = 0
        compose.setContent {
            MaterialTheme {
                LocalRuntimeErrorDialog(null, "Fixture diagnostic line\n".repeat(120), {}, {}, { dismissals++ })
            }
        }
        compose.onNodeWithText(context.getString(R.string.local_runtime_error_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.local_runtime_open_termux)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.local_runtime_check)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.close)).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }
}
