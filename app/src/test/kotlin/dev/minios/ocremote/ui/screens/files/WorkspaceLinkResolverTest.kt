package dev.minios.ocremote.ui.screens.files

import android.content.ContextWrapper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import io.ktor.client.HttpClient
import io.ktor.http.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The production resolver and API facade, including protocol discovery, encoding and HTTP routes. */
class WorkspaceLinkResolverTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://folder-fixture.example", "Bearer fixture")
    @After fun cleanup() = ServerProtocolRegistry.clear()

    private fun api(client: HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    private suspend fun versions(block: suspend (Boolean) -> Unit) {
        for (v2 in listOf(false, true)) { ServerProtocolRegistry.clear(); block(v2) }
    }

    private fun protocol(path: String, v2: Boolean): FixtureResponse? = when (path) {
        "/api/info" -> if (v2) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse(status = 404)
        "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
        else -> null
    }

    private fun listing(v2: Boolean, vararg entries: Pair<String, String>): FixtureResponse {
        val array = buildJsonArray {
            entries.forEach { (path, type) -> add(buildJsonObject {
                put("path", path); put("type", type)
                if (!v2) { put("name", path.trimEnd('/').substringAfterLast('/')); put("ignored", false) }
            }) }
        }
        return FixtureResponse(if (v2) """{"data":$array}""" else array.toString())
    }

    @Test fun foldersWithAndWithoutSlashUseOneParentDiscoveryThenContentsNeverRead(): Unit = runBlocking {
        versions { v2 ->
            for (href in listOf("docs.v2", "docs.v2/", "/project/docs.v2", "file:///project/docs.v2/")) {
                val paths = mutableListOf<String>()
                val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: run {
                    assertEquals(if (v2) "/api/fs/list" else "/file", r.url.encodedPath)
                    assertEquals("/project", r.headers["x-opencode-directory"])
                    assertEquals(conn.authHeader, r.headers[HttpHeaders.Authorization])
                    val path = r.url.parameters["path"]!!; paths += path
                    when (path) {
                        "" -> listing(v2, "docs.v2/" to "directory", "LICENSE" to "file")
                        "docs.v2" -> listing(v2, "docs.v2/guide" to "file")
                        else -> error("Unexpected directory $path")
                    }
                } }
                fixtureClient(engine, json).use { client ->
                    val resolver = WorkspaceLinkResolver(api(client), conn, "/project", null)
                    val node = resolver.resolve(parseServerFileLink(href)!!, "/project")
                    assertEquals("directory", node.type)
                    assertEquals("docs.v2", node.path)
                    assertEquals("docs.v2/guide", resolver.list(node.path).single().path)
                    assertEquals(listOf("", "docs.v2"), paths)
                }
            }
        }
    }

    @Test fun extensionlessFileUsesMetadataAndReadRoutePreservesEncodedNameAndAnchors(): Unit = runBlocking {
        versions { v2 ->
            val name = "Отчёт + 100%#L7"
            val href = "docs/%D0%9E%D1%82%D1%87%D1%91%D1%82%20+%20100%25%23L7#L3-L5"
            val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: when (r.url.encodedPath) {
                if (v2) "/api/fs/list" else "/file" -> {
                    assertEquals("docs", r.url.parameters["path"])
                    listing(v2, "docs/$name" to "file")
                }
                else -> {
                    assertEquals("/project/docs", decodeDirectoryHeader(r.headers["x-opencode-directory"]!!))
                    if (v2) assertEquals("/api/fs/read/" + name.encodeURLPathPart(), r.url.encodedPath)
                    else { assertEquals("/file/content", r.url.encodedPath); assertEquals(name, r.url.parameters["path"]) }
                    if (v2) FixtureResponse("fixture text", headers = headersOf(HttpHeaders.ContentType, "text/plain"))
                    else FixtureResponse("""{"type":"text","content":"fixture text"}""")
                }
            } }
            fixtureClient(engine, json).use { client ->
                val api = api(client)
                val link = parseServerFileLink(href)!!
                assertEquals(3, link.line); assertEquals(5, link.endLine)
                val node = WorkspaceLinkResolver(api, conn, "/project", null).resolve(link, "/project")
                assertEquals("file", node.type)
                assertEquals("fixture text", api.readFile(conn, node.path, "/project").content)
            }
        }
    }

    @Test fun missingAndOmittedSymlinkTargetsAreHonest404WithoutReadOrRecursiveSearch(): Unit = runBlocking {
        versions { v2 ->
            val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: run {
                assertEquals(if (v2) "/api/fs/list" else "/file", r.url.encodedPath)
                assertEquals("", r.url.parameters["path"])
                listing(v2, "visible" to "file", "link" to "symlink", "../missing" to "directory")
            } }
            fixtureClient(engine, json).use { client ->
                val resolver = WorkspaceLinkResolver(api(client), conn, "/project", null)
                for (href in listOf("missing", "missing/", "link/")) {
                    try { resolver.resolve(parseServerFileLink(href)!!, "/project"); fail("Missing target accepted") }
                    catch (e: OpenCodeHttpException) { assertEquals(404, e.statusCode) }
                }
            }
        }
    }

    @Test fun rootLinksListRootRatherThanInventAFileOrReadParent(): Unit = runBlocking {
        versions { v2 ->
            for (root in listOf("/", "C:/", "/project")) {
                val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: run {
                    assertEquals(if (v2) "/api/fs/list" else "/file", r.url.encodedPath)
                    assertEquals(root, decodeDirectoryHeader(r.headers["x-opencode-directory"]!!))
                    assertEquals("", r.url.parameters["path"])
                    listing(v2)
                } }
                fixtureClient(engine, json).use { client ->
                    val resolver = WorkspaceLinkResolver(api(client), conn, root, null)
                    val node = resolver.resolve(ServerFileLink(root), root)
                    assertEquals("directory", node.type)
                    assertTrue(resolver.list(node.path).isEmpty())
                }
            }
        }
    }

    @Test fun remoteWorkspaceRetainsControlDirectoryAndWorkspaceOnListAndRead(): Unit = runBlocking {
        val engine = FixtureEngine { r -> protocol(r.url.encodedPath, false) ?: run {
            assertEquals("remote-workspace", r.url.parameters["workspace"])
            assertEquals("/project", r.url.parameters["directory"])
            assertEquals("/project", r.headers["x-opencode-directory"])
            when (r.url.encodedPath) {
                "/file" -> listing(false, "docs/" to "directory", "LICENSE" to "file")
                "/file/content" -> { assertEquals("LICENSE", r.url.parameters["path"]); FixtureResponse("""{"type":"text","content":"ok"}""") }
                else -> error("Unexpected route")
            }
        } }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            val resolver = WorkspaceLinkResolver(api, conn, "/project", "remote-workspace")
            assertEquals("directory", resolver.resolve(ServerFileLink("/project/docs/"), "/project").type)
            val file = resolver.resolve(ServerFileLink("LICENSE"), "/project")
            assertEquals("ok", api.readFile(conn, file.path, "/project", workspaceId = "remote-workspace").content)
            val before = engine.requests.size
            for (href in listOf("../outside", "/project-other/folder", "/outside")) {
                try { resolver.resolve(ServerFileLink(href), "/project"); fail("Escaped remote workspace") }
                catch (_: IllegalArgumentException) { }
            }
            assertEquals(before, engine.requests.size)
        }
    }

    @Test fun explicitExternalDirectoryIsBoundedAndRelativeEscapeIsRejected(): Unit = runBlocking {
        versions { v2 ->
            val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: run {
                val scope = r.headers["x-opencode-directory"]!!
                assertEquals("", r.url.parameters["path"])
                when (scope) {
                    "/project-other" -> listing(v2, "folder/" to "directory")
                    "/project-other/folder" -> listing(v2, "child" to "file")
                    else -> error("Wrong external directory $scope")
                }
            } }
            fixtureClient(engine, json).use { client ->
                val resolver = WorkspaceLinkResolver(api(client), conn, "/project", null)
                val node = resolver.resolve(ServerFileLink("/project-other/folder"), "/project")
                assertEquals("/project-other/folder", node.path)
                assertEquals("/project-other/folder/child", resolver.list(node.path).single().path)
                assertNull(workspaceRelativeDirectory("/project-other", node.path))
                val before = engine.requests.size
                try { resolver.resolve(ServerFileLink("../project-other/folder"), "/project"); fail() }
                catch (_: IllegalArgumentException) { }
                assertEquals(before, engine.requests.size)
            }
        }
    }

    @Test fun metadataFailuresNeverBecomeDirectoryFallbacks(): Unit = runBlocking {
        versions { v2 ->
            for (status in listOf(403, 404, 500)) {
                val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: run {
                    assertEquals(if (v2) "/api/fs/list" else "/file", r.url.encodedPath)
                    FixtureResponse("""{"kind":"FileNotFoundError"}""", status)
                } }
                fixtureClient(engine, json).use { client ->
                    try { WorkspaceLinkResolver(api(client), conn, "/project", null).resolve(ServerFileLink("docs/"), "/project"); fail() }
                    catch (e: OpenCodeHttpException) { assertEquals(status, e.statusCode) }
                }
            }
        }
    }

    @Test fun windowsMetadataUsesNativeSeparatorsAndCaseInsensitiveRootBoundaries(): Unit = runBlocking {
        versions { v2 ->
            val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: run {
                assertEquals(if (v2) "/api/fs/list" else "/file", r.url.encodedPath)
                assertEquals("C:/Project", r.headers["x-opencode-directory"])
                when (r.url.parameters["path"]) {
                    "docs" -> listing(v2, "docs\\folder.v2\\" to "directory")
                    "docs/folder.v2" -> listing(v2, "docs\\folder.v2\\file" to "file")
                    else -> error("Unexpected Windows directory")
                }
            } }
            fixtureClient(engine, json).use { client ->
                val resolver = WorkspaceLinkResolver(api(client), conn, "C:/Project", null)
                val node = resolver.resolve(parseServerFileLink("file:///c:/project/docs/folder.v2/")!!, "C:/Project")
                assertEquals("directory", node.type)
                assertEquals("folder.v2", node.name)
                assertEquals("docs/folder.v2", node.path)
                assertEquals("file", resolver.list(node.path).single().name)
                assertNull(workspaceRelativeDirectory("C:/Project-sibling", "C:/Project"))
                assertNull(workspaceRelativeDirectory("D:/Project", "C:/Project"))
            }
        }
    }

    @Test fun relativePreviewLinksResolveAgainstPreviewParentAndStayWithinSelectedBoundary(): Unit = runBlocking {
        versions { v2 ->
            val engine = FixtureEngine { r -> protocol(r.url.encodedPath, v2) ?: run {
                assertEquals("docs", r.url.parameters["path"])
                listing(v2, "docs/assets/" to "directory")
            } }
            fixtureClient(engine, json).use { client ->
                val resolver = WorkspaceLinkResolver(api(client), conn, "/project", null)
                assertEquals("docs/assets", resolver.resolve(ServerFileLink("./assets/"), "/project/docs").path)
                assertEquals("docs/assets", resolver.resolve(ServerFileLink("../docs/assets"), "/project/docs").path)
            }
        }
    }

    @Test fun samePathOnAnotherServerOrDirectoryNeverReusesMetadata(): Unit = runBlocking {
        ServerProtocolRegistry.clear()
        val other = ServerConnection("https://other-folder-fixture.example", "Bearer other-fixture")
        val engine = FixtureEngine { r -> protocol(r.url.encodedPath, true) ?: run {
            assertEquals("/api/fs/list", r.url.encodedPath)
            assertEquals("", r.url.parameters["path"])
            val first = r.url.host == "folder-fixture.example"
            assertEquals(if (first) conn.authHeader else other.authHeader, r.headers[HttpHeaders.Authorization])
            val originalScope = r.headers["x-opencode-directory"] == "/project"
            listing(true, "same/" to if (first && originalScope) "directory" else "file")
        } }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            val a = WorkspaceLinkResolver(api, conn, "/project", null)
            val b = WorkspaceLinkResolver(api, other, "/project", null)
            val c = WorkspaceLinkResolver(api, conn, "/other-project", null)
            assertEquals("directory", a.resolve(ServerFileLink("same"), "/project").type)
            assertEquals("file", b.resolve(ServerFileLink("same"), "/project").type)
            assertEquals("file", c.resolve(ServerFileLink("same"), "/other-project").type)
            assertEquals("directory", a.resolve(ServerFileLink("same"), "/project").type)
        }
    }

    @Test fun v2OldUnconditionalFolderReadProduces404ButMetadataResolutionFindsDirectory(): Unit = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { r -> protocol(r.url.encodedPath, true) ?: when (r.url.encodedPath) {
            "/api/fs/read/docs.v2" -> FixtureResponse("""{"kind":"FileNotFoundError"}""", 404)
            "/api/fs/list" -> listing(true, "docs.v2/" to "directory")
            else -> error("Unexpected route")
        } }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            try { api.readFile(conn, "/project/docs.v2", "/project"); fail("Directory read should fail") }
            catch (e: OpenCodeHttpException) { assertEquals(404, e.statusCode) }
            val resolver = WorkspaceLinkResolver(api, conn, "/project", null)
            assertEquals("directory", resolver.resolve(ServerFileLink("docs.v2"), "/project").type)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun viewModelRejectsConflatedConfigurationABAAfterParentDiscoveryBeforeAnyContentRequest(): Unit = runBlocking {
        ServerProtocolRegistry.clear()
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = FixtureEngine { r -> protocol(r.url.encodedPath, true) ?: run {
            assertEquals("/api/fs/list", r.url.encodedPath)
            assertEquals("", r.url.parameters["path"])
            entered.complete(Unit); release.await()
            listing(true, "docs/" to "directory")
        } }
        val store = ViewModelStore()
        val scope = CoroutineScope(SupervisorJob() + main)
        fixtureClient(engine, json).use { client ->
            try {
                val settings = SettingsRepository(preferences, json, context)
                val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
                val repository = ServerRepository(preferences, api, json)
                val server = repository.addServer(conn.baseUrl)
                val connections = ServerConnectionStateRepository().apply {
                    updateConfigurations(listOf(server)); updateConnectedServerIds(setOf(server.id))
                }
                val model = WorkspaceFilesViewModel(SavedStateHandle(mapOf("serverUrl" to server.url,
                    "serverId" to server.id, "directory" to "/project", "filePath" to "docs")),
                    api, settings, connections, repository, ServerEventStore(scope), context,
                    fixtureFileTransfers(context, api, connections, scope))
                store.put("files", model)
                suspend fun until(condition: () -> Boolean) = withTimeout(5_000) {
                    while (!condition()) { main.scheduler.runCurrent(); delay(5) }
                }
                until { entered.isCompleted }
                val revision = connections.configurationRevision(server.id)
                // No dispatcher turn between B and A: the boolean collector sees only connected A.
                connections.updateConfigurations(listOf(server.copy(url = "https://other-fixture.example")))
                connections.updateConnectedServerIds(setOf(server.id))
                connections.updateConfigurations(listOf(server))
                connections.updateConnectedServerIds(setOf(server.id))
                assertTrue(connections.configurationRevision(server.id) > revision)
                release.complete(Unit)
                until { !model.uiState.value.isLoading }
                assertNull(model.uiState.value.preview)
                assertTrue(model.uiState.value.entries.isEmpty())
                assertEquals("", model.uiState.value.currentPath)
                assertEquals(1, engine.requests.count { it.url.encodedPath == "/api/fs/list" })
            } finally {
                release.complete(Unit); store.clear(); scope.cancel(); Dispatchers.resetMain()
            }
        }
    }

    private fun decodeDirectoryHeader(value: String) = java.net.URLDecoder.decode(value, "UTF-8")
}
