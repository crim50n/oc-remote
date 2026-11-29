package dev.minios.ocremote

import android.net.Uri
import android.os.Bundle
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.ServerRouteArgument
import dev.minios.ocremote.ui.navigation.SharedDraftNavigation
import dev.minios.ocremote.ui.navigation.serverDestination
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class NavigationSavedStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun restoredChatKeepsExactServerAndOwnerWithoutConnectionArguments() {
        lateinit var nav: NavHostController
        val restoration = mutableStateOf<Bundle?>(null)
        val target = Screen.Chat.createRoute("profile-b", "shared/session", ownerTabKey = "profile-b:root")
        compose.setContent {
            key(restoration.value != null) {
                nav = rememberNavController()
                if (nav.graphOrNull() == null) restoration.value?.let(nav::restoreState)
                NavHost(nav, startDestination = Screen.Home.route) {
                    composable(Screen.Home.route) { Text("Fixture home") }
                    composable(Screen.Chat.routePattern, arguments = Screen.Chat.arguments) {
                        Text("Fixture chat")
                    }
                }
            }
        }
        compose.runOnIdle { nav.navigate(target) }
        compose.onNodeWithText("Fixture chat").assertIsDisplayed()
        compose.runOnIdle { restoration.value = requireNotNull(nav.saveState()) }
        compose.onNodeWithText("Fixture chat").assertIsDisplayed()
        compose.runOnIdle {
            val args = requireNotNull(nav.currentBackStackEntry?.arguments)
            assertEquals("profile-b", args.getString(ServerRouteArgument.SERVER_ID.key))
            assertEquals("shared/session", args.getString(ServerRouteArgument.SESSION_ID.key))
            assertEquals("profile-b:root", args.getString(ServerRouteArgument.OWNER_TAB_KEY.key))
            assertFalse(args.keySet().any { it in setOf("serverUrl", "username", "password", "serverName") })
            nav.popBackStack()
        }
        compose.onNodeWithText("Fixture home").assertIsDisplayed()
    }

    private fun NavHostController.graphOrNull() = runCatching { graph }.getOrNull()

    @Test
    fun changingOrRemovingSelectedProfileRetiresItsOwnerWithoutOpeningSameUrlProfile() {
        val endpoint = "https://fixture.example"
        val a = ServerConfig(id = "profile-a", url = endpoint, password = "marker-a")
        val b = ServerConfig(id = "profile-b", url = endpoint, password = "marker-b")
        val registry = MutableStateFlow<SavedServerRegistry>(SavedServerRegistry.Available(listOf(a, b)))
        val owners = CopyOnWriteArrayList<RouteFixtureOwner>()
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = Screen.Home.route) {
                composable(Screen.Home.route) { Text("Fixture home") }
                serverDestination(Screen.Chat, registry, onBack = { nav.popBackStack() }) { _, server ->
                    val owner = viewModel<RouteFixtureOwner> { RouteFixtureOwner(server).also(owners::add) }
                    Text("Bound ${owner.server.id}")
                }
            }
        }
        compose.runOnIdle { nav.navigate(Screen.Chat.createRoute("profile-b", "shared")) }
        compose.onNodeWithText("Bound profile-b").assertIsDisplayed()
        compose.runOnIdle { registry.value = SavedServerRegistry.Available(listOf(a, b.copy(password = null))) }
        compose.waitUntil(5_000) { owners.size == 2 }
        compose.runOnIdle {
            assertTrue(owners.first().cleared)
            assertNull(owners.last().server.password)
            registry.value = SavedServerRegistry.Available(listOf(a))
        }
        compose.waitUntil(5_000) { owners.lastOrNull()?.cleared == true }
        compose.runOnIdle { assertEquals(listOf("profile-b", "profile-b"), owners.map { it.server.id }) }
    }

    private class RouteFixtureOwner(val server: ServerConfig) : ViewModel() {
        @Volatile var cleared = false
        override fun onCleared() { cleared = true }
    }

    @Test
    fun shareIsScopedToTheSelectedProfileAndAnOldImportCannotClearANewDelivery() {
        lateinit var shares: SharedDraftNavigation
        val uri = Uri.parse("content://fixture/attachment")
        compose.setContent { shares = SharedDraftNavigation.remember() }
        compose.runOnIdle {
            shares.receive(listOf(uri, uri, Uri.parse("file:///fixture/not-granted")))
            shares.select("profile-b")
            shares.sessionCreated("profile-a", "same-session")
            assertNull(shares.forSession("profile-a", "same-session"))
            assertNull(shares.forSession("profile-b", "same-session"))
            shares.sessionCreated("profile-b", "same-session")
            val first = requireNotNull(shares.forSession("profile-b", "same-session"))
            assertEquals(listOf(uri), first.uris)

            shares.receive(listOf(uri))
            shares.select("profile-b", "same-session")
            shares.clear(first.id)
            val second = requireNotNull(shares.forSession("profile-b", "same-session"))
            shares.clear(second.id)
            assertNull(shares.delivery)
        }
    }

    @Test
    fun shareCreationOnlyBindsTheDeliveryCapturedByTheAdmittedRequest() {
        lateinit var shares: SharedDraftNavigation
        val first = Uri.parse("content://fixture/first")
        val latest = Uri.parse("content://fixture/latest")
        val serverId = "profile"
        val entryId = "sessions-entry"
        compose.setContent { shares = SharedDraftNavigation.remember() }
        compose.runOnIdle {
            shares.receive(listOf(first), id = "previous-delivery")
            shares.select(serverId, creationEntryId = entryId)
            val earlierRequest = requireNotNull(shares.creationDeliveryId(serverId, entryId))

            shares.receive(listOf(latest), id = "replacement-delivery")
            shares.select(serverId, creationEntryId = entryId)
            shares.sessionCreated(serverId, "old-request", entryId, earlierRequest)
            shares.sessionCreated(serverId, "unshared-request", entryId)
            assertNull(shares.forSession(serverId, "old-request"))
            assertNull(shares.forSession(serverId, "unshared-request"))
            assertNull(shares.delivery?.sessionId)
            assertEquals("replacement-delivery", shares.creationDeliveryId(serverId, entryId))

            shares.sessionCreated(serverId, "intended-request", entryId, "replacement-delivery")
            val delivery = requireNotNull(shares.forSession(serverId, "intended-request"))
            assertEquals("replacement-delivery", delivery.id)
            assertEquals(listOf(latest), delivery.uris)
        }
    }
}
