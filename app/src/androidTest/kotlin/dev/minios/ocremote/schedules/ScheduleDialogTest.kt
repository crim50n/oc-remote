package dev.minios.ocremote.ui.screens.sessions

import android.view.KeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.NativeHardwareKeys
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ServerSchedule
import dev.minios.ocremote.domain.model.Session
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Native UI fixtures only. No server, provider or emulator setup is performed by these tests. */
class ScheduleDialogTest {
    @get:Rule val compose = createComposeRule()
    private val session = Session(id = "schedule-fixture", directory = "/fixture", time = Session.Time(1, 1))
    private lateinit var manager: ScheduleManager
    private val keys by lazy { NativeHardwareKeys(compose, dialog = true) }
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
    private fun field(tag: String) = compose.onNodeWithTag(tag).performScrollTo()

    private class Gateway : ScheduleGateway {
        var creates = 0
        var deletes = 0
        var forcedRefreshes = 0
        var failCreate = false
        var listFailure = false
        var held: CompletableDeferred<Unit>? = null
        var entries = emptyList<ServerSchedule>()
        override suspend fun requireAvailable(session: Session, force: Boolean) {
            if (force) forcedRefreshes++
        }
        override suspend fun list(sessionId: String): List<ServerSchedule> {
            if (listFailure) throw IOException("fixture refresh failure")
            return entries
        }
        override suspend fun create(sessionId: String, request: JsonObject): ServerSchedule {
            creates++
            held?.await()
            if (failCreate) throw IOException("fixture create failure")
            return ServerSchedule("sch_fixture", sessionId, "Fixture", request["when"]!!.jsonObject,
                "UTC", "active", buildJsonObject { put("prompt", request["prompt"]!!) }, runCount = 0)
                .also { entries = entries + it }
        }
        override suspend fun pause(id: String, pause: Boolean) = entries.single().copy(status = if (pause) "paused" else "active")
        override suspend fun remove(id: String) { deletes++; entries = entries.filterNot { it.id == id } }
    }

