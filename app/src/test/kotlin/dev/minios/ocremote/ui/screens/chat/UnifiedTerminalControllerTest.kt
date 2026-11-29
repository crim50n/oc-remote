package dev.minios.ocremote.ui.screens.chat

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.terminal.PersistentTerminalManager
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnifiedTerminalControllerTest {
    @Test fun automaticRetryTransitionsNeverPublishIdleRecoveryUntilAllAttemptsEnd() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val snapshots = java.util.concurrent.atomic.AtomicInteger()
        val engine = FixtureEngine { request -> when {
            request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            request.url.encodedPath.endsWith("/snapshot") -> {
                snapshots.incrementAndGet()
                FixtureResponse("{}", 500)
            }
            else -> FixtureResponse("""{"data":[${wire()}]}""")
        } }
        try { Fixture(scope, engine).use { f ->
            val idleDuringRetries = mutableListOf<Int>()
            val observations = scope.launch(Dispatchers.Unconfined) {
                f.manager.state.collect { state ->
                    if (state.selected != null && snapshots.get() in 1..3 && !state.connectionBusy) {
                        idleDuringRetries += snapshots.get()
                    }
                }
            }
            f.controller.setForeground(true)
            assertTrue(f.open())
            withTimeout(10_000) { f.manager.state.first { snapshots.get() == 4 && !it.connectionBusy } }
            assertTrue("Idle transitions leaked before retry exhaustion: $idleDuringRetries", idleDuringRetries.isEmpty())
            val failed = withTimeout(5000) { f.controller.tabs.first { it.singleOrNull()?.state == TerminalTabState.Disconnected } }.single()
            assertEquals(TerminalRecoveryAction.Reconnect, failed.recoveryAction)
            assertTrue(f.manager.state.value.error)
            observations.cancel()
        } } finally { scope.cancel(); ServerProtocolRegistry.clear() }
    }

    @Test fun firstCreationAndHeldSnapshotNeverBecomeReconnectOrManualRecovery() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val listStarted = CompletableDeferred<Unit>()
        val releaseList = CompletableDeferred<Unit>()
        val createStarted = CompletableDeferred<Unit>()
        val releaseCreate = CompletableDeferred<Unit>()
        val snapshotStarted = CompletableDeferred<Unit>()
        val releaseSnapshot = CompletableDeferred<Unit>()
        var exists = false
        val engine = FixtureEngine { request -> when {
            request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            request.url.encodedPath.endsWith("/snapshot") -> {
                snapshotStarted.complete(Unit); releaseSnapshot.await()
                FixtureResponse("{}", 500)
            }
            request.method == HttpMethod.Post -> {
                createStarted.complete(Unit); releaseCreate.await(); exists = true
                FixtureResponse("""{"data":${wire()}}""")
            }
            else -> {
                listStarted.complete(Unit); releaseList.await()
                FixtureResponse("""{"data":[${if (exists) wire() else ""}]}""")
            }
        } }
        try { Fixture(scope, engine).use { f ->
            f.controller.setForeground(true)
            f.controller.open()
            withTimeout(5000) { listStarted.await() }
            assertEquals(TerminalOpenPhase.CheckingSupport, f.controller.openPhase.value)
            assertFalse(f.manager.state.value.error)
            assertTrue(f.controller.tabs.value.isEmpty())
            releaseList.complete(Unit)
            withTimeout(5000) { createStarted.await() }
            assertTrue(f.manager.state.value.working)
            assertFalse(f.manager.state.value.error)
            assertEquals(1, engine.requests.count { it.url.encodedPath == "/api/info" })
            releaseCreate.complete(Unit)
            withTimeout(5000) { snapshotStarted.await() }
            val tab = withTimeout(5000) { f.controller.tabs.first { it.singleOrNull()?.state == TerminalTabState.Connecting } }.single()
            assertEquals(TerminalRecoveryAction.None, tab.recoveryAction)
            assertFalse(f.manager.state.value.reconnecting)
            assertFalse(f.manager.state.value.error)
            f.controller.recover(tab.id) { assertTrue(it) }
            f.manager.reconnect()
            assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/snapshot") })
            releaseSnapshot.complete(Unit)
            withTimeout(5000) { f.manager.state.first { it.retryPending } }
            assertTrue(f.manager.state.value.connectionBusy)
            assertFalse(f.manager.state.value.reconnecting)
            assertEquals(TerminalRecoveryAction.None, f.controller.tabs.value.single().recoveryAction)
            f.manager.reconnect()
            assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/snapshot") })
            // Selecting another PTY/closing cancels the pending retry. Late work cannot publish.
            f.controller.hide()
            delay(1100)
            assertFalse(f.manager.state.value.connecting)
            assertFalse(f.manager.state.value.retryPending)
            assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/snapshot") })
        } } finally {
            releaseList.complete(Unit); releaseCreate.complete(Unit); releaseSnapshot.complete(Unit)
            scope.cancel(); ServerProtocolRegistry.clear()
        }
    }

    @Test fun persistentZoomSurvivesControllerRecreationAndDefaultUpdates() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            else -> FixtureResponse("""{"data":[${wire("zoom-retained")}] }""")
        } }
        try {
            Fixture(scope, engine).use { first ->
                assertTrue(first.open())
                withTimeout(5000) { first.controller.activeId.first { it?.endsWith(":zoom-retained") == true } }
                first.controller.setFont(17f)
                withTimeout(5000) { first.controller.fontSize.first { it == 17f } }
            }
            Fixture(scope, engine).use { recreated ->
                assertTrue(recreated.open())
                withTimeout(5000) { recreated.controller.fontSize.first { it == 17f } }
                recreated.controller.setDefaultFont(11f)
                assertEquals(17f, recreated.controller.fontSize.value)
            }
        } finally { scope.cancel(); ServerProtocolRegistry.clear() }
    }
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://unified-terminal.invalid", null)
    private val session = Session("session", directory = "/repo", time = Session.Time(1, 1))
    private fun wire(id: String = "one") = """{"id":"$id","sessionID":"session","title":"[$id]","cwd":"/repo","status":"running","pid":12,"size":{"cols":80,"rows":24},"output":{"head":0,"tail":0}}"""

    @Test fun v1DiscoveryHandsOffToWorkspaceCreationAndReopenReusesItsAttachedPty() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val discoveryStarted = CompletableDeferred<Unit>()
        val releaseDiscovery = CompletableDeferred<Unit>()
        val createStarted = CompletableDeferred<Unit>()
        val releaseCreate = CompletableDeferred<Unit>()
        val socketStarted = CompletableDeferred<Unit>()
        val releaseSocket = CompletableDeferred<Unit>()
        val connects = java.util.concurrent.atomic.AtomicInteger()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> {
                    discoveryStarted.complete(Unit)
                    releaseDiscovery.await()
                    FixtureResponse(status = 404)
                }
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/pty" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("legacy-workspace", request.url.parameters["workspace"])
                    assertEquals("/repo", request.headers["x-opencode-directory"])
                    createStarted.complete(Unit)
                    releaseCreate.await()
                    FixtureResponse("\"pty_created\"")
                }
                else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
            }
        }
        try {
            Fixture(scope, engine) { api ->
                ServerTerminalWorkspace(object : ServerTerminalWorkspace.Transport {
                    override suspend fun create(title: String, cwd: String?, directory: String?) =
                        api.createPty(conn, title, cwd, directory, workspaceId = "legacy-workspace").id

                    override suspend fun connect(pty: ServerTerminalWorkspace.PtyHandle, cursor: Long): ServerTerminalWorkspace.Socket {
                        assertEquals(ServerTerminalWorkspace.PtyHandle("pty_created", "/repo"), pty)
                        assertEquals(0L, cursor)
                        connects.incrementAndGet()
                        socketStarted.complete(Unit)
                        releaseSocket.await()
                        return object : ServerTerminalWorkspace.Socket {
                            override suspend fun read(onCursor: suspend (Long) -> Unit, onText: suspend (String) -> Unit): Int? =
                                awaitCancellation()
                            override suspend fun send(input: String) = Unit
                            override suspend fun close() = Unit
                        }
                    }

                    override suspend fun resize(pty: ServerTerminalWorkspace.PtyHandle, cols: Int, rows: Int) = true
                    override suspend fun delete(pty: ServerTerminalWorkspace.PtyHandle) = Unit
                })
            }.use { f ->
                val result = async { f.open() }
                withTimeout(5000) { discoveryStarted.await() }
                assertEquals(TerminalOpenPhase.CheckingSupport, f.controller.openPhase.value)
                assertTrue(f.workspace.tabList.value.isEmpty())
                releaseDiscovery.complete(Unit)
                withTimeout(5000) { createStarted.await() }
                assertEquals(TerminalOpenPhase.OpeningWorkspace, f.controller.openPhase.value)
                assertEquals(TerminalTabState.Starting, f.workspace.tabList.value.single().state)
                val tabId = f.workspace.activeTabId.value
                f.controller.open(newTab = true) { fail("Duplicate request was admitted") }
                releaseCreate.complete(Unit)
                withTimeout(5000) { socketStarted.await() }
                assertFalse(result.isCompleted)
                assertEquals(TerminalOpenPhase.OpeningWorkspace, f.controller.openPhase.value)
                assertEquals(TerminalTabState.Connecting, f.workspace.tabList.value.single().state)
                f.controller.open(newTab = true) { fail("Duplicate request was admitted") }
                releaseSocket.complete(Unit)
                assertTrue(result.await())
                f.controller.hide()
                assertTrue(f.open())
                assertEquals(tabId, f.workspace.activeTabId.value)
                assertEquals(TerminalTabState.Connected, f.workspace.tabList.value.single().state)
                assertEquals(1, connects.get())
                assertEquals(listOf("/api/info", "/global/health", "/pty"), engine.requests.map { it.url.encodedPath })
            }
        } finally {
            releaseDiscovery.complete(Unit); releaseCreate.complete(Unit); releaseSocket.complete(Unit)
            scope.cancel(); ServerProtocolRegistry.clear()
        }
    }

    private inner class Fixture(
        val scope: CoroutineScope,
        val engine: FixtureEngine,
        workspaceFor: (OpenCodeApi) -> ServerTerminalWorkspace = { ServerTerminalWorkspace(it, conn) },
    ) : AutoCloseable {
        val client = fixtureClient(engine, json)
        private val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        private val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
        }
        val api = OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
        var target = UnifiedTerminalController.TerminalTarget(session, 1, 1, 1)
        var managerConnected = true
        val workspace = workspaceFor(api).apply { setServerAvailable(true) }
        val manager = PersistentTerminalManager(scope, api, conn, { managerConnected }, emptyFlow(), "server",
            configurationRevision = { target.configuration }, locationRevision = { target.location }, connectionRevision = { target.connection })
        val controller = UnifiedTerminalController(scope, api, conn, MutableStateFlow(workspace), manager) { target }
        suspend fun open(): Boolean {
            val result = CompletableDeferred<Boolean>()
            controller.open(onResult = { result.complete(it) })
            return withTimeout(5000) { result.await() }
        }
        override fun close() { controller.hide(); workspace.disposeTransport(); client.close() }
    }

    @Test fun unknownCapabilityDoesOnlyReadsAndRetryListsBeforeAnyCreation() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var capability: Boolean? = null
        var listReadable = false
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":$capability}}""")
            "/api/experimental/session/session/terminal" -> if (listReadable) FixtureResponse("""{"data":[${wire()},${wire("two")}]}""") else FixtureResponse("{}", 500)
            else -> error("Unexpected request: ${request.url.encodedPath}")
        } }
        try { Fixture(scope, engine).use { f ->
            assertFalse(f.open())
            assertTrue(f.controller.error.value)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
            listReadable = true // A successful list confirms support even when the older server omits the flag.
            assertTrue(f.open())
            withTimeout(5000) { f.controller.tabs.first { it.size == 2 } }
            assertTrue(f.controller.isPersistent.value)
            assertTrue(f.controller.activeId.first { it != null }!!.startsWith("session:session:"))
            val second = f.controller.tabs.value.last().id
            val inactive = f.controller.tabs.first { tabs -> tabs.any { it.id == second && it.state == TerminalTabState.Inactive } }
                .single { it.id == second }
            assertFalse(inactive.connected)
            assertFalse(inactive.showConnectionStatus)
            assertEquals(TerminalRecoveryAction.None, inactive.recoveryAction)
            f.controller.select(second)
            withTimeout(5000) { f.controller.activeId.first { it == second } }
            withTimeout(5000) { f.controller.tabs.first { tabs -> tabs.first().state == TerminalTabState.Inactive } }
            f.controller.hide()
            assertFalse(f.manager.state.value.visible)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
            assertTrue(f.open())
            assertEquals("two", f.manager.state.value.selectedId)
        } } finally { scope.cancel(); ServerProtocolRegistry.clear() }
    }

    @Test fun confirmedEmptySessionCreatesOnceAndSubsequentOpensSelectServerPty() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var exists = false
        val engine = FixtureEngine { request -> when {
            request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            request.method == HttpMethod.Post -> {
                assertEquals("/api/experimental/session/session/terminal", request.url.encodedPath)
                exists = true
                FixtureResponse("""{"data":${wire()}}""")
            }
            else -> FixtureResponse("""{"data":[${if (exists) wire() else ""}]}""")
        } }
        try { Fixture(scope, engine).use { f ->
            assertTrue(f.open())
            withTimeout(5000) { f.manager.state.first { it.terminals.size == 1 && !it.working } }
            assertTrue(f.open())
            f.controller.hide()
            assertTrue(f.open())
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            assertFalse(engine.requests.any { it.method == HttpMethod.Delete })
        } } finally { scope.cancel(); ServerProtocolRegistry.clear() }
    }

    @Test fun foregroundEmptySessionAdmitsOneCreationAcrossHeldListCreateAndDoubleTap() = runBlocking {
        foregroundCreation(ordinarySelected = false)
    }

    @Test fun foregroundNewFromOrdinaryAdmitsOnePersistentCreationAndKeepsOrdinaryTab() = runBlocking {
        foregroundCreation(ordinarySelected = true)
    }

    @Test fun rejectedCreationAdmissionDoesNotReportSuccessfulOpenOrSelectPersistentBackend() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/info", request.url.encodedPath)
            FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
        }
        try { Fixture(scope, engine).use { f ->
            // Independently exercise the manager's final admission guard even if the controller
            // still holds an accepted target snapshot when it reaches the mutation boundary.
            f.managerConnected = false
            f.controller.setForeground(true)
            assertFalse(f.open())
            assertTrue(f.controller.error.value)
            assertFalse(f.controller.isPersistent.value)
            assertFalse(f.manager.state.value.working)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        } } finally { scope.cancel(); ServerProtocolRegistry.clear() }
    }

    @Test fun explicitWorkspaceCreationStaysBusyAndRejectsDuplicateNewUntilCompletion() = runBlocking {
        for (completion in listOf("failure", "context", "remove")) {
            ServerProtocolRegistry.clear()
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                    "/api/pty" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        started.complete(Unit)
                        release.await()
                        FixtureResponse("{}", 500) // Complete without a JVM WebSocket or a real PTY.
                    }
                    else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
                }
            }
            try { Fixture(scope, engine).use { f ->
                val results = mutableListOf<Boolean>()
                f.controller.open(newTab = true, kind = TerminalKind.WORKSPACE, onResult = results::add)
                withTimeout(5000) { started.await() }
                assertEquals(TerminalOpenPhase.OpeningWorkspace, f.controller.openPhase.value)
                f.controller.open(newTab = true, kind = TerminalKind.WORKSPACE, onResult = results::add)
                f.controller.open(newTab = true, kind = TerminalKind.SESSION, onResult = results::add)
                assertEquals(1, f.workspace.tabList.value.size)
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
                assertTrue(results.isEmpty())
                if (completion == "context") f.target = f.target.copy(location = 3)
                if (completion == "remove") f.controller.remove(f.workspace.tabList.value.single().id)
                release.complete(Unit)
                withTimeout(5000) { f.controller.openPhase.first { !it.busy } }
                assertEquals(if (completion == "context") emptyList<Boolean>() else listOf(false), results)
                assertFalse(f.controller.isPersistent.value)
                assertFalse(engine.requests.any { it.url.encodedPath.endsWith("/terminal") })
            } } finally { release.complete(Unit); scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun closingAnotherViewersTabDoesNotCompletePendingWorkspaceOpen() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val releaseA = CompletableDeferred<Unit>()
        val startedA = CompletableDeferred<Unit>()
        val transport = object : ServerTerminalWorkspace.Transport {
            override suspend fun create(title: String, cwd: String?, directory: String?): String {
                if (title == "[1]") awaitCancellation()
                startedA.complete(Unit)
                releaseA.await()
                return "pty-a"
            }
            override suspend fun connect(pty: ServerTerminalWorkspace.PtyHandle, cursor: Long) =
                object : ServerTerminalWorkspace.Socket {
                    override suspend fun read(onCursor: suspend (Long) -> Unit, onText: suspend (String) -> Unit): Int? =
                        awaitCancellation()
                    override suspend fun send(input: String) {}
                    override suspend fun close() {}
                }
            override suspend fun resize(pty: ServerTerminalWorkspace.PtyHandle, cols: Int, rows: Int) = true
            override suspend fun delete(pty: ServerTerminalWorkspace.PtyHandle) {}
        }
        val engine = FixtureEngine { error("Unexpected request: ${it.url}") }
        val workspace = ServerTerminalWorkspace(transport)
        try { Fixture(scope, engine).use { f ->
            workspace.setServerAvailable(true)
            workspace.createTab("/repo", "/repo")
            val b = workspace.activeTabId.value!!
            // Another viewer selects B synchronously as A is added, before createTab returns.
            val selection = scope.launch(Dispatchers.Unconfined) {
                workspace.activeTabId.first { it != null && it != b }
                workspace.switchTab(b)
            }
            val controller = UnifiedTerminalController(scope, f.api, conn, MutableStateFlow(workspace), f.manager) { f.target }
            val results = mutableListOf<Boolean>()
            controller.open(newTab = true, kind = TerminalKind.WORKSPACE, onResult = results::add)
            withTimeout(5000) { startedA.await(); selection.join() }
            assertEquals(b, workspace.activeTabId.value)
            workspace.closeTab(b)
            yield()
            assertTrue("Closing B must not settle A's pending open", controller.openPhase.value.busy)
            assertTrue(results.isEmpty())
            releaseA.complete(Unit)
            withTimeout(5000) { controller.openPhase.first { !it.busy } }
            assertEquals(listOf(true), results)
            controller.hide()
        } } finally {
            releaseA.complete(Unit)
            workspace.disposeTransport()
            scope.cancel()
            ServerProtocolRegistry.clear()
        }
    }

    @Test fun explicitSessionChoiceNeverFallsBackWhenCapabilityOrListIsUnsupported() = runBlocking {
        for (capability in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val engine = FixtureEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":$capability}}""")
                    "/api/experimental/session/session/terminal" -> FixtureResponse("{}", 404)
                    else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
                }
            }
            try { Fixture(scope, engine).use { f ->
                val result = CompletableDeferred<Boolean>()
                f.controller.open(newTab = true, kind = TerminalKind.SESSION, onResult = { result.complete(it) })
                assertFalse(withTimeout(5000) { result.await() })
                assertTrue(f.workspace.tabList.value.isEmpty())
                assertTrue(f.manager.state.value.terminals.isEmpty())
                assertFalse(f.controller.isPersistent.value)
                assertTrue(engine.requests.all { it.method == HttpMethod.Get })
            } } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun workspaceCreationCannotBeSwitchedBackToPersistentWhilePending() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            "/api/experimental/session/session/terminal" -> FixtureResponse("""{"data":[${wire()}]}""")
            "/api/pty" -> {
                started.complete(Unit)
                release.await()
                FixtureResponse("{}", 500)
            }
            else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
        } }
        try { Fixture(scope, engine).use { f ->
            assertTrue(f.open())
            val persistentId = withTimeout(5000) { f.controller.activeId.first { it != null } }!!
            f.controller.open(newTab = true, kind = TerminalKind.WORKSPACE)
            withTimeout(5000) { started.await() }
            assertFalse(f.controller.isPersistent.value)
            f.controller.select(persistentId)
            assertFalse("Selection must not reattach a persistent viewer during workspace creation", f.controller.isPersistent.value)
            release.complete(Unit)
            withTimeout(5000) { f.controller.openPhase.first { !it.busy } }
            f.controller.select(persistentId)
            assertTrue(f.controller.isPersistent.value)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        } } finally { release.complete(Unit); scope.cancel(); ServerProtocolRegistry.clear() }
    }

    private suspend fun foregroundCreation(ordinarySelected: Boolean) {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        val ordinaryStarted = CompletableDeferred<Unit>()
        val listStarted = CompletableDeferred<Unit>()
        val releaseList = CompletableDeferred<Unit>()
        val createStarted = CompletableDeferred<Unit>()
        val releaseCreate = CompletableDeferred<Unit>()
        val lists = java.util.concurrent.atomic.AtomicInteger()
        var exists = false
        val engine = FixtureEngine { request -> when {
            request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            request.url.encodedPath == "/api/pty" && request.method == HttpMethod.Post -> {
                // Keep the genuine ordinary workspace tab selected, without mocking its internals
                // or trying to open a WebSocket in this in-process HTTP transport fixture.
                ordinaryStarted.complete(Unit)
                awaitCancellation()
            }
            request.url.encodedPath == "/api/experimental/session/session/terminal" && request.method == HttpMethod.Get -> {
                if (lists.incrementAndGet() == if (ordinarySelected) 2 else 1) {
                    listStarted.complete(Unit)
                    releaseList.await()
                }
                FixtureResponse("""{"data":[${if (exists) wire() else ""}]}""")
            }
            request.url.encodedPath == "/api/experimental/session/session/terminal" && request.method == HttpMethod.Post -> {
                createStarted.complete(Unit)
                releaseCreate.await()
                exists = true
                FixtureResponse("""{"data":${wire()}}""")
            }
            else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
        } }
        try { Fixture(scope, engine).use { f ->
            var ordinaryId: String? = null
            if (ordinarySelected) {
                f.workspace.setServerAvailable(true)
                f.workspace.createTab("/repo", "/repo")
                withTimeout(5000) { ordinaryStarted.await() }
                ordinaryId = f.workspace.activeTabId.value
                assertTrue(f.open()) // Discovery retains the ordinary tab and creates nothing.
                assertFalse(f.controller.isPersistent.value)
            }
            f.controller.setForeground(true) // This was missing from the old empty-session test.
            val results = mutableListOf<Boolean>()
            f.controller.open(newTab = ordinarySelected,
                kind = if (ordinarySelected) TerminalKind.SESSION else null, onResult = results::add)
            withTimeout(5000) { listStarted.await() }
            f.controller.open(newTab = true, onResult = results::add)
            assertTrue(results.isEmpty())
            assertEquals(TerminalOpenPhase.CheckingSupport, f.controller.openPhase.value)
            assertFalse(engine.requests.any { it.method == HttpMethod.Post && it.url.encodedPath.endsWith("/terminal") })
            releaseList.complete(Unit)
            withTimeout(5000) { createStarted.await() }
            withTimeout(5000) { f.controller.openPhase.first { !it.busy } }
            assertEquals(listOf(true), results) // Success means mutation admission, not POST completion.
            assertTrue(f.manager.state.value.working)
            assertFalse(f.manager.state.value.loading)
            f.controller.open(newTab = true, onResult = results::add)
            assertEquals(listOf(true), results)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post && it.url.encodedPath.endsWith("/terminal") })
            assertEquals(if (ordinarySelected) 2 else 1, lists.get())
            // Socket rendering is verified by the device fixture; stop here before releasing the
            // write so this JVM HTTP fixture never attempts to emulate a WebSocket connection.
            f.controller.setForeground(false)
            releaseCreate.complete(Unit)
            withTimeout(5000) { f.manager.state.first { it.selectedId == "one" && !it.working } }
            withTimeout(5000) { f.controller.activeId.first { it == "session:session:one" } }
            if (ordinarySelected) assertEquals(ordinaryId, f.workspace.tabList.value.single().id)
            assertTrue(f.open())
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post && it.url.encodedPath.endsWith("/terminal") })
            assertFalse(engine.requests.any { it.method == HttpMethod.Delete })
        } } finally {
            releaseList.complete(Unit); releaseCreate.complete(Unit)
            scope.cancel(); ServerProtocolRegistry.clear()
        }
    }

    @Test fun failedSessionListNeverFallsBackOrCreatesAndConfirmationCannotCrossAnEpoch() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var fail = true
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            else -> if (fail) FixtureResponse("{}", 500) else FixtureResponse("""{"data":[${wire()}]}""")
        } }
        try { Fixture(scope, engine).use { f ->
            assertFalse(f.open())
            fail = false
            assertTrue(f.open())
            val key = withTimeout(5000) { f.controller.activeId.first { it != null } }!!
            val remove = f.controller.removalAction(key)
            f.target = f.target.copy(connection = 3) // disconnect/reconnect ABA, same connection and session
            f.controller.contextChanged()
            assertFalse(f.manager.state.value.visible)
            remove()
            f.controller.sendTo(key, "not sent")
            f.controller.resize(100, 30)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        } } finally { scope.cancel(); ServerProtocolRegistry.clear() }
    }

    @Test fun inFlightCapabilityCannotCreateAfterConfigurationOrLocationABA() = runBlocking {
        for (kind in listOf("configuration", "connection", "location")) {
            ServerProtocolRegistry.clear()
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val engine = FixtureEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                started.complete(Unit); release.await()
                FixtureResponse("""{"version":"2.2.5","capabilities":{"persistentPty":true}}""")
            }
            try { Fixture(scope, engine).use { f ->
                f.controller.open()
                withTimeout(5000) { started.await() }
                f.target = when (kind) {
                    "configuration" -> f.target.copy(configuration = 3)
                    "connection" -> f.target.copy(connection = 3)
                    else -> f.target.copy(location = 3)
                }
                release.complete(Unit)
                withTimeout(5000) { f.controller.openPhase.first { !it.busy } }
                assertTrue(f.manager.state.value.terminals.isEmpty())
                assertTrue(engine.requests.all { it.method == HttpMethod.Get })
            } } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }
}
