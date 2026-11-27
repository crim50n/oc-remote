package dev.minios.ocremote.ui.screens.files

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFileNavigationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun externalPreviewBackRestoresProjectBoundaryLinesAndThenDirectory(): Unit = withFixture {
        model.open(model.uiState.value.entries.single { it.name == "README.md" }, 2, 4)
        until { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
        model.openLink("/external/guide.md")
        until { model.uiState.value.preview?.node?.name == "guide.md" && !model.uiState.value.isLoading }
        assertTrue(model.navigateUp())
        until { model.uiState.value.preview?.node?.name == "README.md" && !model.uiState.value.isLoading }
        assertEquals(2, model.uiState.value.preview!!.line)
        assertEquals(4, model.uiState.value.preview!!.endLine)
        assertTrue(model.navigateUp())
        until { !model.uiState.value.isLoading && model.uiState.value.preview == null }
        assertEquals("", model.uiState.value.currentPath)
        assertEquals("README.md", model.uiState.value.entries.single { it.name == "README.md" }.name)
        assertNull(model.uiState.value.error)
        assertFalse(model.navigateUp())
    }

    @Test fun projectSearchAfterExternalFolderReturnsToSearchResultParentAndProjectRoot(): Unit = withFixture {
        model.openLink("/external")
        until { !model.uiState.value.isLoading && model.uiState.value.listedDirectoryPath == "/external" }
        val beforeRejectedBack = engine.requests.size
        assertTrue(model.uiState.value.folderBreadcrumbs.isEmpty())
        assertFalse(model.browseBreadcrumb(""))
        assertFalse(model.canBrowseDirectoryParent())
        assertFalse(model.navigateUp())
        assertEquals(beforeRejectedBack, engine.requests.size)
        model.searchFiles("inside")
        until { !model.uiState.value.isLoading && model.uiState.value.searchQuery == "inside" }
        val result = model.uiState.value.entries.single()
        assertEquals("docs/inside.txt", result.path)
        model.open(result)
        until { !model.uiState.value.isLoading && model.uiState.value.preview?.node?.name == "inside.txt" }
        assertTrue(model.navigateUp())
        until { !model.uiState.value.isLoading && model.uiState.value.preview == null }
        assertEquals("docs", model.uiState.value.currentPath)
        assertEquals("inside.txt", model.uiState.value.entries.single().name)
        assertTrue(model.navigateUp())
        until { !model.uiState.value.isLoading && model.uiState.value.currentPath == "" }
        assertFalse(model.navigateUp())
    }

    @Test fun disconnectedPreviewBackIsNotConsumed(): Unit = withFixture {
        model.openLink("README.md")
        until { !model.uiState.value.isLoading && model.uiState.value.preview != null }
        model.openLink("/external/guide.md")
        until { !model.uiState.value.isLoading && model.uiState.value.preview?.node?.name == "guide.md" }
        connections.updateConnectedServerIds(emptySet())
        assertFalse(model.navigateUp())
        assertEquals("guide.md", model.uiState.value.preview!!.node.name)
        val before = engine.requests.size
        main.scheduler.runCurrent()
        assertFalse(model.navigateUp())
        assertEquals(before, engine.requests.size)
    }

    @Test fun breadcrumbsReturnToAListedAncestorAndDoNotNavigateWhileOffline(): Unit = withFixture {
        assertEquals(listOf(""), model.uiState.value.folderBreadcrumbs.map { it.relativePath })
        model.open(model.uiState.value.entries.single { it.name == "docs" })
        until { !model.uiState.value.isLoading && model.uiState.value.listedDirectoryPath == "docs" }
        assertEquals(listOf("", "docs"), model.uiState.value.folderBreadcrumbs.map { it.relativePath })
        assertFalse(model.browseBreadcrumb("docs"))
        assertFalse(model.browseBreadcrumb("/project"))
        assertFalse(model.browseBreadcrumb("../external"))
        model.searchFiles("inside")
        until { !model.uiState.value.isLoading && model.uiState.value.searchQuery == "inside" }
        assertTrue(model.browseBreadcrumb(""))
        until { !model.uiState.value.isLoading && model.uiState.value.listedDirectoryPath == "" }
        assertEquals("", model.uiState.value.searchQuery)
        model.open(model.uiState.value.entries.single { it.name == "docs" })
        until { !model.uiState.value.isLoading && model.uiState.value.listedDirectoryPath == "docs" }

        connections.updateConnectedServerIds(emptySet())
        main.scheduler.runCurrent()
        val requestCount = engine.requests.size
        assertFalse(model.browseBreadcrumb(""))
        assertEquals("docs", model.uiState.value.currentPath)
        assertEquals(listOf("", "docs"), model.uiState.value.folderBreadcrumbs.map { it.relativePath })
        main.scheduler.runCurrent()
        assertEquals(requestCount, engine.requests.size)
    }

    private fun withFixture(block: suspend Fixture.() -> Unit) = runBlocking {
        ServerProtocolRegistry.clear()
        val fixture = Fixture()
        Dispatchers.setMain(fixture.main)
        try { fixture.start(); fixture.block() }
        finally { fixture.close(); Dispatchers.resetMain(); ServerProtocolRegistry.clear() }
    }

    private inner class Fixture {
        val main = StandardTestDispatcher()
        private val json = Json { ignoreUnknownKeys = true }
        private val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val engine = FixtureEngine { r ->
            val directory = r.headers["x-opencode-directory"]
            when (r.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/fs/list" -> {
                    val nodes = when (directory to r.url.parameters["path"]) {
                        "/project" to "" -> """[{"path":"README.md","type":"file"},{"path":"docs/","type":"directory"}]"""
                        "/project" to "docs" -> """[{"path":"docs/inside.txt","type":"file"}]"""
                        "/" to "" -> """[{"path":"external/","type":"directory"}]"""
                        "/external" to "" -> """[{"path":"guide.md","type":"file"}]"""
                        else -> error("Wrong listing scope $directory ${r.url.parameters}")
                    }
                    FixtureResponse("""{"data":$nodes}""")
                }
                "/api/fs/find" -> {
                    assertEquals("/project", directory)
                    assertEquals("inside", r.url.parameters["query"])
                    FixtureResponse("""{"data":[{"path":"docs/inside.txt","type":"file"}]}""")
                }
                "/api/fs/read/README.md", "/api/fs/read/guide.md", "/api/fs/read/inside.txt" -> {
                    val name = r.url.encodedPath.substringAfterLast('/')
                    assertEquals(when (name) { "guide.md" -> "/external"; "inside.txt" -> "/project/docs"; else -> "/project" }, directory)
                    FixtureResponse("Preview $name", headers = headersOf(HttpHeaders.ContentType, "text/plain"))
                }
                else -> error("Unexpected request ${r.url.encodedPath}")
            }
        }
        private val client = fixtureClient(engine, json)
        private val settings = SettingsRepository(preferences, json, context)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val repository = ServerRepository(preferences, api, json)
        val connections = ServerConnectionStateRepository()
        private val store = ViewModelStore()
        private val scope = CoroutineScope(SupervisorJob() + main)
        lateinit var model: WorkspaceFilesViewModel
        suspend fun start() {
            val server = repository.addServer("https://navigation-fixture.example")
            connections.updateConfigurations(listOf(server)); connections.updateConnectedServerIds(setOf(server.id))
            model = WorkspaceFilesViewModel(SavedStateHandle(mapOf("serverId" to server.id,
                "directory" to "/project")), api, settings, connections, ServerEventStore(scope), context,
                fixtureFileTransfers(context, api, connections, scope), server)
            store.put("files", model)
            until { !model.uiState.value.isLoading && model.uiState.value.entries.isNotEmpty() }
        }
        suspend fun until(condition: () -> Boolean) = withTimeout(5_000) {
            while (!condition()) { main.scheduler.advanceTimeBy(10); main.scheduler.runCurrent(); delay(5) }
        }
        fun close() { store.clear(); scope.cancel(); client.close() }
    }
}
