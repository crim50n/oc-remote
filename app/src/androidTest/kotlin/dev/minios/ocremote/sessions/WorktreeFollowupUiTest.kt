package dev.minios.ocremote.sessions

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.WorkspaceWorktree
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.sessions.WorktreeAction
import dev.minios.ocremote.ui.screens.sessions.WorktreeDialog
import dev.minios.ocremote.ui.screens.sessions.WorktreeMoveOutcome
import dev.minios.ocremote.ui.screens.sessions.WorktreeOperation
import dev.minios.ocremote.ui.screens.sessions.WorktreeOperationFailure
import dev.minios.ocremote.ui.screens.sessions.WorktreeUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class WorktreeFollowupUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val first = Project(id = "first", worktree = "/repos/one", name = "Fixture project")
    private val second = Project(id = "second", worktree = "/repos/two", name = "Fixture project")
    private val checkout = WorkspaceWorktree("/worktrees/feature", "Feature checkout", "feature/widget")
    private val session = Session(id = "s", title = "Review sidebar", projectId = first.id,
        directory = first.worktree, time = Session.Time(1L, 1L))
    private val loaded = WorktreeUiState(
        visible = true, v2 = true, canMove = true, catalogLoaded = true, entriesLoaded = true,
        projects = listOf(first, second), projectId = first.id, worktrees = listOf(checkout),
    )
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val captureEnabled get() = InstrumentationRegistry.getArguments().getString("captureFollowupUi") == "true"
    private fun text(id: Int, vararg args: Any) = compose.activity.getString(id, *args)
    private fun action(id: Int) = compose.onNode(hasText(text(id)) and hasClickAction())

    @Test fun listFirstAndMoveDestinationStates() {
        val state = mutableStateOf(loaded)
        var newSessions = 0
        var dismissals = 0
        var refreshes = 0
        var requestedDirectory: String? = null
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, true, onDismiss = { dismissals++ }, onProject = {
                        state.value = state.value.copy(projectId = it.id, projectSelectionRevision = 1)
                    }, onRefresh = { refreshes++ }, onCreate = { _, _, _, _ -> }, onRemove = {}, onReset = {},
                    onNewSession = { newSessions++ }, onMove = { directory, _ ->
                        requestedDirectory = directory
                        state.value = state.value.copy(
                            moveOutcome = WorktreeMoveOutcome.REQUESTED,
                            completedOperation = WorktreeOperation(WorktreeAction.MOVE, directory),
                        )
                    }, onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                )
            }
        }
        compose.onNodeWithText(text(R.string.worktrees_title)).assertIsDisplayed()
        val close = compose.onNodeWithContentDescription(text(R.string.close))
        close.assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.back)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_root)).assertIsDisplayed()
        compose.onNodeWithText(checkout.name!!).assertExists()
        compose.onNodeWithTag("worktreeCreateName").assertDoesNotExist()
        action(R.string.worktree_create).assertIsDisplayed()
        val refresh = compose.onNodeWithContentDescription(text(R.string.usage_refresh))
        val listViewport = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        assertTrue(refresh.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= listViewport.getUnclippedBoundsInRoot().top)
        assertTrue(action(R.string.worktree_create).getUnclippedBoundsInRoot().top >= listViewport.getUnclippedBoundsInRoot().bottom)
        refresh.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, refreshes)
            state.value = loaded.copy(operation = WorktreeOperation(WorktreeAction.CREATE, first.worktree))
        }
        refresh.assertIsNotEnabled()
        compose.runOnIdle { state.value = loaded }
        capture("worktree-list")
        compose.onNodeWithText(first.displayName).performClick()
        compose.onNodeWithText(second.worktree).assertIsDisplayed().performClick()
        compose.onNodeWithText(second.worktree).assertExists()

        compose.runOnIdle {
            state.value = loaded.copy(projects = listOf(first), movingSession = session, openRevision = 1)
        }
        compose.onNodeWithTag("worktreeHeading").assertTextContains(text(R.string.worktree_move_title, session.title!!))
        compose.onNodeWithContentDescription(text(R.string.back)).assertDoesNotExist()
        val moveViewport = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().top >= moveViewport.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText(text(R.string.worktree_move_source, first.worktree)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_current)).assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.session_move_here)).assertCountEquals(1)
        compose.onNodeWithText(text(R.string.session_move_changes)).assertDoesNotExist()
        capture("worktree-move")
        action(R.string.session_move_here).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.session_move_queued)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.session_move_complete)).assertDoesNotExist()
        action(R.string.session_move_here).assertDoesNotExist()
        capture("worktree-move-requested")

        compose.runOnIdle {
            assertEquals(checkout.directory, requestedDirectory)
            assertEquals(0, newSessions)
            state.value = loaded.copy(projects = listOf(first), movingSession = session, worktrees = emptyList(),
                openRevision = 2)
        }
        compose.onNodeWithText(text(R.string.worktree_no_move_destination)).performScrollTo().assertIsDisplayed()
        action(R.string.session_move_here).assertDoesNotExist()
        close.performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test fun desktopManagerClosesFromTheHeaderButBackFromCreateReturnsToTheList() {
        val state = mutableStateOf(loaded)
        var creations = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides true) {
                    WorktreeDialog(
                        state.value, true,
                        onDismiss = { state.value = state.value.copy(visible = false) },
                        onProject = {}, onRefresh = {}, onCreate = { _, _, _, _ -> creations++ },
                        onRemove = {}, onReset = {}, onNewSession = {}, onMove = { _, _ -> },
                        onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                    )
                }
            }
        }
        val closeMatch = hasContentDescription(text(R.string.close))
        compose.onAllNodes(closeMatch).assertCountEquals(1)
        val close = compose.onNode(closeMatch)
        val viewport = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= viewport.getUnclippedBoundsInRoot().top)
        action(R.string.worktree_create).performClick()
        close.assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.back)).assertIsDisplayed().performClick()
        close.assertIsDisplayed().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, creations) }
    }

    @Test fun compactCreateKeepsHeadingAndActionsAboveIme() {
        val state = mutableStateOf(loaded)
        var modes = 0
        var submitted: List<String>? = null
        var sessions = 0
        val created = WorkspaceWorktree("/worktrees/new", "New checkout", "feature/new")
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, true, onDismiss = {}, onProject = {}, onRefresh = {}, onCreate = { name, branch, from, parent ->
                        submitted = listOf(name, branch, from, parent)
                        modes++
                        state.value = if (modes == 1) state.value.copy(operationFailure = WorktreeOperationFailure(
                            WorktreeOperation(WorktreeAction.CREATE, first.worktree), "Fixture conflict",
                        )) else state.value.copy(
                            operationFailure = null, worktrees = state.value.worktrees + created,
                            creationRevision = 1, createdDirectory = created.directory,
                            completedOperation = WorktreeOperation(WorktreeAction.CREATE, created.directory),
                        )
                    }, onRemove = {}, onReset = {}, onNewSession = { sessions++ }, onMove = { _, _ -> },
                    onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                )
            }
        }
        action(R.string.worktree_create).performClick()
        compose.onNodeWithText(text(R.string.worktree_branch)).assertDoesNotExist()
        action(R.string.schedule_advanced_show).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.worktree_branch)).assertExists()
        val name = compose.onNodeWithTag("worktreeCreateName")
        name.performScrollTo()
        if (captureEnabled) name.performTouchInput { click() }
        name.performTextReplacement("user-checkout")
        if (captureEnabled) {
            compose.waitUntil(10_000, ::imeVisible)
            compose.onNodeWithTag("worktreeHeading").assertIsDisplayed()
            compose.onNodeWithTag("worktreeFormActions").assertIsDisplayed()
            action(R.string.worktree_create).assertIsDisplayed()
            capture("worktree-create-ime")
        }
        compose.onNodeWithTag("worktreeHeading").assertTextContains(text(R.string.worktree_create))
        action(R.string.worktree_create).performClick()
        name.assertTextContains("user-checkout")
        compose.runOnIdle { assertEquals(listOf("user-checkout", "", "", ""), submitted) }
        action(R.string.retry).performClick()
        compose.onNodeWithTag("worktreeHeading").assertTextContains(text(R.string.worktrees_title))
        compose.onNodeWithText(text(R.string.worktree_created)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, modes); assertEquals(0, sessions) }
        action(R.string.worktree_create).performClick()
        name.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test fun failedReadAndDisconnectNeverPretendTheProjectListIsEmpty() {
        val state = mutableStateOf(WorktreeUiState(visible = true, readError = "Fixture read failed"))
        val connected = mutableStateOf(true)
        var retries = 0
        var connections = 0
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, connected.value, onDismiss = {}, onProject = {}, onRefresh = {}, onCreate = { _, _, _, _ -> },
                    onRemove = {}, onReset = {}, onNewSession = {}, onMove = { _, _ -> }, onUpdateProject = { _, _, _, _ -> },
                    onInitializeGit = {}, onRetryRead = {
                        retries++
                        state.value = state.value.copy(readError = null, catalogLoaded = true, entriesLoaded = true)
                    }, onConnect = { connections++ },
                )
            }
        }
        compose.onNodeWithText(text(R.string.worktree_load_failed)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_no_projects)).assertDoesNotExist()
        compose.runOnIdle { connected.value = false }
        compose.onNodeWithText(text(R.string.chat_server_disconnected)).assertIsDisplayed()
        action(R.string.retry).assertDoesNotExist()
        action(R.string.connect).performClick()
        compose.runOnIdle {
            assertEquals(1, connections)
            assertEquals(0, retries)
            connected.value = true
        }
        action(R.string.retry).performClick()
        compose.onNodeWithText(text(R.string.worktree_load_failed)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.worktree_no_projects)).assertIsDisplayed()
    }

    @Test fun destructiveActionsShowOnlyTheSelectedBackendAndNeverApplyToTheRoot() {
        val state = mutableStateOf(loaded.copy(v2 = false, projects = listOf(first)))
        val resets = mutableListOf<String>()
        val removals = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, true, onDismiss = {}, onProject = {}, onRefresh = {}, onCreate = { _, _, _, _ -> },
                    onRemove = { removals += it.directory }, onReset = { resets += it.directory },
                    onNewSession = {}, onMove = { _, _ -> }, onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                )
            }
        }
        fun rowMenu() = compose.onNodeWithContentDescription(text(R.string.worktree_row_actions, checkout.name!!))
            .performScrollTo().performClick()
        compose.onNodeWithContentDescription(text(R.string.worktree_row_actions, text(R.string.worktree_root)))
            .assertDoesNotExist()
        compose.onNodeWithText(text(R.string.worktree_reset)).assertDoesNotExist()
        rowMenu()
        action(R.string.worktree_reset).performClick()
        compose.onNodeWithText(text(R.string.worktree_reset_confirm)).assertIsDisplayed()
        compose.onNodeWithText(checkout.directory).assertIsDisplayed()
        action(R.string.cancel).performClick()
        rowMenu()
        action(R.string.delete).performClick()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v1)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v2)).assertDoesNotExist()
        action(R.string.cancel).performClick()
        compose.runOnIdle { state.value = loaded.copy(projects = listOf(first), openRevision = 1) }
        rowMenu()
        action(R.string.worktree_reset).assertDoesNotExist()
        action(R.string.delete).performClick()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v2)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v1)).assertDoesNotExist()
        compose.runOnIdle { assertTrue(resets.isEmpty()); assertTrue(removals.isEmpty()) }
        action(R.string.delete).performClick()
        compose.runOnIdle { assertEquals(listOf(checkout.directory), removals) }
    }

    private fun imeVisible(): Boolean = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand("dumpsys input_method"),
    ).bufferedReader().use { output ->
        output.lineSequence().any { it.contains("mInputShown=true") }
    }

    private fun capture(name: String) {
        if (!captureEnabled) return
        compose.waitForIdle()
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.cacheDir, "followup-$name.png").outputStream().use {
                assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            screenshot.recycle()
        }
    }
}
