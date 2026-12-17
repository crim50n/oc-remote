package dev.minios.ocremote.ui.screens.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.navigation.NavigationWindow
import dev.minios.ocremote.data.api.BackgroundCommandsApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.ServerShellJob
import dev.minios.ocremote.domain.model.BackgroundSubagentRow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.ui.unit.dp

internal fun expectedWorkBadge(agents: Int, shells: Int): String {
    val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
    val counts = buildList {
        if (agents > 0) add(resources.getQuantityString(R.plurals.chat_background_subagent_count, agents, agents))
        if (shells > 0) add("${resources.getString(R.string.background_work_shell_label)} · $shells")
    }
    return counts.joinToString(" · ")
}

/** Production popup and command controller with fake server data and no process execution. */
class BackgroundCommandsUiTest {
    @get:Rule val compose = createComposeRule()
    private val strings = BackgroundCommandsStrings(
        title = "Background commands",
        running = "Running", completed = "Completed", succeeded = "Succeeded", failed = "Failed",
        cancelled = "Cancelled", unknown = "Status unknown", unavailable = "Unsupported",
        refreshFailed = "Refresh failed", outputUnavailable = "Output unavailable",
        outputPosition = { cursor, size -> "$cursor of $size bytes" }, empty = "No commands",
        refresh = "Refresh", back = "Back", close = "Close", previous = "Previous", next = "Next",
    )

