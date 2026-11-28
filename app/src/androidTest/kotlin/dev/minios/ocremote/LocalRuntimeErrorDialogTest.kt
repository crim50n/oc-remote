package dev.minios.ocremote

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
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
        compose.onNodeWithText(context.getString(R.string.close)).assertDoesNotExist()
        val close = compose.onNodeWithContentDescription(context.getString(R.string.close)).assertIsDisplayed()
        val viewport = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).getUnclippedBoundsInRoot()
        assertTrue(close.getUnclippedBoundsInRoot().top >= viewport.bottom)
        close.performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test fun desktopCloseStaysInTheHeaderAndDoesNotInvokeRecovery() {
        var checks = 0
        var termux = 0
        var dismissals = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides true) {
                    LocalRuntimeErrorDialog(null, "Fixture failure", { checks++ }, { termux++ }, { dismissals++ })
                }
            }
        }
        val close = hasContentDescription(context.getString(R.string.close))
        compose.onAllNodes(close).assertCountEquals(1)
        val exit = compose.onNode(close).assertIsDisplayed()
        val viewport = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).getUnclippedBoundsInRoot()
        assertTrue(exit.getUnclippedBoundsInRoot().bottom <= viewport.top)
        exit.performClick()
        compose.runOnIdle {
            assertEquals(1, dismissals)
            assertEquals(0, checks)
            assertEquals(0, termux)
        }
    }
}
