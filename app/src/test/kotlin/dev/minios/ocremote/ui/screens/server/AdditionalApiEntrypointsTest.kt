package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.WebSearchApi
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.additionalApiFeatureGate
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.files.WorkspacePatchController
import dev.minios.ocremote.ui.screens.guiplugin.GuiPluginController
import dev.minios.ocremote.ui.screens.guiplugin.GuiPluginTarget
import dev.minios.ocremote.ui.screens.sessions.ArtifactManager
import dev.minios.ocremote.ui.screens.sessions.ScheduleManager
import dev.minios.ocremote.ui.screens.sessions.SessionDetailsManager
import dev.minios.ocremote.ui.screens.sessions.SessionImportManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdditionalApiEntrypointsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://entrypoints.invalid", null)
    private val session = Session(id = "s", directory = "/repo", time = Session.Time(1, 1))
    private val context get() = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
    private fun settings(): SettingsRepository {
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return SettingsRepository(store, json, context)
    }

    @Test fun defaultConstructorsCannotOpenOrProbeAnyExtraEvenWhenConnected(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FixtureEngine { error("Hidden workflow dispatched ${it.url}") }
        val settings = settings()
        fixtureClient(engine, json).use { client ->
            try {
                val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
                val sessions = MutableStateFlow(listOf(session))
                val generation = GenerationController(scope, api, conn, GenerationFiles(context), { true })
                val search = WebSearchController(scope, WebSearchApi(client, json), conn, { true })
                val sources = IntegrationSourcesController(scope, api, conn, { true })
                val diagnostics = LegacyDiagnosticsController(scope, api, conn, { true })
                val schedules = ScheduleManager(scope, api, conn, { true }, json)
                val artifacts = ArtifactManager(scope, api, conn, { true }, emptyFlow(), sessions)
                val details = SessionDetailsManager(scope, api, conn, { true }, json, emptyFlow(), sessions)
                val imports = SessionImportManager(scope, api, conn, { true }, json,
                    { error("No picker source") }, { error("No import") })
                val patch = WorkspacePatchController(scope, { true }, { 0L },
                    { error("No patch read") }, { error("No patch write") }, {})
                val gui = GuiPluginController(scope, api.guiPlugins, conn, { true }, { 0L },
                    { GuiPluginTarget("s", "/repo", null, 0) })
                generation.open(); generation.refreshModels(); generation.setMode(GenerationMode.IMAGE)
                search.open(); search.refresh()
                sources.open(); sources.refresh()
                diagnostics.open(); diagnostics.refresh()
                schedules.open(session); schedules.refresh()
                artifacts.open(session); artifacts.refresh()
                details.open(session); details.openJobs(session); details.refresh()
                imports.open("/repo"); imports.import("content://fixture")
                patch.open(); patch.loadRaw()
                gui.open {}; gui.mode(true); gui.refresh()
                yield()
                assertTrue(engine.requests.isEmpty())
                assertFalse(generation.state.value.visible)
                assertFalse(search.state.value.visible)
                assertFalse(sources.state.value.visible)
                assertFalse(diagnostics.state.value.visible)
                assertFalse(schedules.state.value.visible)
                assertFalse(artifacts.state.value.visible)
                assertFalse(details.state.value.visible)
                assertFalse(imports.state.value.visible)
                assertFalse(patch.state.value.visible)
                assertFalse(gui.current())
            } finally { scope.cancel() }
        }
    }

    @Test fun persistedToggleAloneDoesNotProbeAndOpenAllowancePreservesSearchDraftAndResults(): Unit = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val settings = settings()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
            "/api/websearch/provider" -> FixtureResponse("""{"data":[{"id":"p","name":"Provider"}]}""")
            "/api/websearch" -> {
                entered.complete(Unit); release.await()
                FixtureResponse("""{"data":{"providerID":"p","results":[{"url":"https://public.example","title":"Retained result","content":"Answer","time":{}}]}}""")
            }
            else -> error("Unexpected ${request.url}")
        } }
        fixtureClient(engine, json).use { client ->
            try {
                val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
                api.serverProtocol(conn)
                val allowed = settings.additionalApiFeatureGate(scope, conn, AdditionalApiFeature.WEB_SEARCH)
                val search = WebSearchController(scope, WebSearchApi(client, json), conn, { true }, canOpen = allowed)
                yield()
                search.open()
                assertFalse(search.state.value.visible)
                repeat(3) { settings.setAdditionalApiFeatures(true); yield(); settings.setAdditionalApiFeatures(false); yield() }
                assertEquals(1, engine.requests.size)
                settings.setAdditionalApiFeatures(true)
                withTimeout(5000) { while (!allowed()) yield() }
                search.open()
                withTimeout(5000) { search.state.first { it.providersLoaded && !it.busy } }
                search.setQuery("retained question")
                search.search()
                withTimeout(5000) { entered.await() }
                settings.setAdditionalApiFeatures(false)
                withTimeout(5000) { while (allowed()) yield() }
                val before = engine.requests.size
                assertTrue(search.state.value.visible)
                assertEquals("retained question", search.state.value.query)
                assertEquals(before, engine.requests.size)
                assertTrue(search.state.value.busy)
                release.complete(Unit)
                val result = withTimeout(5000) { search.state.first { !it.busy } }
                assertEquals("Retained result", result.response!!.results.single().title)
                // An already-open workflow can still finish; closing blocks subsequent new opens.
                search.refresh()
                withTimeout(5000) { search.state.first { !it.busy } }
                search.close(); search.open()
                assertFalse(search.state.value.visible)
                assertEquals("retained question", search.state.value.query)
            } finally { release.complete(Unit); scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }
}
