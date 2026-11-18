package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.FeatureAvailability
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyDiagnosticsControllerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://diagnostics-controller.example", null)
    @Before fun reset() = ServerProtocolRegistry.clear()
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

    private fun protocol(request: HttpRequestData): FixtureResponse? = when (request.url.encodedPath) {
        "/api/info" -> FixtureResponse("{}", 404)
        "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
        else -> null
    }

    private suspend fun LegacyDiagnosticsController.settled() = withTimeout(5_000) {
        state.first { !it.loading && (it.loaded || it.error) }
    }

    @Test fun schemasRequireBothExplicitIdsAndInputsErrorsAndPreviewSurviveReopen(): Unit = runBlocking {
        var connected = false
        var failRead = false
        val engine = FixtureEngine { request ->
            protocol(request) ?: run {
                assertEquals("/experimental/tool", request.url.encodedPath)
                assertEquals("provider", request.url.parameters["provider"])
                assertEquals("model", request.url.parameters["model"])
                assertEquals("/project", request.url.parameters["directory"])
                assertEquals("wrk_remote", request.url.parameters["workspace"])
                if (failRead) FixtureResponse("{}", 400) else FixtureResponse("""[{"id":"read","description":"Read","parameters":{"type":"object"}}]""")
            }
        }
        fixtureClient(engine, json).use { client ->
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val controller = LegacyDiagnosticsController(scope, api(client), conn, { connected }, canOpen = { true })
                controller.open()
                controller.setDirectory("/project")
                controller.setWorkspace("wrk_remote")
                controller.setSection(DiagnosticSection.TOOL_SCHEMAS)
                connected = true
                controller.refresh()
                assertFalse(controller.state.value.loading)
                controller.setProvider("provider")
                controller.refresh()
                assertFalse(controller.state.value.canRead)
                assertTrue(engine.requests.isEmpty())
                controller.setModel("model")
                controller.refresh()
                assertEquals("read", controller.settled().tools.single().id)
                controller.selectTool(0)
                val preview = controller.state.value.tools.single().preview
                failRead = true
                controller.refresh()
                val failed = withTimeout(5_000) { controller.state.first { !it.loading && it.error } }
                assertEquals(FeatureAvailability.UNKNOWN, failed.availability) // HTTP 400 is not unsupported
                assertEquals(preview, failed.tools.single().preview)
                assertEquals(0, failed.selectedTool)
                controller.close()
                val requests = engine.requests.size
                controller.open()
                assertEquals(requests, engine.requests.size)
                assertTrue(controller.state.value.error)
                assertEquals("provider", controller.state.value.provider)
                assertEquals("model", controller.state.value.model)
                assertEquals("wrk_remote", controller.state.value.workspaceId)
                assertEquals(preview, controller.state.value.tools.single().preview)
                failRead = false
                controller.refresh()
                withTimeout(5_000) { controller.state.first { !it.loading && !it.error && it.loaded } }
                assertEquals(FeatureAvailability.AVAILABLE, controller.state.value.availability)
            } finally { scope.cancel() }
        }
    }

    @Test fun contextSwitchCancelsOldReadAndItsFinallyCannotEndNewLoading(): Unit = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val oldRelease = CompletableDeferred<Unit>()
        val oldReturned = CompletableDeferred<Unit>()
        val newStarted = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request ->
            protocol(request) ?: if (request.url.parameters["directory"] == "/old") {
                oldStarted.complete(Unit)
                withContext(NonCancellable) { oldRelease.await() }
                oldReturned.complete(Unit)
                FixtureResponse("""["obsolete"]""")
            } else {
                assertEquals("/new", request.url.parameters["directory"])
                assertEquals("new-workspace", request.url.parameters["workspace"])
                newStarted.complete(Unit)
                newRelease.await()
                FixtureResponse("""["current"]""")
            }
        }
        fixtureClient(engine, json).use { client ->
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val controller = LegacyDiagnosticsController(scope, api(client), conn, { true }, canOpen = { true })
                controller.setDirectory("/old")
                controller.open()
                withTimeout(5_000) { oldStarted.await() }
                controller.setDirectory("/new")
                controller.setWorkspace("new-workspace")
                assertFalse(controller.state.value.loading)
                assertTrue(controller.state.value.toolIds.isEmpty())
                controller.refresh()
                withTimeout(5_000) { newStarted.await() }
                oldRelease.complete(Unit)
                withTimeout(5_000) { oldReturned.await() }
                yield()
                assertTrue(controller.state.value.loading)
                assertTrue(controller.state.value.toolIds.isEmpty())
                newRelease.complete(Unit)
                assertEquals(listOf("current"), controller.settled().toolIds)
            } finally { oldRelease.complete(Unit); newRelease.complete(Unit); scope.cancel() }
        }
    }

    @Test fun modelAndWorkspaceChangesClearPreviousSchemasWithoutSendingUntilRefresh(): Unit = runBlocking {
        var connected = false
        val engine = FixtureEngine { request ->
            protocol(request) ?: FixtureResponse("""[{"id":"${request.url.parameters["model"]}","description":"Read","parameters":true}]""")
        }
        fixtureClient(engine, json).use { client ->
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val controller = LegacyDiagnosticsController(scope, api(client), conn, { connected }, canOpen = { true })
                controller.open()
                controller.setSection(DiagnosticSection.TOOL_SCHEMAS)
                controller.setProvider("p")
                controller.setModel("a")
                connected = true
                controller.refresh()
                controller.settled()
                controller.selectTool(0)
                val count = engine.requests.size
                controller.setModel("b")
                assertTrue(controller.state.value.tools.isEmpty())
                assertFalse(controller.state.value.loaded)
                assertNull(controller.state.value.selectedTool)
                assertEquals(count, engine.requests.size)
                controller.refresh()
                assertEquals("b", controller.settled().tools.single().id)
                controller.setWorkspace("other")
                assertTrue(controller.state.value.tools.isEmpty())
                assertEquals("p", controller.state.value.provider)
                assertEquals("b", controller.state.value.model)
            } finally { scope.cancel() }
        }
    }

    @Test fun changedConnectionRevisionDiscardsSuccessfulReadEvenAfterAtoBtoA(): Unit = runBlocking {
        var revision = 1L
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request ->
            protocol(request) ?: run { started.complete(Unit); release.await(); FixtureResponse("""["stale"]""") }
        }
        fixtureClient(engine, json).use { client ->
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val controller = LegacyDiagnosticsController(scope, api(client), conn, { true }, { revision }, canOpen = { true })
                controller.open()
                withTimeout(5_000) { started.await() }
                revision += 2 // The endpoint is A again, but the accepted configuration revision changed.
                release.complete(Unit)
                withTimeout(5_000) { controller.state.first { !it.loading } }
                assertFalse(controller.state.value.loaded)
                assertFalse(controller.state.value.error)
                assertTrue(controller.state.value.toolIds.isEmpty())
            } finally { release.complete(Unit); scope.cancel() }
        }
    }

    @Test fun disconnectCancelsReadRetainsInputsAndBlocksRequestsUntilReconnect(): Unit = runBlocking {
        var connected = true
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        var first = true
        val engine = FixtureEngine { request ->
            protocol(request) ?: if (first) {
                first = false
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            } else FixtureResponse("""["fresh"]""")
        }
        fixtureClient(engine, json).use { client ->
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val controller = LegacyDiagnosticsController(scope, api(client), conn, { connected }, canOpen = { true })
                controller.setDirectory("/repo")
                controller.open()
                withTimeout(5_000) { started.await() }
                connected = false
                controller.connectionChanged(false)
                withTimeout(5_000) { cancelled.await() }
                assertFalse(controller.state.value.loading)
                assertEquals("/repo", controller.state.value.directory)
                val count = engine.requests.size
                controller.refresh()
                controller.close()
                controller.open()
                assertEquals(count, engine.requests.size)
                connected = true
                controller.connectionChanged(true)
                assertEquals(listOf("fresh"), controller.settled().toolIds)
            } finally { scope.cancel() }
        }
    }

    @Test fun v2UiReportsUnavailableAndNeverPresentsSuccessfulEmptyDiagnostics(): Unit = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse("""{"version":"2.2.5"}""") }, json).use { client ->
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val controller = LegacyDiagnosticsController(scope, api(client), conn, { true }, canOpen = { true })
                controller.open()
                val result = controller.settled()
                assertTrue(result.error)
                assertFalse(result.loaded)
                assertEquals(FeatureAvailability.UNSUPPORTED, result.availability)
            } finally { scope.cancel() }
        }
    }
}