    private fun fixtureManager(scope: CoroutineScope, gateway: Gateway): ScheduleManager =
        ScheduleManager(scope, gateway, { true }, Json { ignoreUnknownKeys = true },
            clock = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC), canOpen = { true })

    private fun show(gateway: Gateway = Gateway()): Gateway {
        compose.setContent {
            val scope = rememberCoroutineScope()
            val currentManager = remember(scope, gateway) { fixtureManager(scope, gateway) }
            androidx.compose.runtime.SideEffect { manager = currentManager }
            val state by currentManager.state.collectAsState()
            LaunchedEffect(currentManager) { currentManager.open(session) }
            MaterialTheme { if (state.visible) ScheduleDialog(state, true, currentManager) }
        }
        compose.waitForIdle()
        return gateway
    }

    private fun overflow() = compose.onNodeWithContentDescription(label(R.string.more_options)).performClick()

    @Test fun closingAndReopeningKeepsPromptAndAdvancedStartsCollapsed() {
        show()
        compose.onNodeWithTag("schedule-edit").performClick()
        compose.onNodeWithTag("schedule-advanced").assertDoesNotExist()
        field("schedule-prompt").performTextInput("Keep this draft\nAnd its newline")
        compose.onNodeWithContentDescription(label(R.string.close)).performClick()
        compose.runOnIdle { manager.open(session) }
        field("schedule-prompt").assertTextContains("Keep this draft\nAnd its newline")
        compose.runOnIdle { assertEquals("Keep this draft\nAnd its newline", manager.state.value.draft?.prompt) }
    }

    @Test fun failedCreateKeepsInputAndExplicitRetryAcknowledgesEvenIfRefreshFails() {
        val gateway = show(Gateway().also { it.failCreate = true })
        compose.onNodeWithTag("schedule-edit").performClick()
        field("schedule-prompt").performTextInput("Do this later")
        compose.onNodeWithTag("schedule-submit").performClick()
        field("schedule-prompt").assertTextContains("Do this later")
        compose.runOnIdle { assertEquals(1, gateway.creates) }
        compose.runOnIdle { gateway.failCreate = false; gateway.listFailure = true }
        compose.onNodeWithTag("schedule-submit").performClick()
        compose.onNodeWithTag("schedule-ack").assertTextContains(label(R.string.schedule_created))
        compose.onNodeWithText(label(R.string.schedule_refresh_failed)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, gateway.creates); assertNull(manager.state.value.draft) }
    }

    @Test fun numpadSubmitReservesOnceWhilePromptEnterRemainsANewline() {
        val held = CompletableDeferred<Unit>()
        val gateway = show(Gateway().also { it.held = held })
        compose.onNodeWithTag("schedule-edit").performClick()
        field("schedule-prompt").performTextInput("First")
        keys.focus(field("schedule-prompt"))
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals(0, gateway.creates)
            assertTrue(manager.state.value.draft!!.prompt.contains('\n'))
        }
        keys.focus(field("schedule-amount"))
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN, repeat = 1)
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.onNodeWithTag("schedule-submit").assertIsNotEnabled()
        keys.hideIme()
        overflow()
        compose.onNodeWithText(label(R.string.usage_refresh)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.schedule_discard_draft)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.schedule_keep_draft)).assertIsEnabled()
        compose.runOnIdle { assertEquals(1, gateway.creates); assertEquals(0, gateway.forcedRefreshes); held.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithTag("schedule-ack").assertExists()
    }

    @Test fun discardRequiresConfirmationAndCancelKeepsTheDraft() {
        show()
        compose.onNodeWithTag("schedule-edit").performClick()
        field("schedule-prompt").performTextInput("Keep unless I confirm")
        overflow()
        compose.onNodeWithText(label(R.string.schedule_discard_draft)).performClick()
        compose.onNodeWithText(label(R.string.cancel)).performClick()
        field("schedule-prompt").assertTextContains("Keep unless I confirm")
        overflow()
        compose.onNodeWithText(label(R.string.schedule_discard_draft)).performClick()
        compose.onNodeWithText(label(R.string.schedule_discard_confirm)).assertIsDisplayed()
        // The covered editor and the confirmation both contain this label; target the dialog action.
        compose.onAllNodesWithText(label(R.string.schedule_discard_draft)).onLast().performClick()
        compose.runOnIdle { assertNull(manager.state.value.draft) }
    }

    @Test fun phoneFooterStaysInOneRowAndOverflowRefreshAndKeepDraftStillWork() {
        val gateway = show()
        compose.onNodeWithTag("schedule-edit").performClick()
        field("schedule-prompt").performTextInput("Pending draft")
        val form = compose.onNodeWithTag("schedule-content").getUnclippedBoundsInRoot()
        val close = compose.onNodeWithContentDescription(label(R.string.close)).assertIsDisplayed().getUnclippedBoundsInRoot()
        val create = compose.onNodeWithTag("schedule-submit").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(close.top >= form.bottom && create.top >= form.bottom)
        assertTrue(create.top < close.bottom && close.top < create.bottom)
        compose.onNodeWithText(label(R.string.usage_refresh)).assertDoesNotExist()
        overflow()
        compose.onNodeWithText(label(R.string.usage_refresh)).performClick()
        compose.runOnIdle { assertEquals(1, gateway.forcedRefreshes) }
        overflow()
        compose.onNodeWithText(label(R.string.schedule_keep_draft)).performClick()
        compose.onNodeWithTag("schedule-prompt").assertDoesNotExist()
        compose.onNodeWithTag("schedule-edit").performClick()
        field("schedule-prompt").assertTextContains("Pending draft")
    }

    @Test fun deleteIsConfirmedAndAbsentApiRunMetadataIsNotInvented() {
        val gateway = Gateway().also { it.entries = listOf(ServerSchedule("sch_existing", "schedule-fixture", "Existing task",
            buildJsonObject { put("every", "1 hour") }, "UTC", "active", buildJsonObject { put("prompt", "Check") }, runCount = 0)) }
        show(gateway)
        compose.onNodeWithText(label(R.string.schedule_status_active)).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText(label(R.string.schedule_next_run).substringBefore("%1\$s"), substring = true)).assertDoesNotExist()
        compose.onNode(hasText(label(R.string.schedule_last_outcome).substringBefore("%1\$s"), substring = true)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.delete)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, gateway.deletes) }
        compose.onNodeWithText(label(R.string.schedules_remove_confirm)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0, gateway.deletes) }
        compose.onNodeWithText(label(R.string.delete)).performScrollTo().performClick()
        compose.onAllNodesWithText(label(R.string.delete)).onLast().performClick()
        compose.onNodeWithTag("schedule-ack").assertTextContains(label(R.string.schedule_deleted))
        compose.runOnIdle { assertEquals(1, gateway.deletes) }
    }
}
