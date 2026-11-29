package dev.minios.ocremote.files

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.*
import androidx.test.platform.app.InstrumentationRegistry
import com.mikepenz.markdown.m3.Markdown
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.components.rememberInteractiveMarkdownLinks
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.openWorkspaceLink
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesScreen
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesViewModel
import dev.minios.ocremote.ui.screens.server.ServerSettingsCapabilitiesViewModel
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.io.File
import java.util.Locale

/** Native Markdown click -> production navigation callback -> real VM/API -> production Files UI. */
class WorkspaceFolderLinkNavigationTest {
    @get:Rule val compose = createComposeRule()
    @Test fun v1195FolderLinksAndFilePreview() = navigation(false)
    @Test fun v225FolderLinksAndFilePreview() = navigation(true)

    private fun navigation(v2: Boolean) {
        val fixture = Fixture(v2, sameUrlProfiles = true)
        lateinit var nav: NavHostController
        lateinit var chat: NavBackStackEntry
        lateinit var backDispatcher: androidx.activity.OnBackPressedDispatcher
        val root = FolderLinkHttpEndpoint.ROOT
        val encodedRoot = root.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val links = listOf("docs.v2", "docs.v2/", "file://$encodedRoot/docs.v2", "file://$encodedRoot/docs.v2/")
        val clicked = mutableListOf<String>()
        try {
            compose.setContent {
                nav = rememberNavController()
                backDispatcher = checkNotNull(androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current)
                    .onBackPressedDispatcher
                MaterialTheme {
                    // This fixture checks click routing and back stack ownership, not transition timing.
                    NavHost(
                        nav,
                        startDestination = "fixture-home",
                        enterTransition = { EnterTransition.None },
                        exitTransition = { ExitTransition.None },
                    ) {
                        composable("fixture-home") { androidx.compose.material3.Text("Fixture home") }
                        composable(Screen.Chat.routePattern, arguments = Screen.Chat.arguments) { entry ->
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
                        composable(Screen.WorkspaceFiles.routePattern, arguments = Screen.WorkspaceFiles.arguments) { entry ->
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
                nav.navigate(Screen.Chat.createRoute(fixture.server.id, "s"))
            }
            compose.onNodeWithText("Folder 0").assertIsDisplayed()
            val chatId = compose.runOnIdle {
                assertEquals(Screen.Chat.routePattern, chat.destination.route)
                assertEquals(fixture.server.id, chat.arguments?.getString("serverId"))
                assertEquals("s", chat.arguments?.getString("sessionId"))
                chat.id
            }
            links.forEachIndexed { index, href ->
                val link = compose.onNodeWithText("Folder $index").assertIsDisplayed()
                compose.runOnIdle {
                    assertEquals("Folder $index must be opened from the calling chat", chatId, nav.currentBackStackEntry?.id)
                    fixture.latest = null
                }
                link.performClick()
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
                    assertNoViewerPath(root, "$root/docs.v2", "$root/docs.v2/inside.txt")
                    copyAndAssertServerPath(fixture, "$root/docs.v2/inside.txt")
                }
                if (index == 1) {
                    compose.runOnIdle { backDispatcher.onBackPressed() }
                    compose.waitUntil(10_000) {
                        fixture.latest?.uiState?.value?.let { !it.isLoading && it.listedDirectoryPath == "" } == true
                    }
                    compose.onNodeWithText("README.md").assertIsDisplayed()
                    compose.runOnIdle { backDispatcher.onBackPressed() }
                } else {
                    button(fixture, R.string.back).performClick()
                }
                compose.onNodeWithText("Folder $index").assertIsDisplayed()
                compose.runOnIdle { assertEquals(chatId, nav.currentBackStackEntry?.id) }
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

    @Test fun v1ToolbarAndSystemBackNavigateUntilRoot() = browserBack(false)
    @Test fun v2ToolbarAndSystemBackNavigateUntilRoot() = browserBack(true)

    private fun browserBack(v2: Boolean) {
        val fixture = Fixture(v2, nestedFixtures = true)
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
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath.isEmpty() }
            compose.runOnIdle {
                assertEquals("Toolbar Back inside a folder stays in Files", 0, exits)
            }
            compose.onNodeWithContentDescription(back).performClick()
            compose.runOnIdle { assertEquals("Toolbar Back at the root leaves Files", 1, exits) }

            // The callback is observed without removing this fixture's Files page.
            compose.onNodeWithText("docs.v2").performClick()
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath == "docs.v2" }
            compose.onNodeWithText("deeper").performClick()
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath == "docs.v2/deeper" }
            compose.runOnIdle { backDispatcher.onBackPressed() }
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath == "docs.v2" }
            compose.onNodeWithText("inside.txt").assertIsDisplayed()
            compose.runOnIdle { assertEquals("Nested system Back must stay in Files", 1, exits) }
            compose.runOnIdle { backDispatcher.onBackPressed() }
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.currentPath.isEmpty() }
            compose.runOnIdle {
                assertEquals("Navigating to the root must stay in Files", 1, exits)
                backDispatcher.onBackPressed()
                assertEquals("System Back at the root must leave Files", 2, exits)
            }

            compose.onNodeWithText("README.md").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
            compose.onNodeWithText("Open external guide").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "guide.md" && !model.uiState.value.isLoading }
            compose.onNodeWithText("External fixture guide", substring = true).assertIsDisplayed()
            assertNoViewerPath(FolderLinkHttpEndpoint.EXTERNAL, "${FolderLinkHttpEndpoint.EXTERNAL}/guide.md")
            copyAndAssertServerPath(fixture, "${FolderLinkHttpEndpoint.EXTERNAL}/guide.md")
            compose.onNodeWithContentDescription(back).performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
            compose.runOnIdle { assertEquals("Toolbar Back should restore a previous preview", 2, exits) }
            compose.onNodeWithText("Open external guide").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "guide.md" && !model.uiState.value.isLoading }
            browseViewerParent(fixture.context)
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview == null &&
                model.uiState.value.currentPath == FolderLinkHttpEndpoint.EXTERNAL }
            compose.onNodeWithText("guide.md").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "guide.md" && !model.uiState.value.isLoading }
            compose.runOnIdle {
                assertEquals("Parent stays in Files", 2, exits)
                backDispatcher.onBackPressed()
            }
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview == null &&
                model.uiState.value.currentPath == FolderLinkHttpEndpoint.EXTERNAL }
            compose.onNodeWithContentDescription(parent).assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals("System Back from a preview stays in its parent", 2, exits)
                backDispatcher.onBackPressed()
                assertEquals("System Back at an external boundary must leave Files", 3, exits)
            }
            fixture.endpoint.assertHealthy()
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    @Test fun systemBackDismissesProjectSearchBeforeFolderNavigation() {
        val fixture = Fixture(true)
        val connected = mutableStateOf(true)
        var exits = 0
        lateinit var backDispatcher: androidx.activity.OnBackPressedDispatcher
        try {
            lateinit var model: WorkspaceFilesViewModel
            lateinit var caps: ServerSettingsCapabilitiesViewModel
            compose.runOnIdle { model = fixture.model(null); caps = fixture.capabilities(null) }
            compose.setContent {
                backDispatcher = checkNotNull(androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current)
                    .onBackPressedDispatcher
                MaterialTheme {
                    WorkspaceFilesScreen(onNavigateBack = { exits++ }, viewModel = model, capabilitiesViewModel = caps,
                        isServerConnected = connected.value)
                }
            }
            fun openDocs() {
                compose.onNodeWithText("docs.v2").performClick()
                compose.waitUntil(10_000) { model.uiState.value.listedDirectoryPath == "docs.v2" && !model.uiState.value.isLoading }
                compose.onNodeWithText("inside.txt").assertIsDisplayed()
            }
            fun searchProject() {
                button(fixture, R.string.workspace_search_files).performClick()
                compose.onNode(hasSetTextAction()).performTextReplacement("README")
                compose.waitUntil(10_000) {
                    !model.uiState.value.isLoading && model.uiState.value.entries.singleOrNull()?.name == "README.md"
                }
                compose.onNodeWithText("README.md").assertIsDisplayed()
            }
            compose.waitUntil(10_000) { model.uiState.value.listedDirectoryPath == "" && !model.uiState.value.isLoading }
            openDocs()
            searchProject()
            compose.runOnIdle { backDispatcher.onBackPressed() }
            compose.waitUntil(10_000) { model.uiState.value.searchQuery.isEmpty() && !model.uiState.value.isLoading }
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("inside.txt").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, exits); assertEquals("docs.v2", model.uiState.value.currentPath) }

            searchProject()
            compose.onNodeWithText("README.md").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
            compose.runOnIdle { backDispatcher.onBackPressed() }
            compose.waitUntil(10_000) {
                !model.uiState.value.isLoading && model.uiState.value.preview == null && model.uiState.value.listedDirectoryPath == ""
            }
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.runOnIdle { assertEquals(0, exits) }

            openDocs()
            searchProject()
            compose.runOnIdle {
                fixture.connections.updateConnectedServerIds(emptySet())
                connected.value = false
            }
            val requestCount = fixture.endpoint.requests.size
            compose.runOnIdle { backDispatcher.onBackPressed() }
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("inside.txt").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(0, exits)
                assertEquals("docs.v2", model.uiState.value.currentPath)
                assertEquals("", model.uiState.value.searchQuery)
                backDispatcher.onBackPressed()
                assertEquals("Offline parent navigation must not consume Back", 1, exits)
                assertEquals(requestCount, fixture.endpoint.requests.size)
            }
            fixture.endpoint.assertHealthy()
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    @Test fun v1ReadOnlyViewerKeepsEditSlotDisabled() = inlineEditor(false)
    @Test fun v2EditIconOpensEditorInWorkspaceAndBackKeepsDraft() = inlineEditor(true)

    @Test fun productionViewerKeepsSameSlotsForLicenseImageAndApkAndUsesManualSaveContract() {
        val fixture = Fixture(false, viewerFixtures = true)
        val connected = mutableStateOf(true)
        var documentIntent: Intent? = null
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
                ) {
                    documentIntent = contract.createIntent(fixture.context, input)
                }
            }
        }
        try {
            lateinit var model: WorkspaceFilesViewModel
            lateinit var caps: ServerSettingsCapabilitiesViewModel
            compose.runOnIdle { model = fixture.model(null); caps = fixture.capabilities(null) }
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    MaterialTheme {
                        WorkspaceFilesScreen(onNavigateBack = {}, viewModel = model, capabilitiesViewModel = caps,
                            isServerConnected = connected.value)
                    }
                }
            }
            val edit = button(fixture, R.string.workspace_edit_file)
            val external = button(fixture, R.string.workspace_open_in_another_app)
            val download = button(fixture, R.string.workspace_download_file)
            fun open(name: String) {
                compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview == null }
                compose.onNodeWithText(name).performClick()
                compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview?.node?.name == name }
            }
            open("LICENSE")
            val content = compose.onNodeWithText("Folder fixture contents", substring = true).assertIsDisplayed()
            edit.assertIsNotEnabled()
            external.assertIsEnabled()
            val licensePositions = phoneViewerFixedBounds(fixture.context, hasViewOptions = true)
            val contentBounds = content.getUnclippedBoundsInRoot()
            assertTrue(licensePositions.overflow.bottom <= contentBounds.top)
            assertTrue(licensePositions.bottomActions.all { it.top >= contentBounds.bottom })
            browseViewerParent(fixture.context)
            open("image.png")
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("image.png").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("image.png").assertIsDisplayed()
            edit.assertIsNotEnabled()
            external.assertIsEnabled()
            assertEquals(licensePositions, phoneViewerFixedBounds(fixture.context, hasViewOptions = false))
            browseViewerParent(fixture.context)
            open("sample-build.apk")
            compose.onAllNodesWithText("sample-build.apk").assertCountEquals(1)
            compose.onNodeWithText(Formatter.formatShortFileSize(fixture.context, 5_242_880)).assertIsDisplayed()
            compose.onNodeWithText(fixture.context.getString(R.string.workspace_preview_unavailable)).assertIsDisplayed()
            edit.assertIsNotEnabled()
            if (DistributionPolicy.APK_INSTALL) external.assertIsEnabled() else external.assertIsNotEnabled()
            assertEquals(licensePositions, phoneViewerFixedBounds(fixture.context, hasViewOptions = false))
            download.assertIsEnabled().performClick()
            compose.runOnIdle {
                val intent = requireNotNull(documentIntent)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
                assertEquals("application/vnd.android.package-archive", intent.type)
                assertEquals("sample-build.apk", intent.getStringExtra(Intent.EXTRA_TITLE))
                assertNull(model.uiState.value.transfer)
            }
            compose.runOnIdle {
                fixture.connections.updateConnectedServerIds(emptySet())
                connected.value = false
            }
            val root = FolderLinkHttpEndpoint.ROOT
            assertNoViewerPath(root, "$root/sample-build.apk")
            copyAndAssertServerPath(fixture, "$root/sample-build.apk") {
                compose.onNodeWithText(fixture.context.getString(R.string.workspace_parent_directory))
                    .assertIsDisplayed().assertIsNotEnabled()
                    .performTouchInput { click() }
                compose.runOnIdle { assertEquals("sample-build.apk", model.uiState.value.preview?.node?.name) }
            }
            fixture.endpoint.assertHealthy()
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    private fun button(fixture: Fixture, resource: Int) =
        compose.onNodeWithContentDescription(fixture.context.getString(resource))

    private fun browseViewerParent(labels: Context) {
        val parent = labels.getString(R.string.workspace_parent_directory)
        compose.onNodeWithContentDescription(parent).assertDoesNotExist()
        compose.onNodeWithText(parent).assertDoesNotExist()
        compose.onNodeWithContentDescription(labels.getString(R.string.more_options)).performClick()
        compose.onNodeWithText(parent).assertIsDisplayed().assertIsEnabled().performClick()
    }

    private data class PhoneViewerFixedBounds(val back: DpRect, val overflow: DpRect, val bottomActions: List<DpRect>)

    private fun phoneViewerFixedBounds(labels: Context, hasViewOptions: Boolean): PhoneViewerFixedBounds {
        fun action(id: Int) = compose.onNodeWithContentDescription(labels.getString(id))

        action(R.string.workspace_parent_directory).assertDoesNotExist()
        val back = action(R.string.back).assertIsDisplayed().getUnclippedBoundsInRoot()
        val overflow = action(R.string.more_options).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(back.top, overflow.top)
        val eye = action(R.string.workspace_view_mode)
        if (hasViewOptions) {
            val bounds = eye.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot()
            assertEquals(overflow.top, bounds.top)
            val (left, right) = if (back.left < overflow.left) back to overflow else overflow to back
            assertTrue(left.right <= bounds.left && bounds.right <= right.left)
        } else {
            eye.assertDoesNotExist()
        }
        val bottomActions = listOf(
            R.string.workspace_edit_file, R.string.workspace_open_in_another_app, R.string.workspace_download_file,
        ).map { action(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
        return PhoneViewerFixedBounds(back, overflow, bottomActions)
    }

    private fun assertNoViewerPath(vararg paths: String) {
        paths.forEach { path ->
            compose.onNodeWithText(path, substring = true).assertDoesNotExist()
            compose.onNodeWithContentDescription(path, substring = true).assertDoesNotExist()
        }
    }

    private fun copyAndAssertServerPath(
        fixture: Fixture, expected: String, labels: Context = fixture.context,
        beforeCopy: () -> Unit = {},
    ) {
        val clipboard = requireNotNull(fixture.context.getSystemService(ClipboardManager::class.java))
        compose.runOnIdle { clipboard.clearPrimaryClip() }
        val requests = fixture.endpoint.requests.toList()
        compose.onNodeWithContentDescription(labels.getString(R.string.more_options)).performClick()
        val copyLabel = labels.getString(R.string.workspace_copy_path)
        compose.onAllNodesWithText(copyLabel).assertCountEquals(1)
        val copy = compose.onNodeWithText(copyLabel).assertIsDisplayed().assertIsEnabled()
        beforeCopy()
        copy.performClick()
        compose.runOnIdle {
            val result = requireNotNull(clipboard.primaryClip)
            assertEquals(1, result.itemCount)
            assertEquals(expected, result.getItemAt(0).text.toString())
            assertEquals("Copy path should not make an HTTP request", requests, fixture.endpoint.requests.toList())
        }
    }

    @Test fun captureRussianDarkViewerEvidence() {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeNotNull(args.getString("viewerApkBytes"))
        val followup = args.getString("viewerFollowup") == "true"
        val identity = args.getString("viewerIdentity") == "true"
        val fixture = Fixture(followup, screenshotCapture = true, identityCapture = identity)
        val narrow = mutableStateOf(false)
        val locale = Locale.forLanguageTag("ru-RU")
        val refContext = fixture.context.createConfigurationContext(
            Configuration(fixture.context.resources.configuration).apply { setLocale(locale) },
        )
        val evidence = File(fixture.context.cacheDir, "viewer-capture").apply { mkdirs() }
        val geometry = StringBuilder()
        fun action(id: Int) = compose.onNodeWithContentDescription(refContext.getString(id))
        fun label(id: Int) = compose.onNodeWithText(refContext.getString(id))
        fun capture(
            name: String, hasViewOptions: Boolean, compareTo: PhoneViewerFixedBounds? = null, waitForImage: Boolean = false,
        ): PhoneViewerFixedBounds {
            val bounds = phoneViewerFixedBounds(refContext, hasViewOptions)
            if (compareTo != null) assertEquals(compareTo, bounds)
            val eye = if (hasViewOptions) action(R.string.workspace_view_mode).getUnclippedBoundsInRoot() else null
            geometry.appendLine("$name: $bounds, eye=$eye")
            screenshot(name, waitForImage)
            return bounds
        }
        try {
            lateinit var model: WorkspaceFilesViewModel
            lateinit var caps: ServerSettingsCapabilitiesViewModel
            compose.runOnIdle { model = fixture.model(null); caps = fixture.capabilities(null) }
            compose.setContent {
                val host = LocalContext.current
                val config = LocalConfiguration.current
                val deviceDensity = LocalDensity.current
                val registryOwner = checkNotNull(LocalActivityResultRegistryOwner.current)
                val fontScale = if (narrow.value) 1.6f else if (identity) 1.4f else 1f
                val localized = remember(host, config, fontScale) {
                    host.createConfigurationContext(Configuration(config).apply {
                        setLocale(locale)
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
                        this.fontScale = fontScale
                    })
                }
                CompositionLocalProvider(
                    LocalContext provides localized,
                    LocalConfiguration provides localized.resources.configuration,
                    LocalDensity provides Density(deviceDensity.density, fontScale),
                    LocalActivityResultRegistryOwner provides registryOwner,
                ) {
                    OpenCodeTheme(darkTheme = true) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer),
                            contentAlignment = Alignment.TopCenter) {
                            Box(if (narrow.value) Modifier.width(280.dp) else Modifier.fillMaxSize()) {
                                WorkspaceFilesScreen(onNavigateBack = {}, viewModel = model, capabilitiesViewModel = caps)
                            }
                        }
                    }
                }
            }
            fun open(name: String) {
                compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview == null }
                compose.onNodeWithText(name).performClick()
                compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview?.node?.name == name }
            }
            if (identity) {
                val fullPath = FolderLinkHttpEndpoint.CAPTURE_IDENTITY_PARENT
                val apkName = FolderLinkHttpEndpoint.CAPTURE_IDENTITY_APK
                open("LICENSE")
                val textSlots = phoneViewerFixedBounds(refContext, hasViewOptions = true)
                browseViewerParent(refContext)
                open(apkName)
                label(R.string.workspace_preview_unavailable).assertIsDisplayed()
                capture("01-phone-apk-identity", hasViewOptions = false, compareTo = textSlots)
                fun assertTypography() {
                    val title = compose.onAllNodes(hasText(apkName) or hasContentDescription(apkName))
                        .fetchSemanticsNodes().minBy { it.boundsInRoot.top }
                    val titleLayout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    compose.onNode(SemanticsMatcher("file viewer title") { it.id == title.id })
                        .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
                            assertTrue(it(titleLayout))
                        }
                    assertEquals(16f, titleLayout.single().layoutInput.style.fontSize.value)
                    assertTrue(!titleLayout.single().hasVisualOverflow)
                }
                assertTypography()
                assertNoViewerPath(fullPath, "$fullPath/$apkName", "file-viewer-icons-followup")
                compose.runOnIdle { narrow.value = true }
                assertTypography()
                capture("02-narrow-apk-identity", hasViewOptions = false)
                assertNoViewerPath(fullPath, "$fullPath/$apkName", "file-viewer-icons-followup")
                compose.runOnIdle { narrow.value = false }
                copyAndAssertServerPath(fixture, "$fullPath/$apkName", refContext) {
                    label(R.string.workspace_parent_directory).assertIsDisplayed().assertIsEnabled()
                    screenshot("03-copy-path-overflow-ru-dark")
                }
                File(evidence, "geometry.txt").writeText(geometry.toString())
                fixture.endpoint.assertHealthy()
                return
            }
            val positions = if (followup) {
                open("README.md")
                assertTrue(model.uiState.value.capabilities.write)
                val heading = FolderLinkHttpEndpoint.CAPTURE_MARKDOWN_HEADING
                compose.onNodeWithText(heading).assertIsDisplayed()
                compose.onNodeWithText("# $heading", substring = true).assertDoesNotExist()
                action(R.string.workspace_edit_file).assertIsEnabled()
                val markdownPositions = capture("01-markdown-toolbar-ru-dark", hasViewOptions = true)
                action(R.string.workspace_view_mode).performClick()
                label(R.string.workspace_show_source).assertDoesNotExist()
                label(R.string.workspace_show_preview).assertIsOn().assertIsDisplayed()
                screenshot("02-markdown-menu-preview-on-ru-dark")
                label(R.string.workspace_show_preview).performClick()
                compose.onNodeWithText("# $heading", substring = true).assertIsDisplayed()
                action(R.string.workspace_view_mode).performClick()
                label(R.string.workspace_show_preview).assertIsOff().assertIsDisplayed()
                screenshot("03-markdown-menu-preview-off-ru-dark")
                label(R.string.workspace_show_preview).performClick()
                compose.onNodeWithText(heading).assertIsDisplayed()
                markdownPositions
            } else {
                open("LICENSE")
                compose.onNodeWithText("MIT License", substring = true).assertIsDisplayed()
                if (!model.wordWrap.value) {
                    action(R.string.workspace_view_mode).performClick()
                    label(R.string.workspace_word_wrap).performClick()
                    compose.waitUntil(5000) { model.wordWrap.value }
                }
                val licensePositions = capture("01-license-ru-dark", hasViewOptions = true)
                action(R.string.workspace_view_mode).performClick()
                label(R.string.workspace_word_wrap).assertIsOn().assertIsDisplayed()
                screenshot("02-view-mode-menu-ru-dark-wrap-selected")
                label(R.string.workspace_word_wrap).performClick()
                compose.waitUntil(5000) { !model.wordWrap.value }
                label(R.string.workspace_word_wrap).assertDoesNotExist()
                browseViewerParent(refContext)
                open("oc-remote-icon.png")
                compose.waitUntil(5000) {
                    compose.onAllNodesWithContentDescription("oc-remote-icon.png").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithContentDescription("oc-remote-icon.png").assertIsDisplayed()
                capture("03-image-ru-dark", hasViewOptions = false, compareTo = licensePositions, waitForImage = true)
                licensePositions
            }
            browseViewerParent(refContext)
            var subdirectory = ""
            FolderLinkHttpEndpoint.CAPTURE_RELATIVE_APK_DIRECTORY.split('/').forEach { folder ->
                compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.preview == null }
                compose.onNodeWithText(folder).performClick()
                subdirectory = listOf(subdirectory, folder).filter(String::isNotEmpty).joinToString("/")
                compose.waitUntil(10_000) {
                    !model.uiState.value.isLoading && model.uiState.value.currentPath == subdirectory
                }
            }
            open(FolderLinkHttpEndpoint.CAPTURE_APK_NAME)
            label(R.string.workspace_preview_unavailable).assertIsDisplayed()
            action(R.string.workspace_edit_file).assertIsNotEnabled()
            capture("04-apk-unsupported-ru-dark", hasViewOptions = false, compareTo = positions)
            if (followup) {
                action(R.string.more_options).performClick()
                for (resource in listOf(R.string.workspace_parent_directory, R.string.downloads_title,
                    R.string.usage_refresh, R.string.workspace_edit_external)) {
                    label(resource).assertIsDisplayed().assertIsEnabled()
                }
                screenshot("05-apk-writable-overflow-ru-dark")
            } else {
                compose.runOnIdle { narrow.value = true }
                capture("05-apk-narrow-280dp-font160-ru-dark", hasViewOptions = false)
            }
            File(evidence, "geometry.txt").writeText(geometry.toString())
            fixture.endpoint.assertHealthy()
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    private fun screenshot(name: String, waitForImage: Boolean = false) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun takeFrame(): Boolean {
            val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                // Image semantics can be laid out before Coil decoding draws any pixels. Require
                // the icon's bright region inside the preview body, not merely the labeled node.
                if (waitForImage && (image.height * 2 / 5 until image.height * 3 / 4 step 8).none { y ->
                        (image.width / 5 until image.width * 4 / 5 step 8).any { x ->
                            android.graphics.Color.red(image.getPixel(x, y)) >= 150
                        }
                    }) return false
                File(instrumentation.targetContext.cacheDir, "viewer-capture/$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                return true
            } finally { image.recycle() }
        }
        if (waitForImage) compose.waitUntil(10_000) { takeFrame() } else check(takeFrame())
    }

    private fun inlineEditor(v2: Boolean) {
        val fixture = Fixture(v2)
        var exits = 0
        lateinit var backDispatcher: androidx.activity.OnBackPressedDispatcher
        try {
            lateinit var model: WorkspaceFilesViewModel
            lateinit var caps: ServerSettingsCapabilitiesViewModel
            compose.runOnIdle { model = fixture.model(null); caps = fixture.capabilities(null) }
            compose.setContent { MaterialTheme {
                backDispatcher = checkNotNull(androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current)
                    .onBackPressedDispatcher
                val binding = fixture.binding()
                WorkspaceFilesScreen(onNavigateBack = { exits++ }, viewModel = model, capabilitiesViewModel = caps,
                    isServerConnected = binding.connected, isServerConnecting = binding.connecting)
            } }
            compose.waitUntil(10_000) { !model.uiState.value.isLoading && model.uiState.value.entries.any { it.name == "README.md" } }
            compose.onNodeWithText("README.md").performClick()
            compose.waitUntil(10_000) { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
            val edit = compose.onNodeWithContentDescription(fixture.context.getString(R.string.workspace_edit_file))
            if (!v2) {
                edit.assertIsDisplayed().assertIsNotEnabled()
                compose.onNodeWithTag("workspaceEditorPage").assertDoesNotExist()
                fixture.endpoint.assertHealthy()
                return
            }
            edit.assertIsEnabled().performClick()
            compose.onNodeWithTag("workspaceEditorPage").assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText("Open external guide").assertDoesNotExist()
            val draft = "# Unsaved server draft\nExact second line"
            compose.onNodeWithTag("workspaceEditorText").performTextReplacement(draft)
            compose.runOnIdle { backDispatcher.onBackPressed() }
            compose.onNodeWithTag("workspaceEditorPage").assertDoesNotExist()
            compose.onNodeWithText("Open external guide").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, exits); assertEquals("README.md", model.uiState.value.preview?.node?.name) }
            edit.performClick()
            compose.onNodeWithTag("workspaceEditorText").assertTextEquals(draft)
            fixture.endpoint.assertHealthy()
        } finally {
            compose.runOnIdle { fixture.stores.forEach(ViewModelStore::clear) }
            fixture.close()
        }
    }

    private class Fixture(
        v2: Boolean, sameUrlProfiles: Boolean = false, viewerFixtures: Boolean = false,
        private val screenshotCapture: Boolean = false,
        private val identityCapture: Boolean = false,
        nestedFixtures: Boolean = false,
    ) : AutoCloseable {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = FolderLinkHttpEndpoint(v2, viewerFixtures, screenshotCapture, identityCapture, nestedFixtures)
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
        data class Binding(val server: ServerConfig?, val connected: Boolean, val connecting: Boolean)
        fun binding(entry: NavBackStackEntry? = null): Binding {
            val serverId = state(entry).get<String>("serverId")
            val profile = servers.singleOrNull { it.id == serverId }
            return Binding(profile, profile != null && profile.id in connections.connectedServerIds.value,
                profile != null && profile.id in connections.connectingServerIds.value)
        }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val events = ServerEventStore(scope)
        val stores = mutableSetOf<ViewModelStore>()
        @Volatile var latest: WorkspaceFilesViewModel? = null
        fun model(entry: NavBackStackEntry?, link: String = ""): WorkspaceFilesViewModel {
            val store = entry?.viewModelStore ?: ViewModelStore()
            stores += store
            val handle = state(entry, link)
            assertEquals(server.id, handle.get<String>("serverId"))
            entry?.arguments?.let { args ->
                assertTrue(listOf("serverUrl", "username", "password", "serverName").none(args::containsKey))
            }
            assertTrue(server.id in connections.connectedServerIdsFor(ServerConnection.from(server.url, server.username, server.password)).value)
            val model = WorkspaceFilesViewModel(handle, api, settings, connections, events, context,
                fixtureFileTransfers(context, api, connections, scope), requireNotNull(binding(entry).server))
            store.put("folder-files", model); latest = model
            return model
        }
        fun capabilities(entry: NavBackStackEntry?): ServerSettingsCapabilitiesViewModel =
            ServerSettingsCapabilitiesViewModel(requireNotNull(binding(entry).server), api, connections, settings).also {
                val store = entry?.viewModelStore ?: ViewModelStore().also(stores::add)
                store.put("folder-capabilities", it)
            }
        private fun state(entry: NavBackStackEntry?, link: String = "") = SavedStateHandle(
            entry?.arguments?.let { args -> listOf("directory", "filePath", "serverId", "workspaceId")
                .associateWith { args.getString(it) } } ?: mapOf(
                "serverId" to server.id,
                "directory" to when {
                    identityCapture -> FolderLinkHttpEndpoint.CAPTURE_IDENTITY_PARENT
                    screenshotCapture -> FolderLinkHttpEndpoint.CAPTURE_ROOT
                    else -> FolderLinkHttpEndpoint.ROOT
                },
                "filePath" to link,
            ),
        )
        override fun close() { scope.cancel(); client.close(); endpoint.close() }
    }
}
