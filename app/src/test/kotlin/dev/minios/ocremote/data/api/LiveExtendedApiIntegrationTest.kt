package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.ui.screens.files.WorkspacePatchController
import dev.minios.ocremote.ui.screens.files.WorkspacePatchError
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Opt-in, zero-provider-request R7 checks. Only scripts/test-live-api.py's disposable servers are accepted.
 * These are JVM adapter/controller checks, not Android SAF/UI or provider-backed generation checks.
 */
class LiveExtendedApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    private data class Fixture(val connection: ServerConnection, val project: Path) {
        fun validate() {
            require(Files.isDirectory(project, NOFOLLOW_LINKS))
            val marker = project.resolve(".oc-remote-api-fixture")
            require(Files.isRegularFile(marker, NOFOLLOW_LINKS) && marker.toFile().readText().trim() == "disposable")
        }
    }

    private fun fixture(version: String): Fixture {
        val url = System.getenv("OC_LIVE_${version}_URL")
        assumeTrue("Run scripts/test-live-api.py with disposable V1 1.19.5 / V2 2.2.5", url != null)
        val uri = URI(requireNotNull(url))
        require(uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port > 0 &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && uri.path.isNullOrEmpty())
        val project = Paths.get(requireNotNull(System.getenv("OC_LIVE_${version}_PROJECT")))
        require(project.isAbsolute && project.normalize() == project && project.toRealPath() == project)
        return Fixture(ServerConnection(url, requireNotNull(System.getenv("OC_LIVE_${version}_AUTH"))), project)
            .also { it.validate() }
    }

    private suspend fun live(version: String, block: suspend (Fixture, HttpClient) -> Unit) {
        val fixture = fixture(version) // Assumption precedes clients, files, processes and listeners.
        HttpClient(OkHttp) {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                socketTimeoutMillis = 30_000
                connectTimeoutMillis = 5_000
            }
        }.use { client ->
            val path = if (version == "V1") "/global/health" else "/api/info"
            val response = client.get(fixture.connection.baseUrl + path) {
                header(HttpHeaders.Authorization, fixture.connection.authHeader!!)
            }
            assertTrue(response.status.isSuccess())
            assertEquals(if (version == "V1") "1.19.5" else "2.2.5",
                json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("version").jsonPrimitive.content)
            block(fixture, client)
        }
    }

    @Test fun v1DiagnosticIdsLspAndFormatterReadActualCatalogs(): Unit = runBlocking {
        live("V1") { fixture, client ->
            val api = LegacyDiagnosticsApi(client, json)
            val directory = fixture.project.toString()
            val ids = api.toolIds(fixture.connection, directory, null)
            assertTrue("The built-in tool ID catalog must not be empty", ids.isNotEmpty())
            assertEquals(ids.size, ids.toSet().size)
            assertTrue(ids.all { it.isNotBlank() && it.length <= 1024 })
            // No file is opened through a tool: an empty list is valid, not evidence of a running LSP.
            val lsp = api.lsp(fixture.connection, directory, null)
            assertTrue(lsp.all { it.id.isNotBlank() && it.name.isNotBlank() && it.status.isNotBlank() })
            // V1 format/index.ts:118–128 leaves the registry empty when cfg.formatter is falsey;
            // Format.status (174–185) then returns []. The real adapter requires HTTP success and
            // validates the array/wire types even when empty. This read does not invoke Format.file.
            val formatters = api.formatters(fixture.connection, directory, null)
            assertEquals(formatters.size, formatters.map { it.name }.toSet().size)
            assertTrue(formatters.all { it.name.isNotBlank() && it.extensions.all(String::isNotBlank) })
            // Model-specific schemas are deliberately separate: these reads do not select a provider/model.
        }
    }

    @Test fun v1RawPatchExportsImportsAndAppliesOnlyExplicitlyToOwnSiblingRepo(): Unit = runBlocking {
        live("V1") { fixture, client ->
            OwnedDirectories(fixture).use { owned ->
                val source = owned.repo("source")
                val target = owned.repo("target")
                val baseline = owned.read(target, "fixture.txt")
                val changed = "New content — тест\n" + (1..1600).joinToString("") { "line $it: λ payload\n" }
                owned.write(source, "fixture.txt", changed)
                owned.write(source, "added.txt", "Untracked Unicode: привет\n")
                val api = LegacyPatchApi(client, json)
                val raw = api.raw(fixture.connection, source.toString(), null)
                assertTrue(raw.contains("diff --git") && raw.contains("added.txt") && raw.contains("λ payload"))
                assertTrue(raw.length > 16_384 && raw.toByteArray().size < MAX_WORKSPACE_PATCH_BYTES)
                var applies = 0
                var refreshes = 0
                coroutineScope {
                    val controller = WorkspacePatchController(this, { true }, { 1L },
                        { api.raw(fixture.connection, source.toString(), null) }, { patch ->
                            owned.validateDirectory(target)
                            applies++
                            api.apply(fixture.connection, target.toString(), null, patch)
                        }, { refreshes++ }, canOpen = { true })
                    try {
                        controller.open()
                        controller.loadRaw()
                        controller.settled()
                        assertEquals(raw.take(16_384), controller.state.value.preview)
                        assertTrue(controller.state.value.previewTruncated)
                        val exported = ByteArrayOutputStream()
                        controller.exportPatch(requireNotNull(controller.prepareExport())) { exported }
                        assertTrue(controller.settled().exported)
                        assertArrayEquals(raw.toByteArray(Charsets.UTF_8), exported.toByteArray())
                        controller.importPatch(requireNotNull(controller.prepareImport())) { exported.toByteArray().inputStream() }
                        controller.settled()
                        assertEquals(raw, controller.entireDraft())
                        controller.close()
                        controller.open()
                        assertEquals(0, applies)
                        assertEquals(baseline, owned.read(target, "fixture.txt"))
                        assertFalse(Files.exists(target.resolve("added.txt")))
                        controller.applyDraft()
                        assertTrue(controller.settled().applied)
                        assertEquals(1, applies)
                        assertEquals(1, refreshes)
                        assertEquals(changed, owned.read(target, "fixture.txt"))
                        assertEquals("Untracked Unicode: привет\n", owned.read(target, "added.txt"))
                        assertEquals(changed, owned.read(source, "fixture.txt"))
                        controller.applyDraft()
                        controller.loadRaw()
                        controller.settled()
                        controller.close()
                        controller.open()
                        controller.applyDraft()
                        assertEquals("Acknowledged mutation must not repeat after reads/reopen", 1, applies)
                    } finally { controller.close() }
                }
            }
        }
    }

    @Test fun v1ApplyNonGitAndNotCleanErrorsRetainImportedDraftWithoutAutomaticRetry(): Unit = runBlocking {
        live("V1") { fixture, client ->
            OwnedDirectories(fixture).use { owned ->
                val source = owned.repo("source")
                owned.write(source, "fixture.txt", "Patched content\n")
                val api = LegacyPatchApi(client, json)
                val patch = api.raw(fixture.connection, source.toString(), null)
                assertTrue(patch.isNotBlank())
                val nonGit = owned.directory("non-git")
                owned.write(nonGit, "fixture.txt", "Non-git content\n")
                val conflict = owned.repo("conflict")
                owned.write(conflict, "fixture.txt", "Conflicting content\n")
                for ((target, expected) in listOf(nonGit to WorkspacePatchError.NON_GIT,
                    conflict to WorkspacePatchError.NOT_CLEAN)) {
                    val before = owned.read(target, "fixture.txt")
                    var applies = 0
                    coroutineScope {
                        val controller = WorkspacePatchController(this, { true }, { 1L },
                            { api.raw(fixture.connection, target.toString(), null) }, { draft ->
                                owned.validateDirectory(target)
                                applies++
                                api.apply(fixture.connection, target.toString(), null, draft)
                            }, { fail("Failed patch must not trigger an acknowledged-write refresh") }, canOpen = { true })
                        try {
                            controller.open()
                            controller.importPatch(requireNotNull(controller.prepareImport())) { patch.byteInputStream() }
                            controller.settled()
                            controller.editPage(controller.state.value.draftPage)
                            controller.loadRaw()
                            controller.settled()
                            controller.close()
                            controller.open()
                            assertEquals(0, applies)
                            assertEquals(before, owned.read(target, "fixture.txt"))
                            controller.applyDraft()
                            assertEquals(expected, controller.settled().error)
                            assertEquals(patch, controller.entireDraft())
                            assertEquals(before, owned.read(target, "fixture.txt"))
                            controller.close()
                            controller.open()
                            controller.loadRaw()
                            controller.settled()
                            assertEquals(patch, controller.entireDraft())
                            assertEquals(1, applies)
                            assertFalse(controller.state.value.applied)
                        } finally { controller.close() }
                    }
                }
            }
        }
    }

    @Test fun v1ActualOversizedRawDiffAndOversizedApplyInputAreRejected(): Unit = runBlocking {
        live("V1") { fixture, client ->
            OwnedDirectories(fixture).use { owned ->
                val source = owned.repo("large-source")
                // Ordinary text, not a binary diff; the actual HTTP response exceeds the adapter's 2 MiB cap.
                val large = "bounded line λ\n".repeat(MAX_WORKSPACE_PATCH_BYTES / 8)
                owned.write(source, "fixture.txt", large)
                val api = LegacyPatchApi(client, json)
                expectFailure<PatchSizeException> { api.raw(fixture.connection, source.toString(), null) }
                owned.validateDirectory(source)
                expectFailure<PatchSizeException> { api.apply(fixture.connection, source.toString(), null, large) }
                coroutineScope {
                    var applies = 0
                    val controller = WorkspacePatchController(this, { true }, { 1L },
                        { api.raw(fixture.connection, source.toString(), null) }, { draft ->
                            owned.validateDirectory(source)
                            applies++
                            api.apply(fixture.connection, source.toString(), null, draft)
                        }, {}, canOpen = { true })
                    try {
                        controller.open()
                        controller.editPage("Retained local draft")
                        controller.importPatch(requireNotNull(controller.prepareImport())) { large.byteInputStream() }
                        assertEquals(WorkspacePatchError.SIZE, controller.settled().error)
                        assertEquals("Retained local draft", controller.entireDraft())
                        assertEquals(0, applies)
                    } finally { controller.close() }
                }
                assertEquals(large, owned.read(source, "fixture.txt"))
            }
        }
    }

    @Test fun v2ArchivedInclusiveListAndCanonicalMetadataRoundTripRestoreOwnProject(): Unit = runBlocking {
        live("V2") { fixture, client ->
            OwnedDirectories(fixture).use { owned ->
                val directory = owned.repo("metadata")
                val canonical = owned.directory("canonical")
                val api = OpenCodeV2Api(client, json)
                val management = ProjectManagementApi(client, json)
                val original = api.currentProject(fixture.connection, directory.toString())
                assertEquals(directory.toString(), original.worktree)
                assertNotEquals("Must not mutate the runner's shared project", api.projectIdAt(fixture.connection,
                    fixture.project.toString()), original.id)
                val patch = projectMetadataPatch(original, "Extended fixture", "🧪", "blue",
                    "printf 'not executed by this test'", canonical.toString())
                try {
                    owned.validateDirectory(directory)
                    owned.validateDirectory(canonical)
                    val updated = management.update(fixture.connection, original, patch, v2 = true)
                    assertMetadata(updated, canonical.toString(), "Extended fixture", "🧪", "blue",
                        "printf 'not executed by this test'")
                    val normal = api.projects(fixture.connection)
                    val inclusive = api.projects(fixture.connection, archived = true)
                    assertTrue(normal.none(Project::isArchived))
                    assertTrue(inclusive.map { it.id }.containsAll(normal.map { it.id }))
                    val readBack = inclusive.single { it.id == original.id }
                    assertEquals(normal.single { it.id == original.id }, readBack)
                    assertMetadata(readBack, canonical.toString(), "Extended fixture", "🧪", "blue",
                        "printf 'not executed by this test'")
                    assertEquals(original.id, api.projectIdAt(fixture.connection, directory.toString()))
                    assertEquals(canonical.toString(), api.currentProject(fixture.connection, directory.toString()).worktree)
                    // /api/location describes the operation checkout, not a mutable Project.Info snapshot.
                    assertEquals(directory.toString(), api.paths(fixture.connection, directory.toString()).directory)
                    assertEquals("Base ${owned.token}\n", owned.read(directory, "fixture.txt"))
                } finally {
                    // Restore even after an assertion failure, without relying on the currently edited canonical.
                    owned.validateDirectory(directory)
                    owned.validateDirectory(canonical)
                    management.update(fixture.connection, original, buildJsonObject {
                        put("canonical", original.worktree)
                        put("name", original.name.orEmpty())
                        put("icon", buildJsonObject {
                            put("override", original.icon?.get("override")?.jsonPrimitive?.contentOrNull.orEmpty())
                            put("color", original.icon?.get("color")?.jsonPrimitive?.contentOrNull.orEmpty())
                        })
                        put("commands", buildJsonObject {
                            put("start", original.commands?.get("start")?.jsonPrimitive?.contentOrNull.orEmpty())
                        })
                    }, v2 = true)
                    val restored = api.projects(fixture.connection, archived = true).single { it.id == original.id }
                    assertEquals(original.worktree, restored.worktree)
                    assertEquals(original.name, restored.name)
                    assertEquals(original.icon, restored.icon)
                    assertEquals(original.commands, restored.commands)
                }
                // No public project archive mutation exists; this covers inclusive reads, not a seeded archived row.
            }
        }
    }

    @Test fun v2ExplicitTypedCatalogsAndSignedOutWebSearchProvidersAreReadOnly(): Unit = runBlocking {
        live("V2") { fixture, client ->
            assertTrue("This catalog check requires the runner's signed-out server",
                OpenCodeV2Api(client, json).credentials(fixture.connection).isEmpty())
            val models = TypedModelsApi(client, json)
            val types = RequestedModelType.entries.toSet()
            val combined = models.list(fixture.connection, types, fixture.project.toString())
            val separate = types.flatMap { type ->
                models.list(fixture.connection, setOf(type), fixture.project.toString()).also { catalog ->
                    assertTrue("Server ignored explicit type ${type.value}", catalog.all { it.type == type.value })
                }
            }
            assertTrue("The disposable server should expose its built-in chat catalog", combined.any { it.type == "chat" })
            assertTrue(combined.all { model -> model.type in types.map { it.value } && model.id.isNotBlank() &&
                model.modelId.isNotBlank() && model.providerId.isNotBlank() })
            assertEquals(combined.size, combined.map { it.id }.toSet().size)
            assertEquals(separate.size, separate.map { it.id }.toSet().size)
            assertEquals(separate.associateBy { it.id }, combined.associateBy { it.id })
            // Image/decision lists may be empty while signed out. No model is executed, including free chat models.
            val providers = WebSearchApi(client, json).providers(fixture.connection, fixture.project.toString())
            assertEquals(providers.size, providers.map { it.id }.toSet().size)
            assertTrue(providers.all { it.id.isNotBlank() && it.name.isNotBlank() })
            // An empty provider list is valid here; a search POST would use an external service and is not made.
        }
    }

    @Test fun v2LocalWellKnownRejectsAuthlessManifestAndDiscoversDeclaredMethodWithoutAuthentication(): Unit = runBlocking {
        live("V2") { fixture, client ->
            fixture.validate()
            ManifestEndpoint().use { listener ->
                val origin = listener.url
                val api = IntegrationSourcesApi(OpenCodeV2Api(client, json))
                val rejected = "$origin/authless"
                val declared = "$origin/declared"
                val before = api.list(fixture.connection, fixture.project.toString())
                assertFalse(before.any { it.id == rejected || it.id == declared })
                val error = expectFailure<OpenCodeHttpException> {
                    fixture.validate()
                    api.add(fixture.connection, rejected, fixture.project.toString())
                }
                assertEquals(400, error.statusCode)
                assertEquals("well_known_discovery", error.kind)
                assertFalse(api.list(fixture.connection, fixture.project.toString()).any { it.id == rejected })
                fixture.validate()
                api.add(fixture.connection, declared, fixture.project.toString())
                val discovered = api.list(fixture.connection, fixture.project.toString()).single { it.id == declared }
                assertEquals("127.0.0.1", discovered.name)
                assertTrue(discovered.connectionTypes.isEmpty())
                val method = discovered.methods.single { it.id == "login" }
                assertEquals("command", method.type)
                val readBack = api.methods(fixture.connection, declared, fixture.project.toString())
                assertEquals(declared, readBack.integrationId)
                assertEquals(discovered.methods, readBack.methods)
                // Idempotent source persistence, not authentication. Sources have no public DELETE;
                // the runner removes this server's isolated database after the suite.
                fixture.validate()
                api.add(fixture.connection, declared, fixture.project.toString())
                assertEquals(1, api.list(fixture.connection, fixture.project.toString()).count { it.id == declared })
                assertTrue(listener.requests.any { it.first == "/authless/.well-known/opencode" })
                assertTrue(listener.requests.any { it.first == "/declared/.well-known/opencode" })
                assertTrue("Server credentials must not be forwarded to the manifest host", listener.requests.all { it.second == null })
                assertTrue(listener.requests.all { it.first in setOf("/authless/.well-known/opencode", "/declared/.well-known/opencode") })
            }
        }
    }

    @Test fun v2SessionContextTextGenerationIsExplicitlyDeferredWithoutProviderNetwork(): Unit = runBlocking {
        fixture("V2")
        assumeTrue("Separate provider-backed check required: verify a currently free model, session-context text, " +
            "and unchanged history. R7's local-only suite makes no generation/model/provider requests.", false)
    }

    private suspend fun WorkspacePatchController.settled() = withTimeout(30_000) { state.first { !it.busy } }

    private fun WorkspacePatchController.entireDraft(): String {
        while (state.value.draftOffset > 0) previousPage()
        return buildString {
            while (true) {
                append(state.value.draftPage)
                if (!state.value.hasNextPage) break
                nextPage()
            }
        }
    }

    private fun assertMetadata(project: Project, canonical: String, name: String, icon: String, color: String, start: String) {
        assertEquals(canonical, project.worktree)
        assertEquals(name, project.name)
        assertEquals(icon, project.icon?.get("override")?.jsonPrimitive?.content)
        assertEquals(color, project.icon?.get("color")?.jsonPrimitive?.content)
        assertEquals(start, project.commands?.get("start")?.jsonPrimitive?.content)
    }

    private suspend inline fun <reified T : Throwable> expectFailure(block: suspend () -> Any?): T {
        try { block() } catch (error: Throwable) {
            if (error is T) return error
            throw error
        }
        throw AssertionError("Expected ${T::class.java.simpleName}")
    }

    /** Minimal HTTP/1 fixture using APIs exposed by Android's unit-test compilation bootclasspath. */
    private class ManifestEndpoint : Closeable {
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        private val lock = Any()
        @Volatile private var closed = false
        @Volatile private var failure: Throwable? = null
        private var active: Socket? = null // Guarded by lock, including acceptance during shutdown.
        val url = "http://127.0.0.1:${server.localPort}"
        val requests = CopyOnWriteArrayList<Pair<String, String?>>()

        init {
            executor.submit {
                try {
                    while (!closed) {
                        server.accept().use { socket ->
                            synchronized(lock) {
                                if (closed) return@submit
                                active = socket
                            }
                            try { respond(socket) }
                            finally { synchronized(lock) { active = null } }
                        }
                    }
                } catch (error: Throwable) {
                    if (!(closed && error is SocketException)) failure = error
                }
            }
        }

        private fun respond(socket: Socket) {
            val input = BufferedInputStream(socket.getInputStream())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var bytesRead = 0
            fun byte(): Int {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Manifest request deadline exceeded" }
                require(bytesRead++ < 16_384) { "Manifest request headers exceed limit" }
                socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1, 1000).toInt()
                return input.read().also { require(it >= 0) { "Incomplete manifest request" } }
            }
            fun line(): String {
                val value = StringBuilder()
                while (true) {
                    val next = byte()
                    if (next == 13) {
                        require(byte() == 10) { "Expected HTTP CRLF" }
                        return value.toString()
                    }
                    require((next in 32..126 || next == 9) && value.length < 4096)
                    value.append(next.toChar())
                }
            }
            val request = line().split(' ')
            require(request.size == 3 && request[0] == "GET" && request[2] in setOf("HTTP/1.0", "HTTP/1.1"))
            val headers = mutableMapOf<String, String>()
            while (true) {
                val header = line()
                if (header.isEmpty()) break
                val colon = header.indexOf(':')
                require(colon > 0 && headers.size < 64)
                val name = header.substring(0, colon).lowercase(Locale.ROOT)
                require(name.matches(Regex("[a-z0-9-]+")) && name !in headers)
                headers[name] = header.substring(colon + 1).trim()
            }
            require(headers["host"] == "127.0.0.1:${server.localPort}")
            require("transfer-encoding" !in headers &&
                (headers["content-length"] == null || headers["content-length"] == "0"))
            require(requests.size < 32) { "Too many manifest requests" }
            val path = request[1]
            requests += path to headers["authorization"]
            // WellKnown.add requires manifest.auth (core/src/wellknown.ts:176). This is metadata only:
            // no login/connect endpoint is invoked; the declared command has no executable to run.
            val manifest = when (path) {
                "/authless/.well-known/opencode" -> "{\"config\":{}}"
                "/declared/.well-known/opencode" ->
                    "{\"auth\":{\"command\":[],\"env\":\"OC_REMOTE_UNUSED_FIXTURE_AUTH\"},\"config\":{}}"
                else -> null
            }
            val body = (manifest ?: "{}").toByteArray(Charsets.UTF_8)
            val status = if (manifest != null) "200 OK" else "404 Not Found"
            val response = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(response.toByteArray(Charsets.US_ASCII))
                write(body)
                flush()
            }
        }

        override fun close() {
            try {
                synchronized(lock) {
                    closed = true
                    try { server.close() } finally { active?.close() }
                }
            } finally {
                executor.shutdown()
                if (!executor.awaitTermination(6, TimeUnit.SECONDS)) {
                    executor.shutdownNow()
                    throw AssertionError("Manifest endpoint did not stop")
                }
            }
            failure?.let { throw AssertionError("Manifest endpoint failed", it) }
        }
    }

    /** New sibling repositories, never reset/clean/write the runner project or a shared worktree. */
    private class OwnedDirectories(private val fixture: Fixture) : Closeable {
        val token = UUID.randomUUID().toString()
        private val root: Path
        private val marker = ".oc-remote-extended-fixture"

        init {
            fixture.validate()
            val parent = fixture.project.parent
            // In particular the non-git negative case must not resolve to an enclosing developer repository.
            var ancestor: Path? = parent
            while (ancestor != null) {
                require(!Files.exists(ancestor.resolve(".git")) && !Files.exists(ancestor.resolve(".hg")))
                ancestor = ancestor.parent
            }
            root = Files.createTempDirectory(parent, "extended-api-")
            require(root.parent == parent && root.toRealPath() == root)
            root.resolve(marker).toFile().writeText(token) // Bootstrap only a freshly created, exclusively owned dir.
        }

        private fun validate() {
            fixture.validate()
            require(root.toRealPath() == root && root.parent == fixture.project.parent)
            require(Files.isRegularFile(root.resolve(marker), NOFOLLOW_LINKS) && root.resolve(marker).toFile().readText() == token)
        }

        fun validateDirectory(directory: Path) {
            validate()
            require(directory.parent == root && directory.toRealPath() == directory)
            require(Files.isRegularFile(directory.resolve(marker), NOFOLLOW_LINKS) && directory.resolve(marker).toFile().readText() == token)
        }

        fun directory(name: String): Path {
            validate()
            require(name.matches(Regex("[a-z-]+")))
            val directory = Files.createDirectory(root.resolve(name))
            directory.resolve(marker).toFile().writeText(token)
            return directory
        }

        fun repo(name: String): Path = directory(name).also { directory ->
            write(directory, "fixture.txt", "Base $token\n")
            git(directory, "init", "-q")
            git(directory, "add", "fixture.txt", marker)
            git(directory, "commit", "-qm", "Own extended fixture $token")
        }

        fun write(directory: Path, name: String, text: String) {
            validateDirectory(directory)
            require(name in setOf("fixture.txt", "added.txt"))
            require(!Files.isSymbolicLink(directory.resolve(name)))
            directory.resolve(name).toFile().writeText(text)
        }

        fun read(directory: Path, name: String): String {
            validateDirectory(directory)
            require(name in setOf("fixture.txt", "added.txt"))
            require(Files.isRegularFile(directory.resolve(name), NOFOLLOW_LINKS))
            return directory.resolve(name).toFile().readText()
        }

        private fun git(directory: Path, vararg arguments: String) {
            validateDirectory(directory)
            val builder = ProcessBuilder(listOf("git", "-c", "core.hooksPath=/dev/null", "-c", "init.templateDir=",
                "-c", "user.name=Extended API Fixture", "-c", "user.email=fixture@localhost") + arguments)
                .directory(directory.toFile()).redirectErrorStream(true)
            builder.environment().apply {
                keys.filter { it.startsWith("GIT_") }.toList().forEach { remove(it) }
                put("GIT_CONFIG_NOSYSTEM", "1")
                put("GIT_CONFIG_GLOBAL", "/dev/null")
                put("GIT_TERMINAL_PROMPT", "0")
            }
            val process = builder.start()
            try {
                check(process.waitFor(10, TimeUnit.SECONDS)) { "Own fixture git command timed out" }
                check(process.exitValue() == 0) { "Own fixture git command failed" }
            } finally {
                if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
                process.inputStream.close()
                process.outputStream.close()
            }
        }

        override fun close() {
            validate()
            // Files.walk does not follow symlinks. Only this helper's marker-validated UUID root is removed.
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }
}
