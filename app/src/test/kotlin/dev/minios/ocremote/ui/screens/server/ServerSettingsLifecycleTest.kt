package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ClientMcpBridge
import dev.minios.ocremote.data.repository.ClientMcpState
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ServerSettingsLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val a = ServerConfig("server", "https://settings-lifecycle.example")
    private val b = a.copy(password = "changed")
    private val conn = ServerConnection.from(a.url, a.username, a.password)
    private val permission = """{"id":"psv_1","projectID":"p","action":"bash","resource":"git status*","time":{"created":1,"updated":2}}"""

    private inner class Fixture(val api: OpenCodeApi, val connections: ServerConnectionStateRepository, val engine: FixtureEngine,
        val settings: SettingsRepository,
    ) {
        val store = ViewModelStore()
        val jobs = mutableListOf<Job>()
        suspend fun <T : ViewModel> vm(key: String, create: () -> T): T = withContext(Dispatchers.Main) {
            create().also { store.put(key, it); jobs += it.viewModelScope.coroutineContext[Job]!! }
        }
        suspend fun aba(configuration: Boolean) = withContext(Dispatchers.Main) {
            if (configuration) {
                connections.updateConfigurations(listOf(b))
                connections.updateConfigurations(listOf(a))
            } else connections.updateConnectedServerIds(emptySet())
            connections.updateConnectedServerIds(setOf(a.id))
        }
    }

    @Test fun scopedMcpUsesSelectedServerAndDirectoryFromFirstReadThroughMutation() = runBlocking {
        val directory = "/projects/worktree A"
        val selected = a.copy(localConnectionRevision = "selected")
        val other = ServerConfig("other", "https://other-mcp.example", localConnectionRevision = "other")
        val bridge = object : ClientMcpBridge {
            override val state = MutableStateFlow(mapOf(a.id to ClientMcpState(
                enabled = true, name = "android-bridge", directory = "/other-project",
            )))
            override fun enable(serverId: String, directory: String?) = error("Must not relocate the Android bridge")
            override fun disable(serverId: String) = error("Must not disconnect the Android bridge")
        }
        fixture({ request ->
            assertEquals("settings-lifecycle.example", request.url.host)
            assertEquals(directory, request.headers["x-opencode-directory"])
            assertEquals(listOf(directory), request.url.parameters.getAll("location[directory]"))
            when (request.url.encodedPath) {
                "/api/mcp" -> FixtureResponse("""{"data":[{"name":"docs","status":{"status":"connected"}}]}""")
                "/api/experimental/mcp/docs/disconnect" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    FixtureResponse("", 204)
                }
                else -> error("Unexpected MCP endpoint: ${request.url.encodedPath}")
            }
        }) {
            withContext(Dispatchers.Main) {
                connections.updateConfigurations(listOf(other, selected))
                connections.updateConnectedServerIds(setOf(other.id, selected.id))
            }
            val session = Session("child", directory = directory, time = Session.Time(created = 1, updated = 1))
            val reducer = EventReducer().apply { upsertSession(selected.id, session) }
            val viewModel = vm("scoped-mcp") {
                ServerMcpViewModel(selected, api, connections, json, bridge, settings,
                    sessionScope = ChatMcpScope(session.id, directory, 0, reducer))
            }
            withTimeout(5000) { viewModel.uiState.first { it.statusLoaded } }
            withContext(Dispatchers.Main) {
                viewModel.setDirectory("/wrong-directory")
                assertEquals(directory, viewModel.uiState.value.directory)
                viewModel.enableClientBridge()
                viewModel.disconnect("android-bridge")
                viewModel.disconnect("docs")
            }
            withTimeout(5000) { viewModel.uiState.first { it.loadingName == null } }
            assertEquals(listOf("/api/mcp", "/api/experimental/mcp/docs/disconnect", "/api/mcp"),
                engine.requests.map { it.url.encodedPath }.filter { it != "/api/info" })

            withContext(Dispatchers.Main) {
                // Even a same-ID, same-URL replacement must not inherit the open visit's operations.
                connections.updateConfigurations(listOf(other, selected.copy(localConnectionRevision = "replaced")))
                viewModel.disconnect("docs")
                viewModel.refresh()
                assertNull(viewModel.uiState.value.loadingName)
            }
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun changedOrRemovedChatScopeBlocksReadsAndMutationsEvenIfTheSessionMovesBack() = runBlocking {
        val session = Session("child", directory = "/original", time = Session.Time(created = 1, updated = 1))
        val changes = listOf<(EventReducer) -> Unit>(
            { reducer ->
                reducer.upsertSession(a.id, session.copy(directory = "/moved"))
                reducer.upsertSession(a.id, session)
            },
            { reducer -> reducer.upsertSession(a.id, session.copy(workspaceId = "routed-workspace")) },
            { reducer -> reducer.processEvent(SseEvent.SessionDeleted(session), a.id) },
        )
        val bridge = object : ClientMcpBridge {
            override val state = MutableStateFlow<Map<String, ClientMcpState>>(emptyMap())
            override fun enable(serverId: String, directory: String?) = error("Unexpected bridge enable")
            override fun disable(serverId: String) = error("Unexpected bridge disable")
        }
        for (change in changes) fixture({ request ->
            assertEquals("/api/mcp", request.url.encodedPath)
            FixtureResponse("""{"data":[{"name":"docs","status":{"status":"connected"}}]}""")
        }) {
            val reducer = EventReducer().apply { upsertSession(a.id, session) }
            val viewModel = vm("scoped-mcp") {
                ServerMcpViewModel(a, api, connections, json, bridge, settings,
                    sessionScope = ChatMcpScope(session.id, session.directory, 0, reducer))
            }
            withTimeout(5000) { viewModel.uiState.first { it.statusLoaded } }
            withContext(Dispatchers.Main) {
                change(reducer)
                viewModel.refresh()
                viewModel.loadResources()
                viewModel.disconnect("docs")
                viewModel.authenticate("docs")
                assertNull(viewModel.uiState.value.loadingName)
                assertFalse(viewModel.uiState.value.resourcesVisible)
                assertFalse(viewModel.oauth.state.value.visible)
            }
            withTimeout(5000) { viewModel.scopeInvalidated.first { it } }
            assertEquals(listOf("/api/mcp"), engine.requests.map { it.url.encodedPath }.filter { it != "/api/info" })
        }
    }

    private suspend fun fixture(handler: suspend (HttpRequestData) -> FixtureResponse, additional: Boolean = true,
        block: suspend Fixture.() -> Unit) {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val data = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""") else handler(request)
        }
        val client = fixtureClient(engine, json)
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(a)); updateConnectedServerIds(setOf(a.id))
        }
        val settings = SettingsRepository(data, json, context)
        settings.setAdditionalApiFeatures(additional)
        val f = Fixture(OpenCodeApi(client, json, settings, MessageImageCache(context)), connections, engine, settings)
        try { f.block() }
        finally {
            try {
                withContext(NonCancellable + Dispatchers.Main) { f.store.clear() }
                withContext(NonCancellable) { withTimeout(5000) { f.jobs.forEach { it.join() } } }
            } finally {
                client.close()
                ServerProtocolRegistry.clear()
                Dispatchers.resetMain()
                main.close()
            }
        }
    }

    @Test fun defaultOffMcpAndAdminConstructorsAreQuietAndOffKeepsOpenedEditorResourcesAndBridgeAlive() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var enables = 0
        var disables = 0
        val bridge = object : dev.minios.ocremote.data.repository.ClientMcpBridge {
            override val state = MutableStateFlow<Map<String, dev.minios.ocremote.data.repository.ClientMcpState>>(emptyMap())
            override fun enable(serverId: String, directory: String?) {
                enables++
                state.value = mapOf(serverId to dev.minios.ocremote.data.repository.ClientMcpState(true, true, name = "fixture"))
            }
            override fun disable(serverId: String) { disables++ }
        }
        fixture({ request -> when (request.url.encodedPath) {
            "/api/mcp" -> FixtureResponse("""{"data":[]}""")
            "/api/mcp/resource" -> FixtureResponse("""{"data":{"resources":[],"templates":[]}}""")
            "/api/experimental/mcp/fixture" -> {
                assertEquals(HttpMethod.Put, request.method)
                entered.complete(Unit); release.await(); FixtureResponse("", 204)
            }
            else -> error("Hidden admin request: ${request.url}")
        } }, additional = false) {
            val mcp = vm("mcp") { ServerMcpViewModel(a, api, connections, json, bridge, settings) }
            val permissions = vm("permissions") { SavedPermissionsViewModel(a, api, connections, settings) }
            val environment = vm("environment") { ServerEnvironmentViewModel(a, api, connections, settings) }
            withTimeout(5000) { mcp.uiState.first { !it.isLoading && it.v2 } }
            val initialReads = engine.requests.size
            withContext(Dispatchers.Main) {
                mcp.showRuntimeEditor(true); mcp.loadResources(); mcp.enableClientBridge()
                assertFalse(mcp.prepareRuntimeRemoval("fixture"))
                permissions.open()
            }
            assertFalse(mcp.uiState.value.runtimeVisible)
            assertFalse(mcp.uiState.value.resourcesVisible)
            assertFalse(permissions.state.value.visible)
            assertFalse(environment.state.value.visible)
            assertEquals(0, enables)
            assertEquals(initialReads, engine.requests.size)
            settings.setAdditionalApiFeatures(true)
            withTimeout(5000) { mcp.additionalApiFeatures.first { it } }
            assertEquals(initialReads, engine.requests.size)
            try {
                withContext(Dispatchers.Main) {
                    mcp.showRuntimeEditor(true); mcp.loadResources(); mcp.enableClientBridge()
                }
                withTimeout(5000) { mcp.uiState.first { it.resourcesVisible && !it.resourcesLoading } }
                withContext(Dispatchers.Main) { mcp.applyRuntime("fixture", true, "https://mcp.invalid", "{}") }
                withTimeout(5000) { entered.await() }
                settings.setAdditionalApiFeatures(false)
                withTimeout(5000) { mcp.additionalApiFeatures.first { !it } }
                assertTrue(mcp.uiState.value.runtimeVisible)
                assertTrue(mcp.uiState.value.resourcesVisible)
                assertNotNull(mcp.uiState.value.loadingName)
                assertEquals(1, enables)
                assertEquals(0, disables)
                release.complete(Unit)
                withTimeout(5000) { mcp.uiState.first { !it.runtimeVisible && it.loadingName == null } }
                withContext(Dispatchers.Main) { mcp.showRuntimeEditor(true) }
                assertFalse(mcp.uiState.value.runtimeVisible)
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Put })
                assertFalse(engine.requests.any { it.method == HttpMethod.Delete })
                assertEquals(0, disables)
            } finally { release.complete(Unit) }
        }
    }

    @Test fun extensionsHeldReadConfigurationAbaRecoversWithoutDialogEffects() = runBlocking {
        extensionsHeldRead(configuration = true)
    }

    @Test fun extensionsHeldReadConflatedReconnectRecoversWithoutDialogEffects() = runBlocking {
        extensionsHeldRead(configuration = false)
    }

    private suspend fun extensionsHeldRead(configuration: Boolean) {
        val firstEntered = CompletableDeferred<Unit>()
        val firstRelease = CompletableDeferred<Unit>()
        val firstReturned = CompletableDeferred<Unit>()
        val freshEntered = CompletableDeferred<Unit>()
        val freshRelease = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        fixture({ request ->
            assertEquals("/api/skill", request.url.encodedPath)
            val id = if (reads.incrementAndGet() == 1) {
                firstEntered.complete(Unit)
                withContext(NonCancellable) { firstRelease.await() }
                firstReturned.complete(Unit)
                "obsolete"
            } else {
                freshEntered.complete(Unit)
                freshRelease.await()
                "fresh"
            }
            FixtureResponse("""{"data":[{"id":"$id","name":"$id","path":"/skills/$id","content":"Instructions"}]}""")
        }) {
            val extensions = vm("extensions") { ServerExtensionsViewModel(a, api, connections) }
            try {
                withContext(Dispatchers.Main) { extensions.openCatalog() }
                withTimeout(5000) { firstEntered.await() }
                aba(configuration)
                withTimeout(5000) { freshEntered.await() }
                firstRelease.complete(Unit)
                withTimeout(5000) { firstReturned.await() }
                withContext(Dispatchers.Main) {
                    assertTrue(extensions.controller.state.value.loading)
                    assertTrue(extensions.controller.state.value.skills.isEmpty())
                }
                freshRelease.complete(Unit)
                val fresh = withTimeout(5000) { extensions.controller.state.first { it.loaded && !it.loading } }
                assertEquals("fresh", fresh.skills.single().id)
                withContext(Dispatchers.Main) {
                    extensions.controller.select(fresh.skills.single())
                    // A navigation entry can re-enter composition without being replaced.
                    extensions.openCatalog()
                    assertEquals(fresh.skills.single(), extensions.controller.state.value.selectedSkill)
                    assertFalse(extensions.controller.state.value.loading)
                }
                assertEquals(2, reads.get())
                assertFalse(fresh.error)
            } finally { firstRelease.complete(Unit); freshRelease.complete(Unit) }
        }
    }

    @Test fun dirtyPermissionDraftSurvivesIncompatibleConnectionHideAndReopen() = runBlocking {
        fixture({ request ->
            assertEquals("/api/permission/saved", request.url.encodedPath)
            FixtureResponse("""{"data":[$permission]}""")
        }) {
            api.serverProtocol(conn)
            val capabilities = vm("capabilities") { ServerSettingsCapabilitiesViewModel(a, api, connections, settings) }
            val permissions = vm("permissions") { SavedPermissionsViewModel(a, api, connections, settings) }
            withTimeout(5000) { permissions.additionalApiFeatures.first { it } }
            withContext(Dispatchers.Main) { permissions.open() }
            val loaded = withTimeout(5000) { permissions.state.first { it.loaded && !it.loading } }
            withContext(Dispatchers.Main) {
                permissions.edit(loaded.permissions.single())
                permissions.setDraftAction("custom.action")
                permissions.setDraftResource("unsaved/resource/*")
                connections.updateConfigurations(listOf(b))
            }
            withTimeout(5000) { capabilities.capabilities.first { !it.v2 } }
            withContext(Dispatchers.Main) {
                assertEquals("custom.action", permissions.state.value.draftAction)
                assertEquals("unsaved/resource/*", permissions.state.value.draftResource)
                assertEquals("psv_1", permissions.state.value.editing?.id)
                connections.updateConfigurations(listOf(a))
                connections.updateConnectedServerIds(setOf(a.id))
            }
            withTimeout(5000) { capabilities.capabilities.first { it.v2 } }
            withTimeout(5000) { permissions.state.first { it.loaded && !it.loading } }
            withContext(Dispatchers.Main) {
                permissions.close()
                permissions.open()
            }
            val restored = withTimeout(5000) { permissions.state.first { it.visible && !it.loading } }
            assertEquals("custom.action", restored.draftAction)
            assertEquals("unsaved/resource/*", restored.draftResource)
            assertEquals("bash", restored.editing?.action)
            assertTrue(engine.requests.none { it.method != HttpMethod.Get })
        }
    }

    @Test fun permissionMutationRetiredByAbaCannotClearDirtyDraftOrOverwriteFreshRead() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        fixture({ request ->
            if (request.method == HttpMethod.Patch) {
                assertEquals("custom.action", request.jsonBody(json)["action"]!!.jsonPrimitive.content)
                assertEquals("dirty/resource", request.jsonBody(json)["resource"]!!.jsonPrimitive.content)
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                returned.complete(Unit)
                FixtureResponse("""{"data":${permission.replace("bash", "obsolete-save")}}""")
            } else {
                reads.incrementAndGet()
                FixtureResponse("""{"data":[$permission]}""")
            }
        }) {
            api.serverProtocol(conn)
            val permissions = vm("permissions") { SavedPermissionsViewModel(a, api, connections, settings) }
            withTimeout(5000) { permissions.additionalApiFeatures.first { it } }
            try {
                withContext(Dispatchers.Main) { permissions.open() }
                val loaded = withTimeout(5000) { permissions.state.first { it.loaded && !it.loading } }
                withContext(Dispatchers.Main) {
                    permissions.edit(loaded.permissions.single())
                    permissions.setDraftAction("custom.action")
                    permissions.setDraftResource("dirty/resource")
                    permissions.save(permissions.state.value.draftAction, permissions.state.value.draftResource)
                }
                withTimeout(5000) { entered.await() }
                aba(configuration = true)
                withTimeout(5000) { permissions.state.first { !it.loading && !it.working && reads.get() >= 2 } }
                release.complete(Unit)
                withTimeout(5000) { returned.await() }
                withContext(Dispatchers.Main) {
                    val state = permissions.state.value
                    assertEquals("custom.action", state.draftAction)
                    assertEquals("dirty/resource", state.draftResource)
                    assertEquals("psv_1", state.editing?.id)
                    assertEquals("bash", state.permissions.single().action)
                    assertFalse(state.working)
                    assertFalse(state.error)
                }
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Patch })
            } finally { release.complete(Unit) }
        }
    }
}
