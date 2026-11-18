package dev.minios.ocremote.ui.navigation

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.chat.ChatViewModel
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import io.ktor.client.request.HttpRequestPipeline
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real Navigation Compose entries + production ChatViewModels, entirely offline. */
class ForkNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun parentChildForkCreatesFreshChatViewModelAndBackKeepsOriginalParentIdentity() {
        val fixture = Fixture()
        lateinit var navigation: NavHostController
        val models = mutableMapOf<String, ChatViewModel>()
        try {
            compose.setContent {
                navigation = rememberNavController()
                NavHost(navigation, startDestination = "fixture-home") {
                    composable("fixture-home") { Text("Home") }
                    composable(Screen.Chat.routePattern, arguments = listOf(
                        navArgument("serverUrl") { type = NavType.StringType },
                        navArgument("username") { type = NavType.StringType },
                        navArgument("password") { type = NavType.StringType },
                        navArgument("serverName") { type = NavType.StringType },
                        navArgument("serverId") { type = NavType.StringType },
                        navArgument("sessionId") { type = NavType.StringType },
                        navArgument("openTerminal") { type = NavType.BoolType; defaultValue = false },
                        navArgument("ownerTabKey") { type = NavType.StringType; defaultValue = "" },
                    )) { entry ->
                        val model = remember(entry) { fixture.model(entry) }
                        SideEffect { models[entry.id] = model }
                        Text("Immutable session: ${model.sessionId}")
                    }
                }
            }
            compose.runOnIdle { navigation.navigate(fixture.route("parent")) }
            compose.onNodeWithText("Immutable session: parent").assertIsDisplayed()
            lateinit var parent: NavBackStackEntry
            lateinit var parentModel: ChatViewModel
            compose.runOnIdle {
                parent = navigation.currentBackStackEntry!!
                parentModel = models.getValue(parent.id)
                navigation.navigate(fixture.route("child", "${fixture.serverId}:parent"))
            }
            compose.onNodeWithText("Immutable session: child").assertIsDisplayed()
            lateinit var child: NavBackStackEntry
            lateinit var childModel: ChatViewModel
            compose.runOnIdle { child = navigation.currentBackStackEntry!!; childModel = models.getValue(child.id) }
            compose.waitUntil(5000) { child.lifecycle.currentState == Lifecycle.State.RESUMED }
            compose.runOnIdle { assertTrue(navigation.openForkSession(child, "fork")) }
            compose.onNodeWithText("Immutable session: fork").assertIsDisplayed()
            lateinit var fork: NavBackStackEntry
            lateinit var forkModel: ChatViewModel
            compose.runOnIdle {
                fork = navigation.currentBackStackEntry!!
                forkModel = models.getValue(fork.id)
                assertNotEquals(parent.id, fork.id)
                assertNotEquals(child.id, fork.id)
                assertNotSame(parentModel, forkModel)
                assertNotSame(childModel, forkModel)
                assertEquals("fork", forkModel.sessionId)
                assertEquals("Fork draft", forkModel.draftText.value)
                assertEquals("parent", parentModel.sessionId)
                assertEquals("Parent draft", parentModel.draftText.value)
                assertFalse(navigation.openForkSession(child, "another-fork")) // stale callback cannot redirect
            }
            compose.waitUntil(5000) { fork.lifecycle.currentState == Lifecycle.State.RESUMED }
            compose.runOnIdle {
                assertTrue(navigation.openForkSession(fork, "fork")) // same identity is a no-op
                assertEquals(fork.id, navigation.currentBackStackEntry!!.id)
                assertTrue(navigation.popBackStack())
            }
            compose.onNodeWithText("Immutable session: parent").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(parent.id, navigation.currentBackStackEntry!!.id)
                assertSame(parentModel, models.getValue(parent.id))
                assertEquals("parent", parent.arguments!!.getString("sessionId"))
                assertEquals("parent", parentModel.sessionId)
                assertEquals(0, fixture.requests.get())
            }
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    private class Fixture {
        val serverId = "fork-nav-${UUID.randomUUID()}"
        private val base = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(base.cacheDir, serverId).apply { check(mkdirs()) }
        private val preferenceNames = mutableSetOf<String>()
        private val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getCacheDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences("$serverId-$name".also(preferenceNames::add), mode)
        }
        private val json = NetworkModule.provideJson()
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val requests = AtomicInteger()
        private val client = NetworkModule.provideHttpClient(json).also { client ->
            client.requestPipeline.intercept(HttpRequestPipeline.Before) {
                requests.incrementAndGet()
                throw IOException("Offline navigation fixture must not make HTTP requests")
            }
        }
        private val settings = SettingsRepository(preferences, json, context)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val drafts = DraftRepository(context)
        private val pending = PendingPromptRepository(context, json)
        private val connections = ServerConnectionStateRepository()
        private val workspace = SessionWorkspaceRepository(context, json)
        private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val events = ServerEventStore(eventScope)
        val stores = mutableSetOf<ViewModelStore>()

        init {
            events.setSessions(serverId, listOf("parent", "child", "fork").map { id ->
                Session(id, directory = "/fixture", parentId = "parent".takeIf { id == "child" }, time = Session.Time(1, 1))
            })
            drafts.saveDraft("$serverId:parent", Draft(text = "Parent draft"))
            drafts.saveDraft("$serverId:fork", Draft(text = "Fork draft"))
        }

        fun route(id: String, owner: String? = null) = Screen.Chat.createRoute(
            "https://offline-fork.example", "", "", "Fixture", serverId, id, ownerTabKey = owner)

        fun model(entry: NavBackStackEntry): ChatViewModel {
            stores += entry.viewModelStore
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(
                    context, SavedStateHandle(listOf("serverUrl", "username", "password", "serverName", "serverId", "sessionId")
                        .associateWith { entry.arguments!!.getString(it).orEmpty() }),
                    events, api, drafts, settings, pending, connections, workspace, json,
                    dev.minios.ocremote.files.fixtureFileTransfers(context, api, connections, eventScope),
                ) as T
            }
            return ViewModelProvider(entry, factory)[ChatViewModel::class.java]
        }

        fun close() = runBlocking {
            ServerTerminalRegistry.clearForServer(serverId)
            eventScope.cancel()
            withTimeout(5000) { eventScope.coroutineContext[Job]!!.join() }
            client.close()
            withTimeout(5000) { client.coroutineContext[Job]!!.join() }
            preferenceNames.forEach(base::deleteSharedPreferences)
            root.deleteRecursively()
        }
    }
}
