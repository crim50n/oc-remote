package dev.minios.ocremote

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.PairingCredentials
import dev.minios.ocremote.data.api.WorkspaceDiffMode
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.screens.home.ServerDialog
import dev.minios.ocremote.ui.screens.sessions.WorktreeDialog
import dev.minios.ocremote.ui.screens.sessions.WorktreeAction
import dev.minios.ocremote.ui.screens.sessions.WorktreeOperation
import dev.minios.ocremote.ui.screens.sessions.WorktreeOperationFailure
import dev.minios.ocremote.ui.screens.sessions.WorktreeUiState
import dev.minios.ocremote.ui.screens.files.WorkspaceChangesPane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class ProjectAndPairingDialogTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test fun pairingPopulatesCredentialsAndRequiresExplicitSave() {
        var redemptions = 0
        var saved: List<String>? = null
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides true) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    ServerDialog(null, {}, { _, url, username, password, _ -> saved = listOf(url, username, password) },
                        onPair = { _, _ -> redemptions++; PairingCredentials("https://paired.example", "fixture-token") })
                }
            }
        }
        compose.onNodeWithText(label(R.string.server_pairing_input)).performTextInput("https://paired.example/auth/connect/fixture-code")
        compose.onNodeWithText(label(R.string.server_pairing_redeem)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.server_pairing_ready)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, redemptions); assertNull(saved) }
        compose.onNodeWithText(label(R.string.server_pairing_redeem)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.server_save)).performClick()
        compose.runOnIdle { assertEquals(listOf("https://paired.example", "opencode", "fixture-token"), saved) }
    }

    @Test fun projectEditorRetainsInputAfterFailureAndInitRequiresItsOwnAction() {
        var saved: List<String>? = null
        var initializations = 0
        val state = mutableStateOf(WorktreeUiState(visible = true,
            projects = listOf(Project(id = "p", worktree = "/fixture", name = "Before")), projectId = "p",
            catalogLoaded = true, entriesLoaded = true))
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides true) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    WorktreeDialog(state.value, true, {}, {}, {}, { _, _, _, _ -> }, {}, {}, {}, { _, _ -> },
                        onUpdateProject = { name, icon, color, start ->
                            saved = listOf(name, icon, color, start)
                            state.value = state.value.copy(operationFailure = WorktreeOperationFailure(
                                WorktreeOperation(WorktreeAction.SAVE_PROJECT, "/fixture"), "Fixture conflict",
                            ))
                        }, onInitializeGit = { initializations++ })
                }
            }
        }
        fun projectActions() = compose.onNodeWithContentDescription(label(R.string.worktree_project_actions)).performClick()
        projectActions()
        compose.onNodeWithText(label(R.string.project_metadata_title)).performClick()
        compose.onNodeWithText(label(R.string.project_metadata_name)).performScrollTo().performTextReplacement("After")
        compose.onNodeWithText(label(R.string.project_metadata_start)).performScrollTo().performTextReplacement("printf fixture")
        compose.onNodeWithText(label(R.string.server_save)).performClick()
        compose.runOnIdle { assertEquals(listOf("After", "", "", "printf fixture"), saved); assertEquals(0, initializations) }
        compose.onNodeWithText(label(R.string.project_metadata_name)).performScrollTo().assertTextContains("After")
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        projectActions()
        compose.onNodeWithText(label(R.string.project_git_init)).performClick()
        compose.runOnIdle { assertEquals(0, initializations) }
        compose.onNode(hasText(label(R.string.project_git_init)) and hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(1, initializations) }
    }

    @Test fun failedComparisonKeepsBaseControlsEditable() {
        var selectedBase: String? = "sentinel"
        var retriedMode: WorkspaceDiffMode? = null
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides true) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    WorkspaceChangesPane(emptyList(), WorkspaceDiffMode.BRANCH, true,
                        null, null, false, "Unknown fixture base", true,
                        onMode = { retriedMode = it }, onSelect = {}, wordWrap = true, onWordWrapChange = {},
                        base = "invalid", inferredBase = null, branches = listOf("origin/main"),
                        baseError = null, onBase = { selectedBase = it })
                }
            }
        }
        compose.onNodeWithText("Unknown fixture base").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.workspace_review_base)).performScrollTo()
            .assertIsEnabled().performTextReplacement("origin/fix")
        compose.onNodeWithText(label(R.string.workspace_review_apply)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals("origin/fix", selectedBase) }
        compose.onNodeWithText("origin/main").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("origin/main", selectedBase) }
        compose.onNodeWithText(label(R.string.retry)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(WorkspaceDiffMode.BRANCH, retriedMode); assertEquals("origin/main", selectedBase) }
        compose.onNodeWithText(label(R.string.workspace_review_default)).performScrollTo().performClick()
        compose.runOnIdle { assertNull(selectedBase) }
    }
}
