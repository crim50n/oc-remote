package dev.minios.ocremote.ui.screens.terminal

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
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.PersistentTerminal
import dev.minios.ocremote.domain.model.Session
import io.ktor.client.HttpClient
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistentTerminalManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://terminal-workspace.example", null)
    private val session = Session(id = "s", directory = "/repo", time = Session.Time(1, 1))

    private fun terminal(id: String) = PersistentTerminal(id, "s", id, "/repo", "running", 12,
        PersistentTerminal.Size(80, 24), PersistentTerminal.Output(0, 0))

    private fun wire(id: String) = """{"id":"$id","sessionID":"s","title":"$id","cwd":"/repo","status":"running","pid":12,"size":{"cols":80,"rows":24},"output":{"head":0,"tail":0}}"""

    private fun api(client: HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    private suspend fun loaded(manager: PersistentTerminalManager) = withTimeout(5_000) {
        manager.state.first { !it.loading && it.terminals.isNotEmpty() && !it.working }
    }

    @Test fun exposureOnlyGatesNewEventLogOpensAndNeverRemovesOrClosesStandardTerminals() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var enabled = false
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
            "/api/experimental/session/s/log" -> FixtureResponse(
                "data: {\"type\":\"log.synced\",\"aggregateID\":\"s\",\"seq\":1}\n\n",
                headers = io.ktor.http.headersOf("Content-Type", "text/event-stream"))
            else -> FixtureResponse("""{"data":[${wire("one")}]}""")
        } }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = PersistentTerminalManager(scope, api(client), conn, { true }, emptyFlow(), "server",
                    canOpenLog = { enabled })
                manager.open(session); loaded(manager)
                val reads = engine.requests.size
                manager.setMode(PersistentPanel.LOG)
                assertEquals(PersistentPanel.TERMINALS, manager.state.value.mode)
                assertEquals(reads, engine.requests.size)
                enabled = true
                assertEquals(reads, engine.requests.size)
                manager.setMode(PersistentPanel.LOG)
                withTimeout(5000) { manager.state.first { it.log != null && !it.loading } }
                enabled = false
                assertEquals(PersistentPanel.LOG, manager.state.value.mode)
                assertTrue(manager.state.value.visible)
                assertNotNull(manager.state.value.log)
                manager.setMode(PersistentPanel.TERMINALS); loaded(manager)
                val after = engine.requests.size
                manager.setMode(PersistentPanel.LOG)
                assertEquals(after, engine.requests.size)
                assertEquals(PersistentPanel.TERMINALS, manager.state.value.mode)
                assertEquals("one", manager.state.value.selectedId)
                assertTrue(engine.requests.all { it.method == HttpMethod.Get })
            } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun closeAndBackgroundNeverDeleteButExplicitRemoveTargetsOnlyChosenPty() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FixtureEngine { request ->
            when {
                request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                request.method == HttpMethod.Delete -> {
                    assertEquals("/api/experimental/persistent-pty/one", request.url.encodedPath)
                    FixtureResponse("", 204)
                }
                else -> FixtureResponse("""{"data":[${wire("one")},${wire("two")}]}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = PersistentTerminalManager(scope, api(client), conn, { true }, emptyFlow(), "server")
                manager.open(session)
                loaded(manager)
                manager.select("two")
                manager.setForeground(false)
                manager.close()
                assertFalse(manager.state.value.visible)
                assertFalse(engine.requests.any { it.method == HttpMethod.Delete })
                manager.open(session)
                loaded(manager)
                manager.select("two")
                manager.remove(terminal("one"))
                withTimeout(5_000) { manager.state.first { !it.working && it.terminals.size == 1 } }
                assertEquals("two", manager.state.value.selectedId)
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Delete })
                manager.close()
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Delete })
            } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun creationAdmissionRejectsLoadingBusyAndClosedWithoutIssuingExtraWrites() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val listStarted = CompletableDeferred<Unit>()
        val releaseList = CompletableDeferred<Unit>()
        val createStarted = CompletableDeferred<Unit>()
        val releaseCreate = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request -> when {
            request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            request.method == HttpMethod.Post -> {
                createStarted.complete(Unit)
                releaseCreate.await()
                FixtureResponse("""{"data":${wire("new")}}""")
            }
            else -> {
                listStarted.complete(Unit)
                releaseList.await()
                FixtureResponse("""{"data":[${wire("one")}]}""")
            }
        } }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = PersistentTerminalManager(scope, api(client), conn, { true }, emptyFlow(), "server")
                assertFalse(manager.create("Closed"))
                manager.open(session)
                withTimeout(5000) { listStarted.await() }
                assertFalse(manager.create("Loading"))
                assertFalse(engine.requests.any { it.method == HttpMethod.Post })
                releaseList.complete(Unit)
                loaded(manager)
                assertTrue(manager.create("Admitted"))
                assertTrue(manager.state.value.working)
                assertFalse(manager.create("Busy"))
                withTimeout(5000) { createStarted.await() }
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
                manager.close()
                assertFalse(manager.create("Closed again"))
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            } finally {
                releaseList.complete(Unit); releaseCreate.complete(Unit)
                scope.cancel(); ServerProtocolRegistry.clear()
            }
        }
    }

    @Test fun observerRejectsInputAndUnknownSelectionAndBackgroundReconnectAreInert() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
            else FixtureResponse("""{"data":[${wire("one")}]}""")
        }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = PersistentTerminalManager(scope, api(client), conn, { true }, emptyFlow(), "server")
                manager.open(session)
                loaded(manager)
                val count = engine.requests.size
                var accepted: Boolean? = null
                manager.send("rm should-not-be-sent\r") { accepted = it }
                manager.resize("one", 100, 30)
                manager.select("not-in-this-session")
                manager.reconnect()
                assertEquals(false, accepted)
                assertEquals("one", manager.state.value.selectedId)
                assertEquals(count, engine.requests.size)
                assertFalse(manager.state.value.inputEnabled)
            } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun inputRequiresCompletedReplayAndIsRevokedOnRoleChangeOrClose() {
        val controlling = PersistentTerminalUiState(visible = true, session = session,
            terminals = listOf(terminal("one")), selectedId = "one", attached = true, controller = true,
            replayReady = true)
        assertTrue(controlling.inputEnabled)
        assertFalse(controlling.copy(replayReady = false, connecting = true).inputEnabled)
        assertFalse(controlling.copy(controller = false).inputEnabled)
        assertFalse(controlling.copy(attached = false).inputEnabled)
        assertFalse(controlling.copy(visible = false).inputEnabled)
        assertFalse(controlling.copy(mode = PersistentPanel.HISTORY).inputEnabled)
        assertFalse(controlling.copy(terminals = listOf(terminal("one").copy(status = "exited"))).inputEnabled)
    }

    @Test fun existingTerminalThatExitedBeforeSnapshotRemainsHistoricalWithoutAnUpgrade() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val snapshotPath = "/api/experimental/persistent-pty/old/snapshot"
        val snapshotInfo = wire("old").replace("\"running\"", "\"exited\"")
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            "/api/experimental/session/s/terminal" -> FixtureResponse("""{"data":[${wire("old")}]}""")
            snapshotPath -> FixtureResponse("""{"data":{"info":$snapshotInfo,"text":"old","checkpoint":"b2xk","cursor":{"x":3,"y":0}}}""")
            else -> error("Unexpected historical terminal request")
        } }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = PersistentTerminalManager(scope, api(client), conn, { true }, emptyFlow(), "server")
                manager.setForeground(true)
                manager.open(session)
                val state = withTimeout(5_000) {
                    manager.state.first { !it.connectionBusy && it.snapshot?.info?.status == "exited" }
                }
                assertEquals("old", state.selectedId)
                assertEquals("exited", state.selected?.status)
                assertFalse(state.attached)
                assertFalse(state.inputEnabled)
                assertEquals(1, engine.requests.count { it.url.encodedPath == snapshotPath })
                assertTrue(engine.requests.all { it.method == HttpMethod.Get })
            } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun movedSessionUsesCurrentDirectoryAndRevisionGuardsRejectRetiredMutations() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val sessions = MutableStateFlow(listOf(session))
        var revision = 1L
        var locationRevision = 0L
        val engine = FixtureEngine { request ->
            when {
                request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                request.method == HttpMethod.Post -> {
                    assertEquals("/moved", request.jsonBody(json)["cwd"]!!.jsonPrimitive.content)
                    FixtureResponse("""{"data":${wire("new")}}""")
                }
                else -> FixtureResponse("""{"data":[${wire("one")}]}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = PersistentTerminalManager(scope, api(client), conn, { true }, emptyFlow(), "server",
                    sessions = sessions, configurationRevision = { revision }, locationRevision = { locationRevision })
                manager.open(session)
                loaded(manager)
                sessions.value = listOf(session.copy(directory = "/moved"))
                withTimeout(5_000) { manager.state.first { it.session?.directory == "/moved" && !it.loading } }
                manager.create("New shell")
                withTimeout(5_000) { manager.state.first { it.selectedId == "new" && !it.working } }
                locationRevision += 2 // Even a conflated location A→B→A must invalidate old actions.
                val beforeLocationAttempt = engine.requests.size
                manager.create("Retired location")
                assertEquals(beforeLocationAttempt, engine.requests.size)
                manager.open(sessions.value.single())
                loaded(manager)
                revision += 2 // A→B→A has the same connection fields but a different revision.
                val count = engine.requests.size
                manager.remove(terminal("one"))
                manager.create("Retired")
                manager.rename(terminal("one"), "Retired") { fail("Retired rename completed") }
                manager.refresh()
                assertEquals(count, engine.requests.size)
            } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun closingDuringRenameDoesNotPublishLateResultIntoReopenedViewer() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        var renameCompleted = false
        val engine = FixtureEngine { request ->
            when {
                request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                request.method == HttpMethod.Put -> {
                    started.complete(Unit)
                    // Deliberately model a transport that finishes after local cancellation.
                    withContext(NonCancellable) { release.await() }
                    finished.complete(Unit)
                    FixtureResponse("""{"data":${wire("one").replace("\"title\":\"one\"", "\"title\":\"Late title\"")}}""")
                }
                else -> FixtureResponse("""{"data":[${wire("one")}]}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = PersistentTerminalManager(scope, api(client), conn, { true }, emptyFlow(), "server")
                manager.open(session)
                loaded(manager)
                manager.rename(terminal("one"), "Late title") { renameCompleted = true }
                withTimeout(5_000) { started.await() }
                val retired = scope.coroutineContext[Job]!!.children.toList()
                manager.close()
                manager.open(session)
                loaded(manager)
                release.complete(Unit)
                withTimeout(5_000) { finished.await() }
                // Drain every manager child, including the retired mutation, without wall-clock sleeps.
                retired.forEach { job -> withTimeout(5_000) { job.join() } }
                assertFalse(renameCompleted)
                assertEquals("one", manager.state.value.selected?.title)
                assertTrue(manager.state.value.visible)
            } finally { release.complete(Unit); scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }
}
