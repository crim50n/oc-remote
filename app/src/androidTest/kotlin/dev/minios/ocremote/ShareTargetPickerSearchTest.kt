package dev.minios.ocremote

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.navigation.ShareTargetPickerDialog
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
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
        compose.onNodeWithText(label(R.string.sessions_new_on_server, alpha.displayName)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.sessions_new_on_server, beta.displayName)).assertIsDisplayed()

        val updated = duplicate.copy(title = "OldUniqueMatch Beta updated")
        compose.runOnIdle { sessions = recent + old + updated }
        compose.onNode(hasSetTextAction()).assertTextContains("OldUniqueMatch")
        compose.onNodeWithText(updated.title!!).assertIsDisplayed()
        compose.onNodeWithText(duplicate.title!!).assertDoesNotExist()

        compose.onNodeWithContentDescription(label(R.string.cancel)).performClick()
        compose.onNodeWithText("Recent fixture 25").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("no-fixture-match")
        compose.onNodeWithText(label(R.string.sessions_no_search_results)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.sessions_new_on_server, beta.displayName)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.cancel)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("OldUniqueMatch Beta")
        compose.onNodeWithText(updated.title!!).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(beta to updated, selected) }
        compose.onNodeWithText(label(R.string.share_send_attachments_to)).assertDoesNotExist()
    }
}
