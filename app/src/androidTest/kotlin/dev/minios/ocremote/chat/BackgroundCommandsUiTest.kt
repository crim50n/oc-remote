package dev.minios.ocremote.ui.screens.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.navigation.NavigationWindow
import dev.minios.ocremote.data.api.BackgroundCommandsApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.ServerShellJob
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals

/** Production row/dialog with read-only fake server data, no provider or process execution. */
class BackgroundCommandsUiTest {
    @get:Rule val compose = createComposeRule()
    private val strings = BackgroundCommandsStrings(
        title = "Background commands", runningCount = { "$it commands running" },
        running = "Running", completed = "Completed", succeeded = "Succeeded", failed = "Failed",
        cancelled = "Cancelled", unknown = "Status unknown", unavailable = "Unsupported",
        refreshFailed = "Refresh failed", outputUnavailable = "Output unavailable",
        outputPosition = { cursor, size -> "$cursor of $size bytes" }, empty = "No commands",
        refresh = "Refresh", back = "Back", close = "Close", previous = "Previous", next = "Next",
        scopeDescription = "This session and its subagents; not a complete command history.",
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
                BackgroundCommandsActivityRow(state, strings, controller::open)
                BackgroundCommandsDialog(state, strings, controller)
            }
        }
        compose.onNodeWithText("1 commands running").assertIsDisplayed().performClick()
        compose.onNodeWithText("./gradlew test").assertIsDisplayed().performClick()
        compose.waitUntil { outputReads > 0 }
        compose.onNodeWithText("Actual build output").assertIsDisplayed()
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
                BackgroundCommandsActivityRow(state, strings, controller::open)
                BackgroundCommandsDialog(state, strings, controller)
            }
        }
        compose.onNodeWithText("1 commands running").assertIsDisplayed().performClick()
        compose.onNodeWithText("./old-build").assertIsDisplayed().performClick()
        compose.onNodeWithText("Completed").assertIsDisplayed()
        compose.onNodeWithText(cancel).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText(runningCommand).assertIsDisplayed().performClick()
        compose.waitUntil { compose.onAllNodesWithText(cancel).fetchSemanticsNodes().isNotEmpty() }
        captureDialog(context, "background-job-detail")
        compose.onNodeWithText(cancel).assertIsDisplayed().performClick()
        compose.onNodeWithText(confirm).assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), submitted) }
        captureDialog(context, "background-job-cancel-confirmation")
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText(confirm).assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), submitted) }
        compose.onNodeWithText(cancel).performClick()
        compose.onNodeWithText(cancel).assertIsEnabled().performClick()
        compose.onNodeWithText(requested).assertIsDisplayed()
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText("Cancelled").assertDoesNotExist()
        compose.onNodeWithText(cancel).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("job-running"), submitted) }
    }

    private fun captureDialog(context: android.content.Context, name: String) {
        val bitmap = compose.onNodeWithTag("background-commands-dialog").captureToImage().asAndroidBitmap()
        java.io.File(context.cacheDir, "$name.png").outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun disconnectedStaleCommandNeverShowsRunningCount() {
        val state = BackgroundCommandsState(connected = false, supported = true,
            items = listOf(BackgroundCommandItem(BackgroundCommand("job", "parent", "sh_one",
                "build", null, "running", 1))))
        assertEquals(0, state.runningCount)
        compose.setContent { MaterialTheme { BackgroundCommandsActivityRow(state, strings) {} } }
        compose.onNodeWithTag("background-commands-activity").assertDoesNotExist()
        compose.onNodeWithText("1 commands running").assertDoesNotExist()
    }
    @Test fun longCommandsUseTheCommonDialogAndScrollWithoutMovingActionsAcrossThemes() {
        compose.mainClock.autoAdvance = false
        val theme = mutableIntStateOf(0)
        var desktop = false
        val labels = strings.copy(title = "Фоновые команды", running = "Выполняется",
            refresh = "Обновить", close = "Закрыть",
            scopeDescription = "Команды этой сессии и её подагентов. Старые завершённые команды могут быть недоступны.")
        val state = BackgroundCommandsState(open = true, connected = true, supported = true,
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
                    NavigationWindow { wide ->
                        SideEffect { desktop = wide }
                        BackgroundCommandsDialog(state, labels, controller)
                    }
                }
            }
        }
        for (mode in 0..2) {
            compose.runOnIdle { theme.intValue=mode }
            compose.mainClock.advanceTimeBy(600)
            val list=compose.onNodeWithTag("background-commands-list")
            list.performScrollToIndex(0)
            val header = compose.onNodeWithTag("background-commands-header")
            val before = header.getUnclippedBoundsInRoot()
            org.junit.Assert.assertTrue(compose.onNodeWithText(labels.title).getUnclippedBoundsInRoot().bottom<=list.getUnclippedBoundsInRoot().top)
            org.junit.Assert.assertTrue(before.bottom <= list.getUnclippedBoundsInRoot().top)
            val bitmap=compose.onNodeWithTag("background-commands-dialog").captureToImage().asAndroidBitmap()
            val dir=java.io.File(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"liquid-voice-ui").also { it.mkdirs() }
            java.io.File(dir,"background-commands-$mode.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            list.performScrollToIndex(12)
            assertEquals(before,header.getUnclippedBoundsInRoot())
            listOf(labels.refresh, labels.close).forEach { label ->
                val action = compose.onNodeWithContentDescription(label).assertIsDisplayed()
                val bounds = action.getUnclippedBoundsInRoot()
                val viewport = list.getUnclippedBoundsInRoot()
                org.junit.Assert.assertTrue(if (desktop) bounds.bottom <= viewport.top else bounds.top >= viewport.bottom)
            }
        }
    }

    @Test fun completedFailedCancelledAndUnknownCommandsHaveNoBottomBadgeOrEmptyRow() {
        val status = mutableStateOf("completed")
        val agents = mutableIntStateOf(0)
        val job = BackgroundCommand("job", "parent", "shell", "build", null, "running", 1)
        compose.setContent {
            MaterialTheme {
                BackgroundWorkActivityRow(agents.intValue,
                    BackgroundCommandsState(connected = true, supported = true,
                        items = listOf(BackgroundCommandItem(job.copy(status = status.value)))),
                    strings, true, {}, onOpenAgents = {})
            }
        }
        for (value in listOf("completed", "error", "cancelled", "unknown")) {
            compose.runOnIdle { status.value = value }
            compose.onNodeWithTag("background-commands-activity").assertDoesNotExist()
            compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
        }
        compose.runOnIdle { status.value = "running"; agents.intValue = 1 }
        compose.onNodeWithTag("background-commands-activity").assertIsDisplayed()
        compose.onNodeWithTag("background-agents-activity").assertIsDisplayed()
        compose.runOnIdle { status.value = "completed" }
        compose.onNodeWithTag("background-commands-activity").assertDoesNotExist()
        compose.onNodeWithTag("background-agents-activity").assertIsDisplayed()
    }

}
