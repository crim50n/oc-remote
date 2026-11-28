package dev.minios.ocremote.ui.screens.chat

import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.SubagentJob
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Production scoped selector, row and dialog; no network, agent dispatch or real session navigation. */
class BackgroundAgentsDialogTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val strings = BackgroundCommandsStrings(
        title = "Background commands", runningCount = { "Commands · $it" },
        running = "Running", completed = "Completed", succeeded = "Succeeded", failed = "Failed",
        cancelled = "Cancelled", unknown = "Status unknown", unavailable = "Unsupported",
        refreshFailed = "Refresh failed", outputUnavailable = "Output unavailable",
        outputPosition = { cursor, size -> "$cursor of $size" }, empty = "No commands",
        refresh = "Refresh", back = "Back", close = "Close", previous = "Previous", next = "Next",
        scopeDescription = "This session and its descendants.",
    )
    private val commands = BackgroundCommandsState(connected = true, supported = true,
        items = listOf(BackgroundCommandItem(BackgroundCommand("command", "parent", "shell", "build", null, "running", 1))))

    private fun job(child: String, owner: String = "parent", start: Long = 10) =
        SubagentJob("job-$child", owner, child, "build", "Description for $child", "Task $child", "running", start, null)

    private fun projectState(jobs: List<SubagentJob>) = ChatUiState(activeBackgroundSubagents =
        activeBackgroundSubagentJobs("A", "parent", ScopedSubagentEvidence("A"),
            BackgroundSubagentSnapshot("A", "parent", jobs)))

    private fun render(state: State<ChatUiState>, opened: MutableList<String>, commandOpen: () -> Unit = {}) {
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                var show by remember { mutableStateOf(false) }
                BackgroundWorkActivityRow(state.value.activeBackgroundSubagentCount, commands, strings,
                    showCommands = true, onOpenCommands = commandOpen, onOpenAgents = { show = true })
                if (show) BackgroundAgentsDialog(state.value.activeBackgroundSubagents,
                    onDismiss = { show = false }, onOpenSession = { child ->
                        opened += child
                        show = false
                    })
            }
        }
    }

    @Test fun agentsChipOpensActualNestedJobsAndEachRowNavigatesToItsExactChild() {
        val state = mutableStateOf(projectState(listOf(job("direct"), job("nested", "direct", 20),
            job("unloaded-child", "unloaded-owner", 30))))
        val opened = mutableListOf<String>()
        var commandsOpened = 0
        render(state, opened) { commandsOpened++ }
        compose.onNodeWithTag("background-agents-activity").assertHasClickAction().performClick()
        compose.onNodeWithTag("background-agents-dialog").assertIsDisplayed()
        compose.onNodeWithTag("background-agents-title")
            .assertTextEquals(context.getString(R.string.chat_background_agents_compact, 3))
        for ((index, child) in listOf("unloaded-child", "nested", "direct").withIndex()) {
            compose.onNodeWithTag("background-agents-list").performScrollToIndex(index)
            compose.onNodeWithTag("background-agent-$child").assertIsDisplayed().assertHasClickAction()
        }
        compose.onNodeWithTag("background-agents-list").performScrollToIndex(0)
        compose.runOnIdle { assertEquals(0, commandsOpened); assertEquals(emptyList<String>(), opened) }
        val dir = File(context.cacheDir, "background-agents").also { it.mkdirs() }
        File(dir, "active-agents-dialog.png").outputStream().use {
            compose.onNodeWithTag("background-agents-dialog").captureToImage().asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        compose.onNodeWithTag("background-agents-list").performScrollToIndex(1)
        compose.onNodeWithTag("background-agent-nested").performClick()
        compose.onNodeWithTag("background-agents-dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("nested"), opened) }
        compose.onNodeWithTag("background-commands-activity").performClick()
        compose.runOnIdle { assertEquals(1, commandsOpened); assertEquals(listOf("nested"), opened) }
    }

    @Test fun openDialogRefreshesFromTheSameListAndInactiveAgentsLeaveNoBadge() {
        val state = mutableStateOf(projectState(listOf(job("direct"), job("nested", "direct", 20))))
        val opened = mutableListOf<String>()
        render(state, opened)
        compose.onNodeWithTag("background-agents-activity").performClick()
        compose.runOnIdle { state.value = projectState(listOf(job("direct"))) }
        compose.onNodeWithTag("background-agent-nested").assertDoesNotExist()
        compose.onNodeWithTag("background-agent-direct").assertIsDisplayed()
        compose.onNodeWithTag("background-agents-title")
            .assertTextEquals(context.getString(R.string.chat_background_agents_compact, 1))
        compose.runOnIdle { assertEquals(1, state.value.activeBackgroundSubagentCount) }
        compose.runOnIdle { state.value = projectState(listOf(job("direct").copy(status = "completed", completed = 20))) }
        compose.onNodeWithTag("background-agent-direct").assertDoesNotExist()
        compose.onNodeWithTag("background-agents-activity").assertDoesNotExist()
        compose.onNodeWithTag("background-agents-title")
            .assertTextEquals(context.getString(R.string.chat_background_agents_compact, 0))
        compose.onNodeWithTag("background-commands-activity").assertExists()
        compose.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        compose.onNodeWithTag("background-agents-dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, state.value.activeBackgroundSubagentCount); assertEquals(emptyList<String>(), opened) }
    }

    @Test fun longActiveListScrollsWithoutMovingTheCloseAction() {
        val state = mutableStateOf(projectState((1..30).map { job("child-$it", start = it.toLong()) }))
        render(state, mutableListOf())
        compose.onNodeWithTag("background-agents-activity").performClick()
        val header = compose.onNodeWithTag("background-agents-header")
        val before = header.getUnclippedBoundsInRoot()
        val list = compose.onNodeWithTag("background-agents-list")
        org.junit.Assert.assertTrue(before.bottom <= list.getUnclippedBoundsInRoot().top)
        compose.onNodeWithTag("background-agents-list").performScrollToIndex(29)
        compose.onNodeWithTag("background-agent-child-1").assertIsDisplayed()
        assertEquals(before, header.getUnclippedBoundsInRoot())
        val close = compose.onNodeWithContentDescription(context.getString(R.string.close)).assertIsDisplayed()
        org.junit.Assert.assertTrue(close.getUnclippedBoundsInRoot().top >= list.getUnclippedBoundsInRoot().bottom)
        close.performClick()
        compose.onNodeWithTag("background-agents-dialog").assertDoesNotExist()
    }
}
