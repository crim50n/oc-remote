package dev.minios.ocremote.ui.screens.chat

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.MotionDurationScale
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
import androidx.navigation.compose.currentBackStackEntryAsState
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
import dev.minios.ocremote.ui.navigation.leaveDeletedChat
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Navigation + real ChatRoute/ViewModel/menu actions through an in-process HTTP fixture. */
@OptIn(ExperimentalTestApi::class)
class SessionCopyIntegrationTest {
    private val motion = object : MotionDurationScale { override var scaleFactor = 1f }
    @get:Rule val compose = createComposeRule(effectContext = motion)
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    @Test(timeout = 120_000) fun phoneV2RootChildNestedAndBackCopyDisplayedIdentityOffline() = navigationCopies(false, ServerProtocol.V2)
    @Test(timeout = 120_000) fun desktopV1RootChildNestedAndBackCopyDisplayedIdentityOffline() = navigationCopies(true, ServerProtocol.V1)

    @Test(timeout = 120_000) fun phoneV1DeleteChildShowsFailureAndReturnsToParentOnlyOnSuccess() =
        navigationDeletes(false, ServerProtocol.V1)

    @Test(timeout = 120_000) fun desktopV2LateDeleteDoesNotPopTheChatCoveringItsOrigin() =
        navigationDeletes(true, ServerProtocol.V2)

    @Test(timeout = 120_000) fun phoneV2DeleteUsesNoArtificialMenuDelayWhenMotionIsDisabled() {
        motion.scaleFactor = 0f
        navigationDeletes(false, ServerProtocol.V2)
    }

