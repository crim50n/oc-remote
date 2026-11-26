package dev.minios.ocremote.ui.screens.chat

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.SessionTabAction
import dev.minios.ocremote.ui.navigation.displayedSessionMenuKey
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Navigation + real ChatRoute/ViewModel/menu/clipboard callbacks. No socket or model calls. */
class SessionCopyIntegrationTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    @Test(timeout = 120_000) fun phoneV2RootChildNestedAndBackCopyDisplayedIdentityOffline() = navigationCopies(false, ServerProtocol.V2)
    @Test(timeout = 120_000) fun desktopV1RootChildNestedAndBackCopyDisplayedIdentityOffline() = navigationCopies(true, ServerProtocol.V1)

    private fun navigationCopies(desktop: Boolean, protocol: ServerProtocol) {
        val fixture = Fixture()
        val clipboard = RecordingClipboard()
        val request = mutableStateOf<SessionTabAction?>(null)
        val visible = mutableStateOf(true)
        lateinit var navigation: NavHostController
        val models = mutableMapOf<String, ChatViewModel>()
        var openedWebLink: String? = null
        try {
            fixture.confirmProtocol(protocol)
            fixture.saveDraft("root", "Root draft")
            fixture.saveDraft("child", "Child-only draft")
            compose.setContent {
                if (visible.value) {
                    MaterialTheme {
                        CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                            navigation = rememberNavController()
                            NavHost(navigation, startDestination = "fixture-home") {
                                composable("fixture-home") { Text("Fixture home") }
                                composable(Screen.Chat.routePattern, arguments = Screen.Chat.arguments) { entry ->
                                    val model = remember(entry) { fixture.model(entry) }
                                    SideEffect { models[entry.id] = model }
                                    ChatRoute(desktopTabsVisible = desktop, viewModel = model,
                                        requestedTabAction = request.value, onTabActionHandled = { request.value = null },
                                        onOpenInWebView = { path -> openedWebLink = path },
                                        onNavigateBack = { navigation.popBackStack() }, isServerConnected = false)
                                }
                            }
                        }
                    }
                }
            }
            compose.runOnIdle { navigation.navigate(fixture.route("root")) }
            fun openMenu() {
                if (desktop) compose.runOnIdle {
                    val entry = navigation.currentBackStackEntry!!
                    val key = displayedSessionMenuKey("${fixture.serverId}:root", entry.arguments?.getString("serverId"),
                        entry.arguments?.getString("sessionId"), entry.arguments?.getString("ownerTabKey"))
                    // Exercise the same owner→displayed target selection as the real desktop tab menu.
                    assertEquals(models.getValue(entry.id).workspaceKey, key)
                    request.value = SessionTabAction.OPEN_MENU
                }
                else compose.onNodeWithContentDescription(context.getString(R.string.more_options)).performClick()
                text(R.string.menu_copy_session_id).assertIsEnabled()
            }
            fun verify(id: String) {
                compose.waitForIdle()
                compose.waitUntil(5000) { models[navigation.currentBackStackEntry?.id]?.uiState?.value?.sessionLoaded == true }
                openMenu()
                text(R.string.menu_copy_session_link).assertDoesNotExist()
                text(R.string.session_link_private_hint).assertDoesNotExist()
                if (id != "root") {
                    text(R.string.menu_rename_session).assertDoesNotExist()
                    text(R.string.menu_share_session).assertDoesNotExist()
                    text(R.string.cmd_unshare).assertDoesNotExist()
                    text(R.string.menu_fork_session).assertDoesNotExist()
                }
                text(R.string.menu_copy_session_id).performScrollTo().performClick()
                compose.waitUntil(5000) { clipboard.value?.text == id }
                compose.runOnIdle {
                    assertEquals(id, clipboard.value!!.text)
                    assertFalse(clipboard.value!!.text.contains("fixture-password"))
                    assertEquals(0, fixture.requests.get())
                }
            }
            verify("root")
            val rootComposer = compose.onNodeWithTag("chat-composer-field")
            rootComposer.assertTextEquals("Root draft")
            compose.runOnIdle { navigation.navigate(fixture.route("child", "${fixture.serverId}:root")) }
            verify("child")
            rootComposer.assertDoesNotExist()
            compose.runOnIdle {
                val entry = navigation.currentBackStackEntry!!
                assertEquals("${fixture.serverId}:root", entry.arguments?.getString("ownerTabKey"))
                assertEquals("Child-only draft", models.getValue(entry.id).draftText.value)
            }
            compose.runOnIdle { navigation.navigate(fixture.route("nested", "${fixture.serverId}:root")) }
            verify("nested")
            compose.runOnIdle { navigation.popBackStack() }
            verify("child")
            compose.runOnIdle { navigation.popBackStack() }
            verify("root")
            rootComposer.assertTextEquals("Root draft")
            openMenu()
            text(R.string.menu_open_in_web).performScrollTo().performClick()
            text(R.string.web_opening_in_app).assertIsEnabled()
            compose.runOnIdle { assertNull(openedWebLink) }
            text(R.string.web_opening_in_app).performClick()
            compose.waitUntil(5000) { openedWebLink != null }
            compose.runOnIdle {
                val model = models.getValue(navigation.currentBackStackEntry!!.id)
                assertEquals(model.currentSessionCopyState().webLink!!.path, openedWebLink)
                assertEquals("root", clipboard.value!!.text)
                fixture.retireConfiguration()
            }
            openMenu()
            text(R.string.menu_copy_session_id).assertIsEnabled()
            text(R.string.menu_copy_session_link).assertDoesNotExist()
            text(R.string.menu_open_in_web).assertIsNotEnabled()
            text(R.string.session_link_unavailable).assertDoesNotExist()
            compose.runOnIdle { assertEquals(5, clipboard.writes); assertEquals(0, fixture.requests.get()) }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    @Test(timeout = 120_000) fun unknownProtocolDisablesWebAndClipboardFailureShowsChatSnackbar() {
        val fixture = Fixture()
        val clipboard = RecordingClipboard().apply { failWrites = true }
        val visible = mutableStateOf(true)
        lateinit var model: ChatViewModel
        try {
            compose.runOnIdle { model = fixture.standaloneModel("root") }
            compose.setContent {
                if (visible.value) {
                    MaterialTheme {
                        CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                            ChatRoute(viewModel = model, onNavigateBack = {}, isServerConnected = false)
                        }
                    }
                }
            }
            compose.onNodeWithContentDescription(context.getString(R.string.more_options)).performClick()
            text(R.string.menu_copy_session_link).assertDoesNotExist()
            text(R.string.menu_open_in_web).assertIsNotEnabled()
            text(R.string.session_link_unavailable).assertDoesNotExist()
            text(R.string.menu_copy_session_id).performScrollTo().performClick()
            text(R.string.session_copy_failed).assertIsDisplayed()
            compose.runOnIdle { assertNull(clipboard.value); assertEquals(0, fixture.requests.get()) }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    private class RecordingClipboard : ClipboardManager {
        var value: AnnotatedString? = null
        var writes = 0
        var failWrites = false
        override fun getText() = value
        override fun setText(annotatedString: AnnotatedString) {
            if (failWrites) throw SecurityException("Clipboard fixture rejected the write")
            writes++
            value = annotatedString
        }
    }

    private class Fixture {
        val serverId = "copy-${UUID.randomUUID()}"
        val url = "https://$serverId.example/proxy"
        private val server = ServerConfig(serverId, url, "fixture-user", "fixture-password", "Fixture")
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
                throw IOException("Session copying must not perform HTTP IO")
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
            connections.updateConfigurations(listOf(server))
            events.setSessions(serverId, listOf("root", "child", "nested").map { id ->
                Session(id, directory = "/fixture/项目 %", workspaceId = "workspace-$id",
                    parentId = when (id) { "child" -> "root"; "nested" -> "child"; else -> null },
                    title = "Displayed $id", time = Session.Time(1, 1))
            })
        }

        fun confirmProtocol(protocol: ServerProtocol) = runBlocking {
            val engine = object : HttpClientEngineBase("session-copy-protocol") {
                override val config = HttpClientEngineConfig()
                override val dispatcher = Dispatchers.IO
                @OptIn(io.ktor.util.InternalAPI::class)
                override suspend fun execute(data: HttpRequestData): HttpResponseData {
                    val info = data.url.encodedPath.endsWith("/api/info")
                    val body = if (info && protocol == ServerProtocol.V2) """{"version":"2.2.5"}"""
                        else if (!info) """{"healthy":true,"version":"1.19.5"}""" else "{}"
                    return HttpResponseData(if (info && protocol == ServerProtocol.V1) HttpStatusCode.NotFound else HttpStatusCode.OK,
                        GMTDate(), headersOf(HttpHeaders.ContentType, "application/json"), HttpProtocolVersion.HTTP_1_1,
                        ByteReadChannel(body), callContext())
                }
            }
            HttpClient(engine).use { fixtureClient ->
                withTimeout(10_000) {
                    ServerProtocolRegistry.resolve(fixtureClient, json,
                        ServerConnection.from(url, "fixture-user", "fixture-password"))
                }
            }
        }

        fun route(id: String, owner: String? = null) = Screen.Chat.createRoute(serverId, id, ownerTabKey = owner)

        fun saveDraft(id: String, text: String) = drafts.saveDraft("$serverId:$id", Draft(text = text))

        fun retireConfiguration() = connections.updateConfigurations(emptyList())

        fun standaloneModel(id: String): ChatViewModel {
            val store = ViewModelStore().also(stores::add)
            return createModel(SavedStateHandle(mapOf("serverId" to serverId, "sessionId" to id))).also {
                store.put("chat", it)
            }
        }

        fun model(entry: NavBackStackEntry): ChatViewModel {
            stores += entry.viewModelStore
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = createModel(SavedStateHandle(
                    listOf("serverId", "sessionId", "ownerTabKey")
                        .associateWith { entry.arguments!!.getString(it).orEmpty() })) as T
            }
            return ViewModelProvider(entry, factory)[ChatViewModel::class.java]
        }

        private fun createModel(handle: SavedStateHandle) = ChatViewModel(
            context, handle, events, api, drafts, settings, pending, connections, workspace, json,
            dev.minios.ocremote.files.fixtureFileTransfers(context, api, connections, eventScope), server)

        fun close() = runBlocking {
            ServerTerminalRegistry.clearForServer(serverId)
            eventScope.cancel()
            withTimeout(5000) { eventScope.coroutineContext[Job]!!.join() }
            client.close()
            withTimeout(5000) { client.coroutineContext[Job]!!.join() }
            preferenceNames.forEach(base::deleteSharedPreferences)
            root.deleteRecursively()
            assertEquals(0, requests.get())
        }
    }
}
