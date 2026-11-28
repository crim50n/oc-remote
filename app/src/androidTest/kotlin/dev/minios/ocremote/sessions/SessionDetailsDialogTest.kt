package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.NativeHardwareKeys
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.ServerShellJob
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionDetails
import dev.minios.ocremote.domain.model.SessionStatistics
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Presentation fixtures only. The coordinator supplies device/window/font configurations. */
class SessionDetailsDialogTest {
    @get:Rule val compose = createComposeRule()
    private val session = Session("details-fixture", directory = "/project/worktree", time = Session.Time(1, 1))
    private lateinit var manager: SessionDetailsManager
    private fun label(id: Int, vararg args: Any) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id, *args)

    private class Gateway : SessionDetailsGateway {
        var creates = 0
        var deletes = 0
        var jobLists = 0
        var failCreate = false
        val shell = ServerShellJob("sh_fixture", "running", "printf fixture", "/other/cwd", "bash", "/capture.out",
            metadata = buildJsonObject { put("sessionID", "another-session") }, time = ServerShellJob.Time(1))
        override suspend fun instructions(session: Session) = emptyList<SessionDetails.Instruction>()
        override suspend fun references(session: Session) = emptyList<SessionDetails.Reference>()
        override suspend fun context(session: Session) = listOf(MessageWithParts(
            Message.User("opaque-id-not-a-title", session.id, time = TimeInfo(1)),
            listOf(Part.Text("p", session.id, "m", "A readable question"),
                Part.Text("p2", session.id, "m", "Long content ".repeat(2_000)))))
        override suspend fun goal(session: Session): SessionDetails.Goal? = null
        override suspend fun statistics(from: Long?, to: Long?, project: String?, timezone: String): SessionStatistics = error("Unused fixture")
        override suspend fun put(session: Session, key: String, value: JsonElement) = Unit
        override suspend fun remove(session: Session, key: String) = Unit
        override suspend fun jobs(session: Session): List<ServerShellJob> {
            jobLists++
            return listOf(shell)
        }
        override suspend fun job(session: Session, id: String) = shell
        override suspend fun output(session: Session, id: String, cursor: Long) = ServerShellJob.Output("readable output", 15, 15, false)
        override suspend fun createJob(session: Session, command: String): ServerShellJob {
            creates++
            if (failCreate) throw IOException("fixture lost response")
            return shell
        }
        override suspend fun removeJob(session: Session, id: String) { deletes++ }
    }

    private fun fixtureManager(scope: CoroutineScope, gateway: Gateway, initialSession: Session): SessionDetailsManager =
        SessionDetailsManager(scope, gateway, { true }, Json { ignoreUnknownKeys = true },
            emptyFlow(), MutableStateFlow(listOf(initialSession)), serverId = "fixture", serverLabel = "https://fixture", canOpen = { true })

    private fun show(gateway: Gateway = Gateway(), jobs: Boolean = false, initialSession: Session = session): Gateway {
        compose.setContent {
            val scope = rememberCoroutineScope()
            val current = remember(scope, gateway, initialSession) { fixtureManager(scope, gateway, initialSession) }
            SideEffect { manager = current }
            val state by current.state.collectAsState()
            LaunchedEffect(current) { if (jobs) current.openJobs(initialSession) else current.open(initialSession) }
            MaterialTheme { if (state.visible) SessionDetailsDialog(state, true, current) }
        }
        compose.waitForIdle()
        return gateway
    }

    @Test fun closeFollowsTheParentLayoutWhileBackAndRefreshKeepTheirActions() {
        val desktop = mutableStateOf(false)
        var closes = 0
        var backs = 0
        var refreshes = 0
        compose.setContent {
            CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop.value) {
                MaterialTheme {
                    SessionDetailsSurface("Fixture", false, onClose = { closes++ }, onBack = { backs++ },
                        onRefresh = { refreshes++ }, refreshEnabled = false) {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("layout-fixture")) {
                            items(100) { Text("Item $it") }
                        }
                    }
                }
            }
        }
        val content = compose.onNodeWithTag("layout-fixture")
        val close = compose.onNodeWithText(label(R.string.close))
        val back = compose.onNodeWithTag("details-back")
        val refresh = compose.onNodeWithText(label(R.string.usage_refresh))
        content.performScrollToIndex(80)
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().top >= content.getUnclippedBoundsInRoot().bottom)
        refresh.assertIsDisplayed().assertIsNotEnabled()
        back.assertIsDisplayed().performClick()
        close.performClick()
        compose.runOnIdle { desktop.value = true }
        compose.onAllNodesWithText(label(R.string.close)).assertCountEquals(1)
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= content.getUnclippedBoundsInRoot().top)
        compose.runOnIdle { assertEquals(1, closes); assertEquals(1, backs); assertEquals(0, refreshes) }
    }

    @Test fun contextUsesReadablePreviewAndCleanDrilldownInsteadOfMessageIds() {
        show()
        compose.onNodeWithText(label(R.string.session_details_context)).performScrollTo().performClick()
        compose.onNodeWithText("A readable question").performScrollTo().performClick()
        compose.onNodeWithText("A readable question").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("opaque-id-not-a-title", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("details-back").performClick()
        compose.runOnIdle { assertNull(manager.state.value.selectedContextId) }
        compose.onNodeWithText("A readable question").assertExists()
    }

    @Test fun closeAndReopenRetainCommonTextWithoutJsonQuotes() {
        show()
        compose.onNodeWithText(label(R.string.session_details_instructions)).performScrollTo().performClick()
        compose.onNodeWithTag("instruction-edit").performScrollTo().performClick()
        compose.onNodeWithTag("instruction-text").performScrollTo().performTextInput("Keep this\nplain text")
        compose.onNodeWithText(label(R.string.close)).performClick()
        compose.runOnIdle { manager.open(session); manager.setPanel(SessionDetailsPanel.INSTRUCTIONS) }
        compose.onNodeWithTag("instruction-text").performScrollTo().assertTextContains("Keep this\nplain text")
        compose.runOnIdle { assertFalse(manager.state.value.instructionDraft!!.advanced) }
    }

    @Test fun jobsEntryShowsDirectoryScopedListAndCommandCwdAndConfirmsStopWithOutputRemoval() {
        val gateway = show(jobs = true)
        compose.onNodeWithText(label(R.string.jobs_ux_scope)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("printf fixture").performScrollTo().performClick()
        compose.onNodeWithText("readable output").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.jobs_ux_working_directory, "/other/cwd")).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.jobs_ux_stop_remove)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, gateway.deletes) }
        compose.onNodeWithText(label(R.string.jobs_ux_stop_confirm)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0, gateway.deletes) }
    }

    @Test fun uncertainCommandKeepsItsTextAndRunRemainsDisabledAfterReopen() {
        val gateway = show(Gateway().also { it.failCreate = true }, jobs = true)
        val command = compose.onNodeWithTag("job-command")
        val run = compose.onNodeWithTag("job-run")
        compose.onNodeWithTag("job-new").performScrollTo().performClick()
        command.performScrollTo().performTextInput("touch result")
        // Dismiss the real IME before scrolling and tapping so its insets cannot move the target.
        NativeHardwareKeys(compose, dialog = true).hideIme()
        run.performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals("Run must reach the gateway once", 1, gateway.creates)
            val state = manager.state.value
            assertFalse(state.working)
            assertTrue(state.commandUncertain)
        }
        run.performScrollTo().assertIsNotEnabled()
        command.performScrollTo().assertTextContains("touch result")
        compose.onNodeWithText(label(R.string.close)).performClick()
        command.assertDoesNotExist()
        compose.runOnIdle { manager.openJobs(session) }
        command.performScrollTo().assertTextContains("touch result")
        run.performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, gateway.creates) }
    }

    @Test fun unresolvedDirectoryExplainsUnavailableActionsButKeepsLocalCommandEditorUsable() {
        val gateway = show(jobs = true, initialSession = session.copy(directory = ""))
        compose.onNodeWithText(label(R.string.workspace_context_unavailable)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("job-new").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("job-command").performScrollTo().performTextInput("Keep this local draft")
        compose.onNodeWithTag("job-run").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals("Keep this local draft", manager.state.value.command)
            assertEquals(0, gateway.creates)
            assertEquals(0, gateway.jobLists)
        }
    }
}