    private fun navigationDeletes(desktop: Boolean, protocol: ServerProtocol) {
        val peer = DeletePeer(protocol)
        val fixture = Fixture(peer)
        val menu = mutableStateOf<String?>(null)
        val visible = mutableStateOf(true)
        lateinit var navigation: NavHostController
        try {
            fixture.confirmProtocol(protocol)
            fixture.prepareDeletion()
            compose.setContent {
                if (visible.value) MaterialTheme {
                    navigation = rememberNavController()
                    NavHost(
                        navigation,
                        startDestination = Screen.Home.route,
                        enterTransition = { fadeIn(tween(700)) },
                        exitTransition = { fadeOut(tween(700)) },
                    ) {
                        composable(Screen.Home.route) { Text("Fixture home") }
                        composable("covered") { Text("Another destination") }
                        composable(Screen.Chat.routePattern, arguments = Screen.Chat.arguments) { entry ->
                            val current = navigation.currentBackStackEntryAsState().value
                            val model = remember(entry) { fixture.model(entry) }
                            ChatRoute(
                                desktopTabsVisible = desktop,
                                viewModel = model,
                                requestedTabAction = SessionTabAction.OPEN_MENU.takeIf { menu.value == entry.id },
                                onTabActionHandled = { menu.value = null },
                                onNavigateBack = { navigation.popBackStack() },
                                isActiveEntry = current?.id == entry.id,
                                isCurrentEntry = { navigation.currentBackStackEntry?.id == entry.id },
                                onSessionDeleted = { navigation.leaveDeletedChat(entry, fixture.serverId, model.sessionId) },
                            )
                        }
                    }
                }
            }
            compose.runOnIdle { navigation.navigate(fixture.route("root")) }
            compose.waitForIdle()
            compose.runOnIdle { navigation.navigate(fixture.route("child", "${fixture.serverId}:root")) }
            val childEntry = compose.runOnIdle { navigation.currentBackStackEntry!!.id }
            val confirmationText = context.getString(R.string.session_delete_confirm, "Displayed child")
            fun openConfirmation(checkMotion: Boolean = false) {
                if (desktop) {
                    compose.runOnIdle { menu.value = childEntry }
                } else {
                    compose.onNodeWithContentDescription(context.getString(R.string.more_options)).performClick()
                }
                val item = text(R.string.session_delete).performScrollTo()
                if (checkMotion) {
                    compose.mainClock.autoAdvance = false
                    try {
                        item.performClick()
                        compose.mainClock.advanceTimeBy(96)
                        if (motion.scaleFactor == 0f) {
                            compose.onNodeWithText(confirmationText).assertExists()
                        } else {
                            compose.onNodeWithText(confirmationText).assertDoesNotExist()
                            compose.mainClock.advanceTimeBy(256)
                        }
                    } finally {
                        compose.mainClock.autoAdvance = true
                    }
                } else item.performClick()
                compose.onNodeWithText(confirmationText).assertIsDisplayed()
            }
            openConfirmation(checkMotion = true)
            text(R.string.cancel).performClick()
            compose.onNodeWithText(confirmationText).assertDoesNotExist()
            assertTrue(peer.deletes.isEmpty())
            compose.runOnIdle { assertEquals(childEntry, navigation.currentBackStackEntry?.id) }

            openConfirmation()
            text(R.string.delete).performClick()
            compose.waitUntil(10_000) { peer.deletes.size == 1 }
            text(R.string.delete).assertIsNotEnabled()
            text(R.string.cancel).assertIsNotEnabled()
            if (protocol == ServerProtocol.V1) {
                peer.respond(HttpStatusCode.Conflict)
                val error = context.getString(R.string.worktree_action_failed, context.getString(R.string.session_delete))
                compose.waitUntil(10_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(error).assertIsDisplayed()
                compose.runOnIdle { assertEquals(childEntry, navigation.currentBackStackEntry?.id) }
                assertTrue(fixture.hasSession("child"))
                text(R.string.delete).assertIsEnabled().performClick()
                compose.waitUntil(10_000) { peer.deletes.size == 2 }
            } else if (desktop) {
                compose.runOnIdle { navigation.navigate("covered") }
            }
            if (protocol == ServerProtocol.V1) compose.mainClock.autoAdvance = false
            peer.respond(if (protocol == ServerProtocol.V2) HttpStatusCode.NoContent else HttpStatusCode.OK)
            compose.waitUntil(10_000) { !fixture.hasSession("child") && !fixture.hasRestorableTab("child") }
            if (protocol == ServerProtocol.V1) {
                try {
                    compose.mainClock.advanceTimeBy(160)
                    // The normal NavHost pop is still in flight: no blank child title flashes on exit.
                    compose.onNodeWithText("Displayed child").assertExists()
                    compose.mainClock.advanceTimeBy(750)
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
            if (desktop) {
                compose.onNodeWithText("Another destination").assertIsDisplayed()
                compose.runOnIdle { navigation.popBackStack() }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals("root", navigation.currentBackStackEntry?.arguments?.getString("sessionId"))
            }
            compose.onNodeWithTag("sessionChat").assertIsDisplayed()
            // Desktop draws the title in the workspace tab strip, outside this ChatRoute fixture.
            if (!desktop) compose.onNodeWithText("Displayed root").assertIsDisplayed()
            assertTrue(fixture.hasSession("root"))
            assertTrue(fixture.hasRestorableTab("root"))
            val expectedPath = if (protocol == ServerProtocol.V2) "/proxy/api/session/child" else "/proxy/session/child"
            assertEquals(List(if (protocol == ServerProtocol.V1) 2 else 1) { expectedPath }, peer.deletes.map { it.url.encodedPath })
        } finally {
            compose.mainClock.autoAdvance = true
            peer.responses.cancel()
            compose.runOnIdle { visible.value = false }
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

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

    private class Fixture(private val deletePeer: DeletePeer? = null) {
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
        private val client = deletePeer?.client(json) ?: NetworkModule.provideHttpClient(json).also { client ->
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
                Session(id, directory = "/fixture/项目 %", workspaceId = if (deletePeer == null) "workspace-$id" else null,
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

        fun prepareDeletion() {
            workspace.open(serverId, "root")
            workspace.open(serverId, "child")
            workspace.closeTabs(setOf("$serverId:child"), "$serverId:root")
            connections.updateConnectedServerIds(setOf(serverId))
        }

        fun hasSession(id: String) = events.forServer(serverId).sessions.value.any { it.id == id }

        fun hasRestorableTab(id: String) =
            workspace.tabs.any { it.serverId == serverId && it.sessionId == id } ||
                workspace.state.value.closed.any { it.tab.serverId == serverId && it.tab.sessionId == id }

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

    private class DeletePeer(private val protocol: ServerProtocol) {
        val deletes = CopyOnWriteArrayList<HttpRequestData>()
        val responses = Channel<HttpStatusCode>(Channel.UNLIMITED)

        fun respond(status: HttpStatusCode) = check(responses.trySend(status).isSuccess)

        fun client(json: kotlinx.serialization.json.Json) = HttpClient(object : HttpClientEngineBase("session-delete") {
            override val config = HttpClientEngineConfig()
            override val dispatcher = Dispatchers.IO

            @OptIn(io.ktor.util.InternalAPI::class)
            override suspend fun execute(data: HttpRequestData): HttpResponseData {
                val path = data.url.encodedPath.removePrefix("/proxy")
                val sessionPath = if (protocol == ServerProtocol.V2) "/api/session/" else "/session/"
                val id = path.removePrefix(sessionPath)
                val status: HttpStatusCode
                val body: String
                if (data.method == HttpMethod.Delete) {
                    deletes += data
                    status = responses.receive()
                    body = if (status == HttpStatusCode.OK) "true" else if (status == HttpStatusCode.NoContent) "" else "{}"
                } else if (data.method == HttpMethod.Get && path == "$sessionPath$id" && id in listOf("root", "child", "nested")) {
                    val parent = when (id) { "child" -> "root"; "nested" -> "child"; else -> null }
                    val parentField = parent?.let { """"parentID":"$it",""" }.orEmpty()
                    val directory = "/fixture/项目 %"
                    val fields = """"id":"$id",$parentField"title":"Displayed $id","time":{"created":1,"updated":1}"""
                    body = if (protocol == ServerProtocol.V2) """{"data":{$fields,"location":{"directory":"$directory"}}}"""
                        else """{$fields,"directory":"$directory"}"""
                    status = HttpStatusCode.OK
                } else {
                    // Other reads are not part of deletion. No fixture request leaves this engine.
                    status = HttpStatusCode.NotFound
                    body = "{}"
                }
                return HttpResponseData(status, GMTDate(), headersOf(HttpHeaders.ContentType, "application/json"),
                    HttpProtocolVersion.HTTP_1_1, ByteReadChannel(body), callContext())
            }
        }) {
            install(ContentNegotiation) { json(json) }
        }
    }
}
