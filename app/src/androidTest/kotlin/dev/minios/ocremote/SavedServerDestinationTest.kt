package dev.minios.ocremote

import android.os.Bundle
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.serverDestination
import dev.minios.ocremote.ui.navigation.serverViewModelKey
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SavedServerDestinationTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun renamingPreservesOwnerButChangingOrDeletingCoveredConnectionRetiresIt() {
        val a = ServerConfig("profile-a", "https://same.test", password = "other-fixture")
        val b = a.copy(id = "profile-b", name = "Original", password = "previous-fixture",
            localConnectionRevision = "original-opaque-revision")
        val servers = MutableStateFlow(listOf(a, b))
        val retired = AtomicInteger()
        val issuedOwners = AtomicInteger()
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "fixture-home") {
                composable("fixture-home") { Text("Fixture home") }
                composable("fixture-cover") { Text("Fixture cover") }
                serverDestination(Screen.SessionList, servers, { nav.popBackStack() }) { _, server ->
                    val model = viewModel<Probe>(key = serverViewModelKey<Probe>()) {
                        Probe(createSavedStateHandle(), issuedOwners, retired)
                    }
                    Text("${server.displayName}/${model.argumentId}/${server.password == null}/${model.transferOwnerId}")
                }
            }
        }

        compose.runOnIdle { nav.navigate(Screen.SessionList.createRoute(b.id)) }
        compose.onNodeWithText("Original/profile-b/false/owner-1").assertIsDisplayed()
        val entryId = compose.runOnIdle { nav.currentBackStackEntry!!.id }
        val renamed = b.copy(name = "Renamed")
        compose.runOnIdle { servers.value = listOf(a, renamed) }
        compose.onNodeWithText("Renamed/profile-b/false/owner-1").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, retired.get()) }

        compose.runOnIdle { nav.navigate("fixture-cover") }
        compose.onNodeWithText("Fixture cover").assertIsDisplayed()

        compose.runOnIdle {
            servers.value = listOf(a, renamed.copy(url = "https://moved.test", password = null,
                localConnectionRevision = "endpoint-change-opaque-revision"))
        }
        compose.waitUntil(5_000) { retired.get() >= 1 }
        compose.runOnIdle { nav.popBackStack() }
        compose.onNodeWithText("Renamed/profile-b/true/owner-2").assertIsDisplayed()
        compose.runOnIdle { assertEquals(entryId, nav.currentBackStackEntry?.id) }

        compose.runOnIdle { servers.value = listOf(a) }
        compose.waitUntil(5_000) { retired.get() == 2 }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(R.string.session_tabs_server_removed)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(entryId, nav.currentBackStackEntry?.id) }

        // Deletion invalidates the old namespace even if the saved profile ID later reappears.
        compose.runOnIdle {
            servers.value = listOf(a, renamed.copy(localConnectionRevision = "readded-opaque-revision"))
        }
        compose.onNodeWithText("Renamed/profile-b/false/owner-3").assertIsDisplayed()
        compose.runOnIdle { assertEquals(entryId, nav.currentBackStackEntry?.id) }
    }

    @Test
    fun restoringSavedNavigationWithFreshViewModelStoresRetainsCurrentBindingState() =
        verifyBindingRestoration(changeWhileAbsent = false)

    @Test
    fun restorationRejectsAnOlderRevisionEvenWhenTheReaddedConnectionLooksIdentical() =
        verifyBindingRestoration(changeWhileAbsent = true)

    private fun verifyBindingRestoration(changeWhileAbsent: Boolean) {
        val server = ServerConfig("profile", "https://first.test", localConnectionRevision = "first-opaque-revision")
        val latest = server.copy(url = "https://current.test", localConnectionRevision = "latest-opaque-revision")
        val servers = MutableStateFlow(listOf(server))
        val issuedOwners = AtomicInteger()
        val instances = AtomicInteger()
        val retired = AtomicInteger()
        val restoration = mutableStateOf<Bundle?>(null)
        val originalOwner = FixtureOwner()
        val recreatedOwner = FixtureOwner()
        lateinit var nav: NavHostController
        try {
            compose.setContent {
                val saved = restoration.value
                key(saved != null) {
                    val owner = if (saved == null) originalOwner else recreatedOwner
                    CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                        nav = rememberNavController()
                        if (runCatching { nav.graph }.isFailure) saved?.let(nav::restoreState)
                        NavHost(nav, startDestination = "fixture-home") {
                            composable("fixture-home") { Text("Fixture home") }
                            serverDestination(Screen.SessionList, servers, { nav.popBackStack() }) { _, _ ->
                                val model = viewModel<Probe>(key = serverViewModelKey<Probe>()) {
                                    instances.incrementAndGet()
                                    Probe(createSavedStateHandle(), issuedOwners, retired)
                                }
                                Text("${model.argumentId}/${model.transferOwnerId}")
                            }
                        }
                    }
                }
            }
            compose.runOnIdle { nav.navigate(Screen.SessionList.createRoute(server.id)) }
            compose.onNodeWithText("profile/owner-1").assertIsDisplayed()
            compose.runOnIdle { servers.value = listOf(latest) }
            compose.onNodeWithText("profile/owner-2").assertIsDisplayed()
            val entryId = compose.runOnIdle { nav.currentBackStackEntry!!.id }
            compose.runOnIdle {
                val saved = requireNotNull(nav.saveState())
                // No live binding can observe the deletion/re-add before the saved entry is restored.
                originalOwner.viewModelStore.clear()
                if (changeWhileAbsent) {
                    servers.value = listOf(latest.copy(localConnectionRevision = "readded-opaque-revision"))
                }
                restoration.value = saved
            }
            compose.waitUntil(5_000) { instances.get() >= 3 }
            val expectedOwners = if (changeWhileAbsent) 3 else 2
            compose.onNodeWithText("profile/owner-$expectedOwners").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(3, instances.get())
                assertEquals(expectedOwners, issuedOwners.get())
                assertEquals(entryId, nav.currentBackStackEntry?.id)
            }
        } finally {
            compose.runOnIdle {
                originalOwner.viewModelStore.clear()
                recreatedOwner.viewModelStore.clear()
            }
        }
    }

    private class FixtureOwner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private class Probe(
        savedState: SavedStateHandle,
        issuedOwners: AtomicInteger,
        private val retired: AtomicInteger,
    ) : ViewModel() {
        val argumentId = savedState.get<String>("serverId")
        val transferOwnerId = savedState.get<String>("transferOwnerId") ?: "owner-${issuedOwners.incrementAndGet()}"
            .also { savedState["transferOwnerId"] = it }

        override fun onCleared() {
            retired.incrementAndGet()
        }
    }
}
