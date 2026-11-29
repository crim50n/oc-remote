package dev.minios.ocremote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.navigation.NavigationWindow
import dev.minios.ocremote.ui.navigation.ShareTargetPickerDialog
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ShareTargetPickerSearchTest {
    @get:Rule val compose = createComposeRule()

    private fun label(id: Int, vararg args: Any): String =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id, *args)

    @Test fun searchesLoadedHistoryAndSelectsTheCorrectServerForDuplicateIds() {
        val alpha = ServerConfig(id = "alpha", url = "https://alpha.example", name = "Fixture Alpha")
        val beta = ServerConfig(id = "beta", url = "https://beta.example", name = "Fixture Beta")
        val old = Session("shared-id", title = "OldUniqueMatch Alpha", directory = "/fixture/alpha",
            time = Session.Time(1, 1), serverId = alpha.id)
        val duplicate = old.copy(title = "OldUniqueMatch Beta", directory = "/fixture/beta", serverId = beta.id)
        val recent = (1..25).map { index ->
            Session("recent-$index", title = "Recent fixture $index", directory = "/fixture/recent",
                time = Session.Time(1, index.toLong() + 10), serverId = alpha.id)
        }
        var sessions by mutableStateOf(recent + old + duplicate)
        var visible by mutableStateOf(true)
        var selected: Pair<ServerConfig, Session>? = null

        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                if (visible) {
                    ShareTargetPickerDialog(
                        servers = listOf(alpha, beta),
                        sessions = sessions,
                        serverSessions = sessions.groupBy { requireNotNull(it.serverId) }.mapValues { (_, values) ->
                            values.map { it.id }.toSet()
                        },
                        connectedServerIds = setOf(alpha.id, beta.id),
                        preferencesByServer = emptyMap(),
                        favoriteOrder = emptyList(),
                        categories = emptyList(),
                        attachmentCount = 1,
                        onSelectSession = { server, session -> selected = server to session; visible = false },
                        onNewSession = {},
                        onManageServers = {},
                        onDismiss = { visible = false },
                    )
                }
            }
        }

        compose.onNodeWithText("Recent fixture 25").assertIsDisplayed()
        compose.onNodeWithText(old.title!!).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("OldUniqueMatch")
        compose.onNodeWithText(old.title!!).assertIsDisplayed()
        compose.onNodeWithText(duplicate.title!!).assertIsDisplayed()
        compose.onNodeWithText("Recent fixture 25").assertDoesNotExist()

        val updated = duplicate.copy(title = "OldUniqueMatch Beta updated")
        compose.runOnIdle { sessions = recent + old + updated }
        compose.onNode(hasSetTextAction()).assertTextContains("OldUniqueMatch")
        compose.onNodeWithText(updated.title!!).assertIsDisplayed()
        compose.onNodeWithText(duplicate.title!!).assertDoesNotExist()

        compose.onNodeWithContentDescription(label(R.string.cancel)).performClick()
        compose.onNodeWithText("Recent fixture 25").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("no-fixture-match")
        compose.onNodeWithText(label(R.string.sessions_no_search_results)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.cancel)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("OldUniqueMatch Beta")
        compose.onNodeWithText(updated.title!!).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(beta to updated, selected) }
        compose.onNodeWithText(label(R.string.share_send_attachments_to)).assertDoesNotExist()
    }

    @Test fun manyServerShortcutsScrollWithoutCrowdingOutResultsInShortPhoneAndDesktopWindows() {
        val wide = mutableStateOf(false)
        val visible = mutableStateOf(true)
        val servers = List(24) { index ->
            ServerConfig(id = "fixture-$index", name = "Fixture server $index", url = "https://fixture-$index.example")
        }
        val server = servers.first()
        val sessions = List(21) { index ->
            Session(
                "fixture-$index", title = "Share fixture $index", serverId = server.id,
                time = Session.Time(1, index.toLong()),
            )
        }
        var selected: Pair<ServerConfig, Session>? = null
        compose.setContent {
            OpenCodeTheme {
                Box(Modifier.requiredWidth(if (wide.value) 900.dp else 360.dp)) {
                    NavigationWindow {
                        if (visible.value) ShareTargetPickerDialog(
                            servers = servers,
                            sessions = sessions,
                            serverSessions = mapOf(server.id to sessions.map { it.id }.toSet()),
                            connectedServerIds = servers.map { it.id }.toSet(),
                            preferencesByServer = emptyMap(),
                            favoriteOrder = emptyList(),
                            categories = emptyList(),
                            attachmentCount = 1,
                            onSelectSession = { selectedServer, selectedSession ->
                                selected = selectedServer to selectedSession
                                visible.value = false
                            },
                            onNewSession = {},
                            onManageServers = {},
                            onDismiss = { visible.value = false },
                            modifier = Modifier.heightIn(max = 210.dp),
                        )
                    }
                }
            }
        }

        val close = compose.onNodeWithContentDescription(label(R.string.close)).assertIsDisplayed()
        val search = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        val resultList = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        val results = compose.onNode(resultList)
        val matchingSession = compose.onNode(hasText("Share fixture 6") and hasClickAction() and hasAnyAncestor(resultList))
        val lastShortcut = compose.onNodeWithText(label(R.string.sessions_new_on_server, servers.last().displayName))
        for (desktop in listOf(false, true)) {
            compose.runOnIdle { wide.value = desktop }
            compose.onNodeWithText("Share fixture 20").assertIsDisplayed()
            val closeBounds = close.getUnclippedBoundsInRoot()
            val searchBounds = search.getUnclippedBoundsInRoot()
            if (desktop) assertTrue(closeBounds.bottom <= searchBounds.top)
            else assertTrue(closeBounds.top >= results.getUnclippedBoundsInRoot().bottom)

            // The list has 15 recent results, a divider, then each connected server shortcut.
            results.performScrollToIndex(16 + servers.lastIndex)
            lastShortcut.assertIsDisplayed()
            assertEquals(closeBounds, close.getUnclippedBoundsInRoot())
            assertEquals(searchBounds, search.getUnclippedBoundsInRoot())

            // Searching from the shortcut section must reveal the matching result without a manual scroll.
            search.performTextInput("Share fixture 6")
            matchingSession.assertIsDisplayed()
            if (!desktop) compose.onNodeWithContentDescription(label(R.string.cancel)).performClick()
        }
        matchingSession.performClick()
        compose.runOnIdle { assertEquals(server to sessions[6], selected) }
        compose.onNodeWithText(label(R.string.share_send_attachments_to)).assertDoesNotExist()
    }
}
