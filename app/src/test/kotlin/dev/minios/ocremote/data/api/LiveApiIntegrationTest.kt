package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.Session
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID

/** Opt-in integration tests. scripts/test-live-api.py supplies isolated, credential-free fixtures. */
class LiveApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun client() = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
        install(WebSockets)
        install(io.ktor.client.plugins.HttpTimeout) {
            requestTimeoutMillis = 120_000; socketTimeoutMillis = 120_000; connectTimeoutMillis = 10_000
        }
    }
    private fun facade(client: HttpClient, cacheDirectory: String): OpenCodeApi {
        val context = object : android.content.ContextWrapper(null) { override fun getCacheDir() = java.io.File(cacheDirectory) }
        val store = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.MutableStateFlow(androidx.datastore.preferences.core.emptyPreferences())
            override suspend fun updateData(transform: suspend (androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, dev.minios.ocremote.data.repository.SettingsRepository(store, json, context), MessageImageCache(context))
    }
    private fun connection(version: String): Pair<ServerConnection, String> {
        val base = System.getenv("OC_LIVE_${version}_URL")
        assumeTrue("Run scripts/test-live-api.py for disposable servers", base != null)
        requireNotNull(base)
        require(java.net.URI(base).host == "127.0.0.1")
        val directory = requireNotNull(System.getenv("OC_LIVE_${version}_PROJECT"))
        require(java.io.File(directory, ".oc-remote-api-fixture").readText().trim() == "disposable")
        return ServerConnection(base, System.getenv("OC_LIVE_${version}_AUTH")) to directory
    }

    @Test fun projectMetadataAndGitInitialization(): Unit = runBlocking {
        for (version in listOf("V1", "V2")) {
            val (conn, directory) = connection(version)
            client().use { client ->
                val api = facade(client, directory)
                val project = api.listProjects(conn).first { it.worktree == directory }
                val patch = projectMetadataPatch(project, "Fixture project", "fixture-icon", "blue", "")
                val updated = api.updateProjectMetadata(conn, project, patch)
                assertEquals("Fixture project", updated.name)
                assertEquals("fixture-icon", updated.icon!!["override"]!!.jsonPrimitive.content)
                assertEquals("Fixture project", api.listProjects(conn).first { it.id == project.id }.name)
                val markerless = java.nio.file.Files.createTempDirectory(requireNotNull(java.io.File(directory).parentFile).toPath(), "git-init-").toFile()
                api.initializeProjectGit(conn, markerless.absolutePath)
                assertTrue(java.io.File(markerless, ".git").isDirectory)
            }
        }
    }

    @Test fun pairingTokenAuthenticatesAndCodeIsSingleUse(): Unit = runBlocking {
        val (conn, directory) = connection("V2")
        client().use { client ->
            val v2 = OpenCodeV2Api(client, json)
            val issued = v2.payload(conn, "/api/pair", HttpMethod.Post).jsonObject
            val code = issued.getValue("code").jsonPrimitive.content
            assertTrue(issued.getValue("expires_in").jsonPrimitive.int > 0)
            val api = facade(client, directory)
            val paired = api.redeemPairingLink("${conn.baseUrl}/auth/connect/$code", "https://unused.example")
            val auth = "Basic " + java.util.Base64.getEncoder().encodeToString("opencode:${paired.password}".toByteArray())
            val authenticated = ServerConnection(paired.url, auth)
            assertTrue(v2.health(authenticated).healthy)
            assertTrue(v2.projects(authenticated).isNotEmpty())
            coroutineScope {
                val received = CompletableDeferred<Unit>()
                val stream = launch {
                    SseClient(client, json).connectToGlobalEvents(authenticated).collect {
                        if (it.event is dev.minios.ocremote.domain.model.SseEvent.ServerConnected) received.complete(Unit)
                    }
                }
                try { withTimeout(10_000) { received.await() } }
                finally { stream.cancelAndJoin() }
            }
            val bridge = v2.clientMcpSocket(authenticated, "pairing_fixture", directory)
            try {
                coroutineScope {
                    val initialized = CompletableDeferred<Unit>()
                    val job = launch { bridge.serve({ buildJsonObject { put("version", "fixture") } }, { initialized.complete(Unit) }) }
                    try { withTimeout(10_000) { initialized.await() } }
                    finally { job.cancelAndJoin() }
                }
            } finally { bridge.close() }
            try { api.redeemPairingLink(code, conn.baseUrl); fail("Code reused") }
            catch (e: PairingException) { assertEquals(PairingFailure.EXPIRED, e.reason) }
        }
    }

    @Test fun v1NewProviderCredentialAppearsWithoutDisposingTheSessionInstance(): Unit = runBlocking {
        val (conn, directory) = connection("V1")
        client().use { client ->
            val api = facade(client, directory)
            val initial = api.getProviders(conn, directory)
            check(initial.providers.none { it.id == "xai" }) { "Fixture already has xAI; refusing to overwrite auth" }
            val warmed = client.get("${conn.baseUrl}/config/providers") {
                header(HttpHeaders.Authorization, conn.authHeader!!)
                directoryHeader(directory)
                parameter("directory", directory)
            }
            assertTrue(warmed.status.isSuccess())
            assertFalse(json.decodeFromString<ProvidersResponse>(warmed.bodyAsText()).providers.any { it.id == "xai" })
            try {
                assertTrue(api.setProviderApiKey(conn, "xai", "fixture-invalid-do-not-use"))
                val refreshed = api.getProviders(conn, directory)
                assertTrue(refreshed.providers.any { it.id == "xai" && it.models.isNotEmpty() })
                assertTrue("Defaults must be limited to connected providers",
                    refreshed.default.keys.all { id -> refreshed.providers.any { it.id == id } })
            } finally {
                assertTrue(api.removeProviderAuth(conn, "xai"))
            }
        }
    }

    @Test fun v1ArchiveAndScopedCatalogAdapters(): Unit = runBlocking {
        val (conn, directory) = connection("V1")
        client().use { client ->
            val response = client.post("${conn.baseUrl}/session") {
                header(HttpHeaders.Authorization, conn.authHeader!!)
                directoryHeader(directory)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("title", "Kotlin adapter fixture") })
            }
            assertTrue(response.status.isSuccess())
            val session = json.decodeFromString<Session>(response.bodyAsText())
            try {
                val project = Project(id = session.projectId, worktree = directory)
                val workspaceApi = LegacyWorkspacesApi(client, json)
                assertTrue(workspaceApi.adapters(conn, directory, null).any { it.type == "worktree" })
                val workspace = workspaceApi.create(conn, directory, null, "wrk_fixture_${UUID.randomUUID().toString().replace("-", "")}", "worktree", null, null)
                try {
                    val api = facade(client, directory)
                    val paths = api.getServerPaths(conn, directory, workspace.id)
                    assertEquals(workspace.directory, paths.directory)
                    val newSession = api.createSession(conn, "Scoped fixture", directory = directory, workspaceId = workspace.id)
                    try { assertEquals(workspace.id, newSession.workspaceId) }
                    finally { assertTrue(api.deleteSession(conn, newSession.id)) }
                    val pty = api.createPty(conn, "Scoped PTY", paths.directory, directory, workspace.id)
                    try {
                        val socket = api.openPtySocket(conn, pty.id, directory = directory, workspaceId = workspace.id)
                        try {
                            coroutineScope {
                                val received = CompletableDeferred<Unit>()
                                val text = StringBuilder()
                                val reader = launch { socket.readLoop { chunk ->
                                    text.append(chunk); check(text.length < 1024 * 1024)
                                    if (text.contains("WORKSPACE_PTY_OK")) received.complete(Unit)
                                } }
                                try {
                                    assertTrue(api.updatePtySize(conn, pty.id, 100, 30, directory, workspace.id))
                                    socket.send("printf '%s%s\\n' WORKSPACE_ PTY_OK\r")
                                    withTimeout(10_000) { received.await() }
                                } finally { reader.cancelAndJoin() }
                            }
                        } finally { socket.close() }
                    } finally { assertTrue(api.removePty(conn, pty.id, directory, workspace.id)) }
                    assertTrue(workspaceApi.list(conn, directory, null).any { it.id == workspace.id })
                    workspaceApi.statuses(conn, directory, null)
                    workspaceApi.sync(conn, directory, null)
                    workspaceApi.warp(conn, directory, null, session.id, workspace.id, false)
                    val scoped = client.get("${conn.baseUrl}/session/${session.id}") {
                        header(HttpHeaders.Authorization, conn.authHeader!!); directoryHeader(directory)
                    }
                    assertEquals(workspace.id, json.decodeFromString<Session>(scoped.bodyAsText()).workspaceId)
                    val file = client.get("${conn.baseUrl}/file/content") {
                        header(HttpHeaders.Authorization, conn.authHeader!!); parameter("directory", directory)
                        parameter("workspace", workspace.id); parameter("path", "fixture.txt")
                    }
                    assertTrue(file.status.isSuccess())
                    assertTrue(file.bodyAsText().contains("OC Remote fixture"))
                    workspaceApi.warp(conn, directory, workspace.id, session.id, null, false)
                } finally { workspaceApi.remove(conn, directory, null, workspace.id) }
                val worktrees = WorktreeApi(client, json)
                val checkout = worktrees.create(conn, project, false, "kotlin-adapter")
                try {
                    java.io.File(directory, "fixture.txt").writeText("Transferred fixture change\n")
                    moveV1Session(client, conn, session.id, checkout.directory, moveChanges = true)
                    assertEquals("Transferred fixture change\n", java.io.File(checkout.directory, "fixture.txt").readText())
                    assertEquals("OC Remote fixture\n", java.io.File(directory, "fixture.txt").readText())
                    val moved = client.get("${conn.baseUrl}/session/${session.id}") {
                        header(HttpHeaders.Authorization, conn.authHeader!!); directoryHeader(checkout.directory)
                    }
                    assertEquals(checkout.directory, json.decodeFromString<Session>(moved.bodyAsText()).directory)
                    moveV1Session(client, conn, session.id, directory)
                } finally { worktrees.remove(conn, project, false, checkout.directory) }
                val archived = archiveV1Session(client, json, conn, session.id, directory, System.currentTimeMillis())
                assertTrue(archived.isArchived)
                assertTrue(listV1ArchivedSessions(client, json, conn).any { it.id == session.id })
                readV1Skills(client, json, conn, directory)
                readV1McpResources(client, json, conn, directory)
                v1ConsoleOrganizations(client, json, conn)
                assertEquals(dev.minios.ocremote.domain.model.SessionBackgroundResult.UNSUPPORTED,
                    backgroundV1Session(client, json, conn, session.id, directory))
                WorktreeApi(client, json).list(conn, Project(id = session.projectId, worktree = directory), false)
            } finally {
                assertTrue(client.delete("${conn.baseUrl}/session/${session.id}") {
                    header(HttpHeaders.Authorization, conn.authHeader!!); directoryHeader(directory)
                }.status.isSuccess())
            }
        }
    }

    @Test fun v2SessionFileAndInteractiveTerminalAdapters(): Unit = runBlocking {
        val (conn, directory) = connection("V2")
        client().use { client ->
            val api = OpenCodeV2Api(client, json)
            assertTrue(api.health(conn).healthy)
            assertTrue(api.vcsBranches(conn, directory).isNotEmpty())
            api.vcsReviewBase(conn, directory)
            api.vcsDiff(conn, directory, WorkspaceDiffMode.BRANCH, "HEAD")
            api.vcsDiff(conn, directory, WorkspaceDiffMode.COMMITTED, "HEAD")
            assertEquals(dev.minios.ocremote.domain.model.FeatureAvailability.AVAILABLE,
                api.featureAvailability(conn, dev.minios.ocremote.domain.model.ApiFeature.SCHEDULES, directory))
            assertEquals(dev.minios.ocremote.domain.model.FeatureAvailability.AVAILABLE,
                api.featureAvailability(conn, dev.minios.ocremote.domain.model.ApiFeature.ARTIFACTS, directory))
            assertEquals(true, api.persistentTerminalCapability(conn))
            val bridge = api.clientMcpSocket(conn, "oc_remote_kotlin_fixture", directory)
            try {
                coroutineScope {
                    val initialized = CompletableDeferred<Unit>()
                    val job = launch { bridge.serve({ buildJsonObject { put("version", "fixture") } }, { initialized.complete(Unit) }) }
                    try { withTimeout(10_000) { initialized.await() } }
                    finally { job.cancelAndJoin() }
                }
            } finally { bridge.close() }
            val session = api.createSession(conn, "Kotlin adapter fixture", null, directory)
            var terminalId: String? = null
            try {
                assertTrue(api.setSessionArchived(conn, session.id, true).isArchived)
                assertFalse(api.setSessionArchived(conn, session.id, false).isArchived)
                assertTrue(api.sessions(conn).any { it.id == session.id })
                val exported = ByteArrayOutputStream()
                api.exportToStream(conn, session.id, exported) { }
                val transfer = readSessionImport(json, exported.toByteArray().inputStream())
                try { api.importSession(conn, transfer, directory); fail("Duplicate session import accepted") }
                catch (e: OpenCodeHttpException) { assertEquals(409, e.statusCode) }
                val importedId = "ses_fixture_${UUID.randomUUID().toString().replace("-", "") }"
                val importCopy = JsonObject(transfer + ("info" to JsonObject(transfer.getValue("info").jsonObject + ("id" to JsonPrimitive(importedId)))))
                val imported = api.importSession(conn, importCopy, directory)
                try {
                    assertEquals(importedId, imported.id)
                    assertEquals(directory, api.session(conn, imported.id).directory)
                } finally { api.request(conn, "/api/session/${imported.id}", HttpMethod.Delete) }
                api.savedPermissions(conn, null); api.skills(conn, directory); api.plugins(conn, directory)
                api.mcpResources(conn, directory)
                val instruction = buildJsonObject { put("enabled", true); put("text", "Kotlin fixture") }
                api.putInstruction(conn, session.id, "fixture", instruction)
                assertEquals(instruction, api.instructions(conn, session.id).single { it.key == "fixture" }.value)
                api.removeInstruction(conn, session.id, "fixture")
                assertTrue(api.instructions(conn, session.id).none { it.key == "fixture" })
                api.references(conn, directory)
                api.sessionContext(conn, session.id)
                api.sessionGoal(conn, session.id, directory)
                api.sessionStatistics(conn, null, null, session.projectId.ifBlank { null }, "UTC")
                api.request(conn, "/api/session/${session.id}/background", HttpMethod.Post)
                val shellJob = api.createShellJob(conn, directory, session.id, "printf 'KOTLIN_JOB_OK\\n'")
                try {
                    withTimeout(10_000) { while (api.shellJob(conn, directory, shellJob.id).status == "running") delay(50) }
                    assertTrue(api.shellOutput(conn, directory, shellJob.id, 0).output.contains("KOTLIN_JOB_OK"))
                    assertTrue(api.shellJobs(conn, directory).all { it.status == "running" })
                } finally { api.removeShellJob(conn, directory, shellJob.id) }
                val scheduled = api.createSchedule(conn, session.id, buildJsonObject {
                    put("prompt", "Fixture only: never due during validation")
                    putJsonObject("when") { put("in", "1 hour"); put("tz", "UTC") }
                })
                try {
                    assertEquals(session.id, scheduled.sessionId)
                    assertEquals("paused", api.updateSchedule(conn, scheduled.id, true).status)
                    assertEquals("active", api.updateSchedule(conn, scheduled.id, false).status)
                    assertTrue(api.schedules(conn, session.id).any { it.id == scheduled.id })
                } finally { api.removeSchedule(conn, scheduled.id) }
                val artifactProvider = api.artifactProviders(conn, directory).first { "static" in it.capabilities }
                val artifact = api.saveArtifact(conn, directory, null, session.id, "Kotlin artifact", "index.html",
                    mapOf("index.html" to "<h1>First version</h1>"), artifactProvider.id)
                try {
                    assertTrue(api.artifacts(conn, directory, session.id).any { it.id == artifact.id })
                    assertEquals("<h1>First version</h1>", api.artifact(conn, directory, artifact.id).files["index.html"])
                    val updated = api.saveArtifact(conn, directory, artifact.id, session.id, "Updated artifact", "index.html",
                        mapOf("index.html" to "<h1>Second version</h1>"), artifact.provider)
                    assertEquals(artifact.id, updated.id)
                    assertEquals(artifact.url, updated.url)
                    val view = client.get("${conn.baseUrl}/api/experimental/artifacts/${artifact.id}/view/index.html") {
                        header(HttpHeaders.Authorization, conn.authHeader!!); directoryHeader(directory)
                    }
                    assertTrue(view.status.isSuccess())
                    assertTrue(view.bodyAsText().contains("Second version"))
                } finally { api.removeArtifact(conn, directory, artifact.id) }
                val bytes = "Kotlin streaming adapter 🌍".toByteArray()
                api.writeFile(conn, "adapter.txt", directory, bytes)
                api.watchFile(conn, "adapter.txt", directory)
                val output = ByteArrayOutputStream()
                api.downloadFile(conn, "adapter.txt", directory, output) { _, _ -> }
                assertArrayEquals(bytes, output.toByteArray())
                val terminal = api.createPersistentTerminal(conn, session.id, "Kotlin PTY", directory)
                terminalId = terminal.id
                assertEquals("Renamed fixture", api.renamePersistentTerminal(conn, terminal.id, "Renamed fixture").userTitle)
                assertNull(api.renamePersistentTerminal(conn, terminal.id, null).userTitle)
                val snapshot = api.persistentSnapshot(conn, terminal.id)
                assertNotNull(snapshot.checkpoint)
                val socket = api.persistentSocket(conn, snapshot.info, UUID.randomUUID().toString(), false)
                try {
                    withTimeout(20_000) {
                        var attached = false
                        while (true) {
                            val packet = socket.readEvent()
                            if (packet is PersistentTerminalSocket.Event.Control) {
                                if (packet.value["type"]?.jsonPrimitive?.content == "attached") {
                                    attached = persistentControlGranted(packet.value, socket.attachmentId, false)
                                }
                                if (packet.value["type"]?.jsonPrimitive?.content == "replay_complete") break
                            }
                            check(packet != null)
                        }
                        assertTrue(attached)
                        println("PTY attached and replay complete")
                        api.resizePersistentTerminal(conn, terminal.id, socket.attachmentId, 100, 30)
                        while (true) {
                            val packet = socket.readEvent()
                            if (packet is PersistentTerminalSocket.Event.Control && packet.value["type"]?.jsonPrimitive?.content == "resized") break
                            check(packet != null)
                        }
                        println("PTY resize confirmed")
                        socket.send(100, 30, "printf '%s%s\\n' KOTLIN_ PTY_OK\r")
                        val received = ByteArrayOutputStream()
                        while (!received.toString("UTF-8").contains("KOTLIN_PTY_OK")) {
                            val packet = socket.readEvent()
                            check(packet != null)
                            if (packet is PersistentTerminalSocket.Event.Output) received.write(packet.bytes)
                            check(received.size() < 1024 * 1024)
                        }
                        println("PTY input/output confirmed")
                    }
                    assertTrue(api.persistentRead(conn, session.id)!!.screen.text.contains("KOTLIN_PTY_OK"))
                } finally { socket.close() }
                assertNotNull(readV2SessionLog(client, json, conn, session.id, null))
            } finally {
                terminalId?.let { api.removePersistentTerminal(conn, it) }
                api.request(conn, "/api/session/${session.id}", HttpMethod.Delete)
                if (terminalId != null) api.request(conn, "/api/experimental/persistent-pty/shutdown", HttpMethod.Post)
            }
        }
    }

    @Test fun v2GlobalShellAndCredentialLifecycle(): Unit = runBlocking {
        val (conn, _) = connection("V2")
        client().use { client ->
            val api = OpenCodeV2Api(client, json)
            val shells = api.shellSettings(conn)
            val selected = shells.options.first { it.acceptable }.path
            val createdIds = mutableListOf<String>()
            try {
                api.setGlobalShell(conn, selected)
                withTimeout(10_000) {
                    while (api.shellSettings(conn).effectiveShell != selected) delay(100)
                }
                repeat(2) { number ->
                    val id = "cred_fixture_${UUID.randomUUID().toString().replace("-", "")}_$number"
                    api.request(conn, "/api/credential", HttpMethod.Post, buildJsonObject {
                        put("id", id); put("integrationID", "oc-remote-fixture"); put("label", "Fixture $number")
                        putJsonObject("value") { put("type", "key"); put("key", "LOCAL_FIXTURE_ONLY") }
                    })
                    createdIds += id
                }
                api.activateCredential(conn, createdIds.first())
                api.renameCredential(conn, createdIds.first(), "Renamed account")
                val entries = api.credentials(conn).filter { it.id in createdIds }
                assertEquals(2, entries.size)
                assertEquals("Renamed account", entries.single { it.active }.label)
                assertEquals(createdIds.first(), entries.single { it.active }.id)
            } finally {
                createdIds.forEach { api.removeCredential(conn, it) }
                api.setGlobalShell(conn, null)
            }
            assertTrue(api.credentials(conn).none { it.id in createdIds })
        }
    }

    @Test fun v2LiveLogReplayToFollowBoundary(): Unit = runBlocking {
        val (conn, directory) = connection("V2")
        client().use { client ->
            val api = OpenCodeV2Api(client, json)
            val session = api.createSession(conn, "Log fixture", null, directory)
            try {
                val history = readV2SessionLog(client, json, conn, session.id, null)
                coroutineScope {
                    val synced = CompletableDeferred<Unit>()
                    val renamed = CompletableDeferred<Unit>()
                    val job = launch {
                        followV2SessionLog(client, json, conn, session.id, history.next) { update ->
                            if (update.synced) synced.complete(Unit)
                            if (update.entry?.type == "session.renamed") renamed.complete(Unit)
                        }
                    }
                    try {
                        withTimeout(10_000) { synced.await() }
                        // 2.2.4 has been independently reproduced returning only watermarks,
                        // including for a freshly created session. Automatically retry this
                        // end-to-end assertion when a server starts exposing readable events.
                        assumeTrue("Server log exposes watermarks but no readable created event (KNOWN_ISSUES.md)", history.entries.isNotEmpty())
                        assertEquals("Follow fixture", api.updateSession(conn, session.id, "Follow fixture").title)
                        withTimeout(10_000) { renamed.await() }
                    } finally { job.cancelAndJoin() }
                }
            } finally { api.request(conn, "/api/session/${session.id}", HttpMethod.Delete) }
        }
    }
}
