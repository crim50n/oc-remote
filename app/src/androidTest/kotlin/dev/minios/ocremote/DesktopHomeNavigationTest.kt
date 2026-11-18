package dev.minios.ocremote

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.PageTab
import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.data.repository.WorkspacePage
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.navigation.DesktopSessionTabs
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.openServersHome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class DesktopHomeNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fixedHomeActionReusesHomeWithoutClosingOrSelectingOpenTabs() {
        lateinit var navigation: NavHostController
        var selected = 0
        var closed = 0
        val session = SessionTab("server", "draft-session", "Draft", hasDraft = true)
        // Home has been closed in the tab strip; other tabs remain open.
        val tabs = listOf(session, PageTab(WorkspacePage.SETTINGS, "Settings"))
        val tabsEnabled = mutableStateOf(true)
        compose.setContent {
            navigation = rememberNavController()
            val entry by navigation.currentBackStackEntryAsState()
            MaterialTheme {
                Column {
                    DesktopSessionTabs(if (tabsEnabled.value) tabs else emptyList(),
                        listOf(ServerConfig(id = "server", url = "http://fixture.example")),
                        emptyMap(), emptySet(), emptySet(), session.key,
                        onSelect = { selected++ }, onClose = { closed++ }, onOrder = { _, _ -> }, onAdd = {},
                        onServers = { navigation.openServersHome() },
                        tabsEnabled = tabsEnabled.value, sessionActive = entry?.destination?.route == "fixture-chat")
                    NavHost(navigation, startDestination = Screen.Home.route, modifier = Modifier.weight(1f)) {
                        composable(Screen.Home.route) { Text("Fixture home") }
                        composable("fixture-chat") { Text("Fixture session") }
                    }
                }
            }
        }
        lateinit var homeId: String
        compose.runOnIdle {
            homeId = navigation.currentBackStackEntry!!.id
            navigation.navigate("fixture-chat")
        }
        val description = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.menu_servers_sessions)
        compose.onNodeWithContentDescription(description).assertIsDisplayed().performClick()
        compose.onNodeWithText("Fixture home").assertIsDisplayed()
        compose.onNodeWithContentDescription(description).performClick()
        compose.runOnIdle {
            assertEquals(homeId, navigation.currentBackStackEntry!!.id)
            assertNull(navigation.previousBackStackEntry)
            assertEquals(0, selected)
            assertEquals(0, closed)
            assertEquals(session, tabs.first())
            assertEquals(2, tabs.size)
            tabsEnabled.value = false
        }
        compose.onNodeWithContentDescription(description).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(homeId, navigation.currentBackStackEntry!!.id)
            assertNull(navigation.previousBackStackEntry)
        }
    }
}