    @Test fun realCommandRowOpensActualTaskAndPagedCapturedOutput() {
        val job = BackgroundCommand("job", "child", "sh_one", "./gradlew test", "Build", "running", 1)
        var outputReads = 0
        val backend = object : BackgroundCommandsBackend {
            override suspend fun list(binding: BackgroundCommandsBinding) = listOf(job)
            override suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand) =
                BackgroundCommandsApi.Target("parent", job, "/child",
                    ServerShellJob("sh_one", "running", job.command, "/child", "bash", "/capture",
                        metadata = buildJsonObject { put("sessionID", "child") }, time = ServerShellJob.Time(1)))
            override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
                cursor: Long): ServerShellJob.Output {
                outputReads++
                return ServerShellJob.Output(if (cursor == 0L) "Actual build output" else "Next output page", cursor + 4, 8, false)
            }
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val controller = remember { BackgroundCommandsController(scope, backend) }
            LaunchedEffect(Unit) {
                controller.bind(BackgroundCommandsBinding("server", "parent",
                    ServerConnection("https://fixture.example", null), 1, "/parent"))
            }
            val state by controller.state.collectAsState()
            val amoled = InstrumentationRegistry.getArguments().getString("verifyAmoled") == "true"
            dev.minios.ocremote.ui.theme.OpenCodeTheme(darkTheme = amoled, amoledDark = amoled) {
                BackgroundCommandFixture(state, strings, controller)
            }
        }
        compose.onNodeWithTag("background-work-activity").assertTextContains(expectedWorkBadge(0, 1)).performClick()
        compose.onNodeWithTag("background-work-command-job").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, outputReads) }
        compose.onNodeWithTag("background-work-command-job").performClick()
        compose.onNodeWithTag("background-work-popover").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.waitUntil(7_000) { outputReads > 0 }
        compose.onNodeWithText("Actual build output").assertIsDisplayed()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithContentDescription(context.getString(R.string.chat_copy)).performClick()
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals("Actual build output", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithContentDescription("Next").performClick()
        compose.onNodeWithText("Next output page").assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous").performClick()
        compose.onNodeWithText("Actual build output").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithTag("background-commands-list").assertDoesNotExist()
    }

    @Test fun onlyCurrentRunningCommandCanBeExplicitlyCancelled() {
        val runningCommand = "./run-build --target android --profile debug --check chat-layout " +
            "--check draft-attachments --check session-navigation --output build/results/mobile"
        val running = BackgroundCommand("job-running", "child", "sh_running", runningCommand, "Build", "running", 10)
        val finished = BackgroundCommand("job-finished", "child", "sh_finished", "./old-build", null, "completed", 9)
        val submitted = mutableListOf<String>()
        val backend = object : BackgroundCommandsBackend {
            override suspend fun list(binding: BackgroundCommandsBinding) = listOf(running, finished)
            override suspend fun supportsCancellation(binding: BackgroundCommandsBinding) = true
            override suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand) =
                BackgroundCommandsApi.Target("parent", job, "/child",
                    ServerShellJob(job.shellId, "running", job.command, "/child", "bash", "/capture",
                        metadata = buildJsonObject { put("sessionID", job.sessionId) }, time = ServerShellJob.Time(1)))
            override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
                cursor: Long): ServerShellJob.Output {
                val sample = (1..18).joinToString("\n") { "[$it/18] Checking Android instrumented tests" }
                val size = sample.toByteArray().size.toLong()
                return ServerShellJob.Output(sample, size, size, false)
            }
            override suspend fun cancel(binding: BackgroundCommandsBinding, target: BackgroundCommandCancellationTarget,
                admit: () -> Boolean): BackgroundCommandsApi.CancelResult {
                if (!admit()) return BackgroundCommandsApi.CancelResult.NOT_VERIFIED
                submitted += target.job.id
                return BackgroundCommandsApi.CancelResult.ACKNOWLEDGED
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cancel = context.getString(R.string.background_commands_cancel_job)
        val confirm = context.getString(R.string.background_commands_cancel_confirm)
        val requested = context.getString(R.string.background_commands_cancel_requested)
        compose.setContent {
            val scope = rememberCoroutineScope()
            val controller = remember { BackgroundCommandsController(scope, backend) }
            LaunchedEffect(Unit) {
                controller.bind(BackgroundCommandsBinding("server", "parent",
                    ServerConnection("https://fixture.example", null), 1, "/parent"))
            }
            val state by controller.state.collectAsState()
            val amoled = InstrumentationRegistry.getArguments().getString("verifyAmoled") == "true"
            dev.minios.ocremote.ui.theme.OpenCodeTheme(darkTheme = amoled, amoledDark = amoled) {
                BackgroundCommandFixture(state, strings, controller)
            }
        }
        compose.onNodeWithTag("fixture-open-work").performClick()
        compose.onNodeWithTag("background-work-command-job-finished").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("background-work-list").assertDoesNotExist()
        compose.onNodeWithText("Completed").assertIsDisplayed()
        compose.onNodeWithText(cancel).assertDoesNotExist()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("background-work-list").assertIsDisplayed()
        compose.onNodeWithTag("background-work-command-job-running").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil { compose.onAllNodesWithText(cancel).fetchSemanticsNodes().isNotEmpty() }
        captureDialog(context, "background-job-detail")
        compose.onNodeWithText(cancel).assertIsDisplayed().performClick()
        compose.onNodeWithText(confirm).assertIsDisplayed()
        assertConfirmationFooterBounds(context, confirm, cancel)
        compose.runOnIdle { assertEquals(emptyList<String>(), submitted) }
        captureDialog(context, "background-job-cancel-confirmation")
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithText(confirm).assertDoesNotExist()
        compose.onNodeWithTag("background-commands-list").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), submitted) }
        compose.onNodeWithText(cancel).performClick()
        assertConfirmationFooterBounds(context, confirm, cancel)
        compose.onNodeWithText(cancel).assertIsEnabled().performClick()
        val details = compose.onNodeWithTag("background-commands-list")
        details.performScrollToNode(hasText(requested))
        compose.onNodeWithText(requested).assertIsDisplayed()
        details.performScrollToNode(hasText("Running"))
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText("Cancelled").assertDoesNotExist()
        compose.onNodeWithText(cancel).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("job-running"), submitted) }
    }

    private fun assertConfirmationFooterBounds(context: android.content.Context, confirm: String, cancel: String) {
        val popup = compose.onNodeWithTag("background-work-popover").assert(hasAnyAncestor(isPopup()))
            .getUnclippedBoundsInRoot()
        val popupHeight = popup.bottom - popup.top
        val header = compose.onNodeWithTag("background-work-header").getUnclippedBoundsInRoot()
        val message = compose.onNodeWithText(confirm).assertIsDisplayed().getUnclippedBoundsInRoot()
        val body = compose.onNodeWithTag("background-commands-list").getUnclippedBoundsInRoot()
        val buttons = listOf("Back", cancel).associateWith { label ->
            compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isPopup()))
                .assertIsDisplayed().getUnclippedBoundsInRoot()
        }
        when (InstrumentationRegistry.getArguments().getString("footerWindow")) {
            "phone" -> assertTrue("Expected a tall popup, got $popupHeight", popupHeight in 335.dp..337.dp)
            "desktop" -> assertTrue("Expected a short popup, got $popupHeight", popupHeight in 180.dp..295.dp)
        }
        for ((label, bounds) in buttons) {
            val bottomInset = popup.bottom - bounds.bottom
            assertTrue("$label is not inset from the popup bottom: $bottomInset", bottomInset in 7.dp..18.dp)
            assertTrue("$label overlaps the header or body: $bounds, header=$header, body=$body",
                bounds.top >= body.bottom - 1.dp && bounds.top > header.bottom)
            assertTrue("$label is under the message instead of in the footer: $bounds, message=$message",
                bounds.top - message.bottom >= 24.dp)
        }
        java.io.File(context.cacheDir, "background-work-footer-bounds.txt").writeText(
            "popup=$popup ($popupHeight)\nheader=$header\nbody=$body\nmessage=$message\n" +
                buttons.entries.joinToString("\n") { (label, bounds) ->
                    "$label=$bounds; bottomInset=${popup.bottom - bounds.bottom}"
                } + "\n",
        )
    }

    @Composable
    private fun BackgroundCommandFixture(
        state: BackgroundCommandsState,
        labels: BackgroundCommandsStrings,
        controller: BackgroundCommandsController,
    ) {
        val panel = remember { BackgroundWorkPanelState() }
        androidx.compose.foundation.layout.Column {
            androidx.compose.material3.TextButton(
                onClick = { panel.openMenu() },
                modifier = androidx.compose.ui.Modifier.testTag("fixture-open-work"),
            ) { androidx.compose.material3.Text("Open work") }
            BackgroundWorkActivityRow(emptyList(), state, panel)
        }
        BackgroundWorkOverview(panel, emptyList(), state, labels, controller, "parent",
            onRefresh = controller::refresh, onOpenAgent = {})
    }

    private fun captureDialog(context: android.content.Context, name: String) {
        val bitmap = compose.onNodeWithTag("background-work-popover").captureToImage().asAndroidBitmap()
        java.io.File(context.cacheDir, "$name.png").outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun disconnectedStaleCommandNeverShowsRunningCount() {
        val state = BackgroundCommandsState(connected = false, supported = true,
            items = listOf(BackgroundCommandItem(BackgroundCommand("job", "parent", "sh_one",
                "build", null, "running", 1))))
        assertEquals(0, state.runningCount)
        compose.setContent { MaterialTheme { BackgroundWorkActivityRow(emptyList(), state, remember { BackgroundWorkPanelState() }) } }
        compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
    }
    @Test fun longCommandsUseTheUnifiedOverviewAndScrollWithoutMovingActionsAcrossThemes() {
        val theme = mutableIntStateOf(0)
        val labels = strings.copy(title = "Фоновые команды", running = "Выполняется",
            refresh = "Обновить", close = "Закрыть")
        val state = BackgroundCommandsState(connected = true, supported = true,
            items = (1..12).map { index -> BackgroundCommandItem(BackgroundCommand("job$index", "parent", "shell$index",
                "python3 -u - <<'PY'\nimport subprocess, threading, json\nfrom pathlib import Path\nroot=Path('/workspace/project-$index')\n".repeat(4),
                "Проверка $index", "running", index.toLong())) })
        compose.setContent {
            val scope=rememberCoroutineScope()
            val controller=remember { BackgroundCommandsController(scope,object : BackgroundCommandsBackend {
                override suspend fun list(binding: BackgroundCommandsBinding) = emptyList<BackgroundCommand>()
                override suspend fun resolve(binding: BackgroundCommandsBinding,job: BackgroundCommand): BackgroundCommandsApi.Target = error("No command invoked")
                override suspend fun output(binding: BackgroundCommandsBinding,target: BackgroundCommandsApi.Target,cursor: Long): ServerShellJob.Output = error("No output read")
            }) }
            val density=androidx.compose.ui.platform.LocalDensity.current
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density,1.3f)) {
                dev.minios.ocremote.ui.theme.OpenCodeTheme(darkTheme = theme.intValue != 0, amoledDark = theme.intValue == 2) {
                    NavigationWindow {
                        BackgroundCommandFixture(state, labels, controller)
                    }
                }
            }
        }
        compose.onNodeWithTag("fixture-open-work").performClick()
        for (mode in 0..2) {
            compose.runOnIdle { theme.intValue=mode }
            compose.mainClock.advanceTimeBy(600)
            val list=compose.onNodeWithTag("background-work-list")
            list.performScrollToIndex(0)
            val header = compose.onNodeWithTag("background-work-header")
            val before = header.getUnclippedBoundsInRoot()
            val title = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.chat_background_work_title)
            org.junit.Assert.assertTrue(compose.onNodeWithText(title).getUnclippedBoundsInRoot().bottom <= list.getUnclippedBoundsInRoot().top)
            org.junit.Assert.assertTrue(before.bottom <= list.getUnclippedBoundsInRoot().top)
            val bitmap=compose.onNodeWithTag("background-work-popover").captureToImage().asAndroidBitmap()
            val dir=java.io.File(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"liquid-voice-ui").also { it.mkdirs() }
            java.io.File(dir,"background-commands-$mode.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            list.performScrollToIndex(12)
            assertEquals(before,header.getUnclippedBoundsInRoot())
            listOf(labels.refresh, labels.close).forEach { label ->
                val action = compose.onNodeWithContentDescription(label).assertIsDisplayed()
                val bounds = action.getUnclippedBoundsInRoot()
                val viewport = list.getUnclippedBoundsInRoot()
                org.junit.Assert.assertTrue(bounds.bottom <= viewport.top)
            }
        }
    }

    @Test fun completedFailedCancelledAndUnknownCommandsHaveNoBottomBadgeOrEmptyRow() {
        val status = mutableStateOf("completed")
        val agents = mutableIntStateOf(0)
        val job = BackgroundCommand("job", "parent", "shell", "build", null, "running", 1)
        val agent = BackgroundSubagentRow("child", "build", "Inspect")
        compose.setContent {
            MaterialTheme {
                BackgroundWorkActivityRow(List(agents.intValue) { agent },
                    BackgroundCommandsState(connected = true, supported = true,
                        items = listOf(BackgroundCommandItem(job.copy(status = status.value)))),
                    remember { BackgroundWorkPanelState() })
            }
        }
        for (value in listOf("completed", "error", "cancelled", "unknown")) {
            compose.runOnIdle { status.value = value }
            compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
        }
        compose.runOnIdle { status.value = "running"; agents.intValue = 1 }
        compose.onNodeWithTag("background-work-activity").assertIsDisplayed().assertTextContains(expectedWorkBadge(1, 1))
        compose.runOnIdle { status.value = "completed" }
        compose.onNodeWithTag("background-work-activity").assertIsDisplayed().assertTextContains("1 subagent")
    }

}
