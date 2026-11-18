package dev.minios.ocremote.ui.screens.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.minios.ocremote.data.api.MessagePage
import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Native picker fixtures. No network, inference, adb, or device setup is performed here. */
class ForkDialogTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var controller: ForkController
    private val target = ForkTarget("server", "source", 1, 1, "/fixture", null)
    private val created = Session("created-by-fixture", directory = "/fixture", time = Session.Time(3, 3))
    private fun user(id: String, text: String) = MessageWithParts(
        Message.User(id, "source", time = TimeInfo(1)), listOf(Part.Text("part-$id", "source", id, text)))

    private fun fixtureController(scope: CoroutineScope, history: suspend (String?) -> MessagePage,
        create: suspend () -> Session,
    ): ForkController = ForkController(scope, { target }, { true }, { true },
        { _, cursor -> history(cursor) }, { _, _ -> create() }, { _, _, _ -> })

    private fun show(
        history: suspend (String?) -> MessagePage,
        create: suspend () -> Session = { created },
        navigate: (String) -> Boolean = { false },
    ) {
        compose.setContent {
            val scope = rememberCoroutineScope()
            val current = remember(scope) { fixtureController(scope, history, create) }
            SideEffect { controller = current }
            val state by current.state.collectAsState()
            LaunchedEffect(current) { current.open() }
            MaterialTheme {
                if (state.visible) ForkDialog(state, current, true) { current.openCreated(navigate) }
            }
        }
        compose.waitUntil(5000) { ::controller.isInitialized && !controller.state.value.loading }
    }

    @Test fun searchLoadsOlderSourceHistoryAndRequiresAVisibleSelection() {
        var pages = 0
        show(history = { cursor ->
            pages++
            if (cursor == null) MessagePage(listOf(user("recent", "Recent prompt")), "older")
            else MessagePage(listOf(user("old", "Older searchable needle")), null)
        })
        compose.onNodeWithTag("fork-create").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("fork-search").performScrollTo().performTextInput("NEEDLE")
        compose.onNodeWithTag("fork-source-recent").assertDoesNotExist()
        compose.onNodeWithTag("fork-load-older").performScrollTo().performClick()
        compose.waitUntil(5000) { controller.state.value.sources.size == 2 }
        compose.onNodeWithTag("fork-source-old").performScrollTo().performClick()
        compose.onNodeWithTag("fork-create").performScrollTo().assertIsEnabled()
        compose.runOnIdle { assertEquals("old", controller.state.value.selectedId); assertEquals(2, pages) }
        compose.onNodeWithTag("fork-search").performScrollTo().performTextReplacement("missing")
        compose.onNodeWithTag("fork-create").performScrollTo().assertIsNotEnabled()
    }

    @Test fun busyPreventsSecondCreateAndFailedNavigationOffersOpenForAcknowledgedId() {
        val release = CompletableDeferred<Unit>()
        var creates = 0
        var opens = 0
        var canNavigate = false
        show(history = { MessagePage(listOf(user("selected", "Source prompt")), null) },
            create = { creates++; release.await(); created },
            navigate = { assertEquals(created.id, it); opens++; canNavigate })
        compose.onNodeWithTag("fork-source-selected").performScrollTo().performClick()
        compose.onNodeWithTag("fork-create").performScrollTo().performClick()
        compose.onNodeWithTag("fork-create").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, creates); release.complete(Unit) }
        compose.waitUntil(5000) { controller.state.value.created != null }
        compose.onNodeWithTag("fork-created-id").performScrollTo().assertTextEquals(created.id)
        compose.onNodeWithTag("fork-create").assertDoesNotExist()
        compose.onNodeWithTag("fork-open").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(controller.state.value.openError); canNavigate = true }
        compose.onNodeWithTag("fork-open").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, creates); assertEquals(2, opens); assertFalse(controller.state.value.visible) }
    }
}
