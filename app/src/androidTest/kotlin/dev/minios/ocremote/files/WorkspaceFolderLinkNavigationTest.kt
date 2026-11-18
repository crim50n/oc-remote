package dev.minios.ocremote.files

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import androidx.test.platform.app.InstrumentationRegistry
import com.mikepenz.markdown.m3.Markdown
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.components.rememberInteractiveMarkdownLinks
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.openWorkspaceLink
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesScreen
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesViewModel
import dev.minios.ocremote.ui.screens.files.workspaceFileServerBinding
import dev.minios.ocremote.ui.screens.server.ServerSettingsCapabilitiesViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Native Markdown click -> production navigation callback -> real VM/API -> production Files UI. */
class WorkspaceFolderLinkNavigationTest {
    @get:Rule val compose = createComposeRule()
    @Test fun v1195FolderLinksAndFilePreview() = navigation(false)
    @Test fun v225FolderLinksAndFilePreview() = navigation(true)

    private fun navigation(v2: Boolean) {
        val fixture = Fixture(v2, sameUrlProfiles = true)
        lateinit var nav: NavHostController
        lateinit var chat: NavBackStackEntry
        val root = FolderLinkHttpEndpoint.ROOT
        val encodedRoot = root.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val links = listOf("docs.v2", "docs.v2/", "file://$encodedRoot/docs.v2", "file://$encodedRoot/docs.v2/")
        val clicked = mutableListOf<String>()
        try {
            compose.setContent {
                nav = rememberNavController()
                MaterialTheme {
                    NavHost(nav, startDestination = "fixture-home") {
                        composable("fixture-home") { androidx.compose.material3.Text("Fixture home") }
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
                            SideEffect { chat = entry }
                            CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                                override fun openUri(uri: String) { clicked += uri; nav.openWorkspaceLink(entry, root, uri, null) }
                            }) {
                                Column { links.forEachIndexed { index, href ->
                                    Markdown("[Folder $index]($href)", modifier = Modifier.padding(vertical = 20.dp),
                                        annotator = rememberInteractiveMarkdownLinks())
                                } }
                            }
                        }
                        composable(Screen.WorkspaceFiles.routePattern, arguments = listOf(
                            navArgument("serverUrl") { type = NavType.StringType },
                            navArgument("username") { type = NavType.StringType },
                            navArgument("password") { type = NavType.StringType },
                            navArgument("directory") { type = NavType.StringType },
                            navArgument("filePath") { type = NavType.StringType; defaultValue = "" },
                            navArgument("serverId") { type = NavType.StringType; defaultValue = "" },
                            navArgument("workspaceId") { type = NavType.StringType; defaultValue = "" },
                        )) { entry ->
                            val model = remember(entry) { fixture.model(entry) }
                            val caps = remember(entry) { fixture.capabilities(entry) }
                            val binding = fixture.binding(entry)
                            WorkspaceFilesScreen(onNavigateBack = { nav.popBackStack() }, viewModel = model, capabilitiesViewModel = caps,
                                isServerConnected = binding.connected, isServerConnecting = binding.connecting,
                                onConnectServer = { binding.server?.let { fixture.connectTargets += it } })
                        }
                    }
                }
            }
            compose.runOnIdle {
                nav.navigate(Screen.Chat.createRoute(fixture.server.url, fixture.server.username, fixture.server.password.orEmpty(), "Fixture", fixture.server.id, "s"))
            }
            links.forEachIndexed { index, href ->
                compose.waitUntil(5_000) { nav.currentBackStackEntry?.let {
                    it.destination.route == Screen.Chat.routePattern && it.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
                } == true }
                compose.runOnIdle { fixture.latest = null }
                compose.onNodeWithText("Folder $index").performClick()
                compose.runOnIdle { assertEquals(index + 1, clicked.size); assertEquals("Markdown href", href, clicked.last()) }
                try {
                    compose.waitUntil(10_000) { fixture.latest?.uiState?.value?.let { !it.isLoading && it.currentPath == "docs.v2" && it.entries.size == 1 } == true }
                } catch (e: Throwable) {
                    fixture.endpoint.assertHealthy()
                    throw AssertionError("Link $href state=${fixture.latest?.uiState?.value}; requests=${fixture.endpoint.requests}", e)
                }
                compose.onNodeWithText("inside.txt").assertIsDisplayed()
                compose.onNodeWithText(fixture.context.getString(R.string.chat_server_disconnected)).assertDoesNotExist()
                compose.runOnIdle {
                    assertEquals(href, nav.currentBackStackEntry!!.arguments!!.getString("filePath"))
                    assertEquals(root, nav.currentBackStackEntry!!.arguments!!.getString("directory"))
                    assertEquals(fixture.server.id, nav.currentBackStackEntry!!.arguments!!.getString("serverId"))
                    val filesId = nav.currentBackStackEntry!!.id
                    // The callback from the covered chat is stale and cannot redirect Files.
                    nav.openWorkspaceLink(chat, "/other", "other", null)
                    assertEquals(filesId, nav.currentBackStackEntry!!.id)
                }
                if (index == 0) {
                    compose.onNodeWithText("inside.txt").performClick()
                    compose.waitUntil(10_000) { fixture.latest?.uiState?.value?.preview?.content?.content == "Folder fixture contents" }
                    compose.onNodeWithText("Folder fixture contents", substring = true).assertIsDisplayed()
                }
                val back = fixture.context.getString(R.string.back)
                compose.onNodeWithContentDescription(back).performClick()
                compose.onNodeWithText("Folder $index").assertIsDisplayed()
            }
            fixture.endpoint.assertHealthy()
            assertTrue(fixture.connectTargets.isEmpty())
            assertTrue(fixture.endpoint.requests.none { it.uri.path.contains("read/docs") || it.query["path"]?.trimEnd('/') == "docs.v2" && it.uri.path == "/file/content" })
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    @Test fun configurationABAAndMissingLinkRetryNeverReadAFolder(): Unit = runBlocking {
        val fixture = Fixture(true)
        try {
            val model = withContext(Dispatchers.Main.immediate) { fixture.model(null, "missing") }
            withTimeout(10_000) { model.uiState.first { !it.isLoading && it.error != null } }
            assertNull(model.uiState.value.preview)
            withContext(Dispatchers.Main.immediate) { model.retry() }
            withTimeout(10_000) { model.uiState.first { !it.isLoading && it.error != null } }
            assertTrue(fixture.endpoint.requests.none { it.uri.path.startsWith("/api/fs/read/") })
            fixture.endpoint.holdDiscovery = true
            withContext(Dispatchers.Main.immediate) { model.openLink("docs.v2") }
            assertTrue(fixture.endpoint.discoveryStarted.await(5, TimeUnit.SECONDS))
            withContext(Dispatchers.Main.immediate) {
                val b = fixture.server.copy(url = "http://127.0.0.1:1")
                fixture.connections.updateConfigurations(listOf(b))
                fixture.connections.updateConnectedServerIds(setOf(b.id))
                fixture.connections.updateConfigurations(listOf(fixture.server))
                fixture.connections.updateConnectedServerIds(setOf(fixture.server.id))
            }
            fixture.endpoint.releaseDiscovery.countDown()
            withTimeout(10_000) { model.uiState.first { !it.isLoading && (it.error != null || it.currentPath == "docs.v2") } }
            assertTrue(fixture.endpoint.requests.none { it.uri.path.startsWith("/api/fs/read/") })
            assertNull(model.uiState.value.preview)
            fixture.endpoint.assertHealthy()
        } finally {
            withContext(Dispatchers.Main.immediate) { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    @Test fun v1BrowserBackExitsAndParentNavigatesFolders() = browserBack(false)
    @Test fun v2BrowserBackExitsAndParentNavigatesFolders() = browserBack(true)

    private fun browserBack(v2: Boolean) {
        val fixture = Fixture(v2)
        var exits = 0
        lateinit var backDispatcher: androidx.activity.OnBackPressedDispatcher
        try {
            lateinit var model: WorkspaceFilesViewModel
            lateinit var caps: ServerSettingsCapabilitiesViewModel
            compose.runOnIdle {
                model = fixture.model(null)
                caps = fixture.capabilities(null)
            }
            compose.setContent {
                backDispatcher = checkNotNull(androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current)
                    .onBackPressedDispatcher
                val binding = fixture.binding()
                MaterialTheme {
                    WorkspaceFilesScreen(onNavigateBack = { exits++ }, viewModel = model, capabilitiesViewModel = caps,
                        isServerConnected = binding.connected, isServerConnecting = binding.connecting,
                        onConnectServer = { binding.server?.let { fixture.connectTargets += it } })
                }
            }
            val back = fixture.context.getString(R.string.back)
            val parent = fixture.context.getString(R.string.workspace_parent_directory)
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.entries.any { it.name == "README.md" } }
            compose.onNodeWithText("docs.v2").performClick()
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath == "docs.v2" }
            compose.onNodeWithContentDescription(parent).performClick()
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath.isEmpty() }
            compose.onNodeWithText("README.md").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, exits) }

            compose.onNodeWithText("docs.v2").performClick()
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath == "docs.v2" }
            compose.onNodeWithContentDescription(back).performClick()
            compose.runOnIdle {
                assertEquals("Toolbar Back must leave Files even inside a folder", 1, exits)
                assertEquals("docs.v2", model.uiState.value.currentPath)
                assertNull(model.uiState.value.preview)
            }

            // The callback is observed without removing this fixture's Files page.
            compose.onNodeWithContentDescription(parent).performClick()
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath.isEmpty() }
            compose.onNodeWithText("README.md").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
            compose.onNodeWithText("Open external guide").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "guide.md" && !model.uiState.value.isLoading }
            compose.onNodeWithText("External fixture guide", substring = true).assertIsDisplayed()
            compose.onNodeWithContentDescription(parent).performClick()
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview == null &&
                model.uiState.value.currentPath == FolderLinkHttpEndpoint.EXTERNAL }
            compose.onNodeWithText("guide.md").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "guide.md" && !model.uiState.value.isLoading }
            compose.runOnIdle {
                assertEquals("Parent stays in Files", 1, exits)
                backDispatcher.onBackPressed()
            }
            compose.runOnIdle {
                assertEquals("Android Back must leave Files rather than traverse previews", 2, exits)
                assertEquals("guide.md", model.uiState.value.preview?.node?.name)
            }
            fixture.endpoint.assertHealthy()
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    @Test fun v1ReadOnlyWorkspaceDoesNotExposeUnsupportedEditor() = inlineEditor(false)
    @Test fun v2MenuOpensEditorInWorkspaceAndBackKeepsDraft() = inlineEditor(true)

    private fun inlineEditor(v2: Boolean) {
        val fixture = Fixture(v2)
        var exits = 0
        try {
            lateinit var model: WorkspaceFilesViewModel
            lateinit var caps: ServerSettingsCapabilitiesViewModel
            compose.runOnIdle { model = fixture.model(null); caps = fixture.capabilities(null) }
            compose.setContent { MaterialTheme {
                val binding = fixture.binding()
                WorkspaceFilesScreen(onNavigateBack = { exits++ }, viewModel = model, capabilitiesViewModel = caps,
                    isServerConnected = binding.connected, isServerConnecting = binding.connecting)
            } }
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.entries.any { it.name == "README.md" } }
            compose.onNodeWithText("README.md").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
            compose.onNodeWithContentDescription(fixture.context.getString(R.string.more_options)).performClick()
            if (!v2) {
                compose.onNodeWithText(fixture.context.getString(R.string.workspace_edit_file)).assertDoesNotExist()
                compose.onNodeWithTag("workspaceEditorPage").assertDoesNotExist()
                fixture.endpoint.assertHealthy()
                return
            }
            compose.onNodeWithText(fixture.context.getString(R.string.workspace_edit_file)).performClick()
            compose.onNodeWithTag("workspaceEditorPage").assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("Open external guide").assertDoesNotExist()
            val draft = "# Unsaved server draft\nExact second line"
            compose.onNodeWithTag("workspaceEditorText").performTextReplacement(draft)
            compose.onNodeWithContentDescription(fixture.context.getString(R.string.back)).performClick()
            compose.onNodeWithTag("workspaceEditorPage").assertDoesNotExist()
            compose.onNodeWithText("Open external guide").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, exits); assertEquals("README.md", model.uiState.value.preview?.node?.name) }
            compose.onNodeWithContentDescription(fixture.context.getString(R.string.more_options)).performClick()
            compose.onNodeWithText(fixture.context.getString(R.string.workspace_edit_file)).performClick()
            compose.onNodeWithTag("workspaceEditorText").assertTextEquals(draft)
            fixture.endpoint.assertHealthy()
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    private class Fixture(v2: Boolean, sameUrlProfiles: Boolean = false) : AutoCloseable {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = FolderLinkHttpEndpoint(v2)
        private val json = NetworkModule.provideJson()
        private val client = NetworkModule.provideHttpClient(json)
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        private val settings = SettingsRepository(preferences, json, context)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val repository = ServerRepository(preferences, api, json)
        val server: ServerConfig = runBlocking { repository.addServer(endpoint.url,
            username = if (sameUrlProfiles) "fixture-b" else "opencode", password = "fixture-b-password".takeIf { sameUrlProfiles }) }
        val servers = if (sameUrlProfiles) listOf(server.copy(id = "other-owner", username = "fixture-a", password = "fixture-a-password"), server) else listOf(server)
        val connectTargets = mutableListOf<ServerConfig>()
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(servers); updateConnectedServerIds(setOf(server.id))
        }
        init { endpoint.expectedAuthorization = ServerConnection.from(server.url, server.username, server.password).authHeader }
        fun binding(entry: NavBackStackEntry? = null): dev.minios.ocremote.ui.screens.files.WorkspaceFileServerBinding {
            val args = state(entry)
            return workspaceFileServerBinding(servers, args.get<String>("serverId").orEmpty(),
                ServerConnection.from(args.get<String>("serverUrl").orEmpty(), args.get<String>("username").orEmpty().ifBlank { "opencode" },
                    args.get<String>("password")?.ifEmpty { null }), connections.connectedServerIds.value, connections.connectingServerIds.value)
        }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val events = ServerEventStore(scope)
        val stores = mutableSetOf<ViewModelStore>()
        var latest: WorkspaceFilesViewModel? = null
        fun model(entry: NavBackStackEntry?, link: String = ""): WorkspaceFilesViewModel {
            val store = entry?.viewModelStore ?: ViewModelStore()
            stores += store
            val handle = state(entry, link)
            assertEquals(server.id, handle.get<String>("serverId"))
            assertEquals(server.url, handle.get<String>("serverUrl"))
            assertEquals(server.password.orEmpty(), handle.get<String>("password").orEmpty())
            assertTrue(server.id in connections.connectedServerIdsFor(ServerConnection.from(server.url, server.username, server.password)).value)
            val model = WorkspaceFilesViewModel(handle, api, settings, connections, repository, events, context,
                fixtureFileTransfers(context, api, connections, scope))
            store.put("folder-files", model); latest = model
            return model
        }
        fun capabilities(entry: NavBackStackEntry?): ServerSettingsCapabilitiesViewModel =
            ServerSettingsCapabilitiesViewModel(state(entry), api, connections, settings).also {
                val store = entry?.viewModelStore ?: ViewModelStore().also(stores::add)
                store.put("folder-capabilities", it)
            }
        private fun state(entry: NavBackStackEntry?, link: String = "") = SavedStateHandle(
            entry?.arguments?.let { args -> listOf("serverUrl", "username", "password", "directory", "filePath", "serverId", "workspaceId")
                .associateWith { args.getString(it) } } ?: mapOf(
                "serverUrl" to server.url, "serverId" to server.id, "directory" to FolderLinkHttpEndpoint.ROOT, "filePath" to link,
                "username" to server.username, "password" to server.password.orEmpty(),
            ),
        )
        override fun close() { scope.cancel(); client.close(); endpoint.close() }
    }
}
