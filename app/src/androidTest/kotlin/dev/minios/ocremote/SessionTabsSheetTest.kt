package dev.minios.ocremote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.ClosedWorkspaceTab
import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.navigation.ClosedTabsDialog
import dev.minios.ocremote.ui.navigation.NavigationWindow
import dev.minios.ocremote.ui.navigation.SessionTabsSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionTabsSheetTest {
    @get:Rule val compose = createComposeRule()

    @Test fun closingTabDoesNotActivateIt() {
        var selected = 0
        var closed = 0
        var dismissed = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            MaterialTheme {
                SessionTabsSheet(
                    tabs = listOf(SessionTab("server", "session", "Workspace chat")),
                    servers = listOf(ServerConfig(id = "server", url = "http://localhost", name = "Laptop")),
                    sessions = emptyList(), statuses = emptyMap(), attentionSessionIds = emptySet(),
                    connectedServerIds = emptySet(), activeKey = null, canUndo = false,
                    onSelect = { selected++ }, onClose = { closed++ }, onUndo = {},
                    onMove = { _, _ -> }, onAdd = {}, onDismiss = { dismissed++ },
                )
            }
        }
        compose.onNodeWithText("Workspace chat").assertIsDisplayed()
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        compose.onNodeWithContentDescription(context.getString(R.string.close)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.session_tabs_count, 1)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.session_tabs_search)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.session_tabs_close_hint)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.session_tabs_earlier)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.session_tabs_later)).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.session_tabs_close)).performClick()
        compose.runOnIdle {
            assertEquals(0, selected)
            assertEquals(1, closed)
        }
        compose.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        compose.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test fun plusOpensExistingSessionsWithoutCreationOption() {
        var selected: dev.minios.ocremote.data.repository.WorkspaceTab? = null
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            MaterialTheme {
                SessionTabsSheet(
                    tabs = emptyList(),
                    servers = listOf(ServerConfig(id = "server", url = "http://localhost", name = "Laptop")),
                    sessions = listOf(Session(id = "existing", title = "Existing session", time = Session.Time(1, 1), serverId = "server")),
                    statuses = emptyMap(), attentionSessionIds = emptySet(), connectedServerIds = setOf("server"),
                    activeKey = null, canUndo = false, onSelect = { selected = it }, onClose = {}, onUndo = {},
                    onMove = { _, _ -> }, onAdd = {}, onDismiss = {},
                    serverSessions = mapOf("server" to setOf("existing")),
                )
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.session_tabs_add)).performClick()
        compose.onNodeWithText(context.getString(R.string.menu_new_session)).assertDoesNotExist()
        compose.onNodeWithText("Existing session").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("server:existing", selected?.key) }
    }

    @Test fun searchBackAndHistoryStayWithinTheTabSwitcher() {
        var historyOpened = 0
        var dismissed = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            MaterialTheme {
                SessionTabsSheet(
                    tabs = listOf(SessionTab("server", "session", "Workspace chat")),
                    servers = emptyList(), sessions = emptyList(), statuses = emptyMap(),
                    attentionSessionIds = emptySet(), connectedServerIds = emptySet(), activeKey = null,
                    canUndo = true, onSelect = {}, onClose = {}, onUndo = {},
                    onMove = { _, _ -> }, onAdd = {}, onDismiss = { dismissed++ },
                    onHistory = { historyOpened++ },
                )
            }
        }
        val back = compose.onNodeWithContentDescription(context.getString(R.string.back))
        val search = compose.onNode(hasSetTextAction())
        compose.onNodeWithContentDescription(context.getString(R.string.session_tabs_search)).performClick()
        search.performTextInput("no matching tabs")
        compose.onNodeWithText("Workspace chat").assertDoesNotExist()
        back.performClick()
        search.assertDoesNotExist()
        compose.onNodeWithText("Workspace chat").assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.tabs_recently_closed)).performClick()
        compose.runOnIdle {
            assertEquals(1, historyOpened)
            assertEquals(0, dismissed)
        }
        back.performClick()
        compose.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test fun historyCloseUsesTheParentLayoutAndStaysOutsideTheList() {
        val wide = mutableStateOf(false)
        val visible = mutableStateOf(true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = ServerConfig(id = "server", url = "http://localhost", name = "Laptop")
        val entries = List(30) { ClosedWorkspaceTab(SessionTab(server.id, "session-$it", "Closed chat $it"), it) }
        compose.setContent {
            MaterialTheme {
                Box(Modifier.requiredWidth(if (wide.value) 900.dp else 360.dp)) {
                    NavigationWindow {
                        if (visible.value) ClosedTabsDialog(entries, listOf(server), {}, { visible.value = false })
                    }
                }
            }
        }

        val close = compose.onNodeWithContentDescription(context.getString(R.string.close)).assertIsDisplayed()
        val list = compose.onNode(hasScrollAction())
        val compact = close.getUnclippedBoundsInRoot()
        assertTrue(compact.top >= list.getUnclippedBoundsInRoot().bottom)
        list.performScrollToIndex(entries.lastIndex)
        compose.onNodeWithText("Closed chat 0").assertIsDisplayed()
        assertEquals(compact, close.getUnclippedBoundsInRoot())

        compose.runOnIdle { wide.value = true }
        assertTrue(close.getUnclippedBoundsInRoot().bottom <= list.getUnclippedBoundsInRoot().top)
        close.performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
    }
}
