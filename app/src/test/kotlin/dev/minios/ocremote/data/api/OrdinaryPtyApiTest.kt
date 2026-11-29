package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.decodeURLPart
import io.ktor.http.headersOf
import io.ktor.util.InternalAPI
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OrdinaryPtyApiTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val ptyId = "pty_1"
    private val directory = "/work tree"

    @Before fun clearRegistryBefore() = ServerProtocolRegistry.clear()
    @After fun clearRegistryAfter() = ServerProtocolRegistry.clear()

    @Test
    fun `scoped status and removal distinguish absent from failure on V1 and V2`() = runBlocking {
        for (modern in listOf(false, true)) {
            val fixture = ProtocolFixture(modern)
            var status = 200
            var returnedId = ptyId
            val engine = FixtureEngine { request ->
                fixture.probe(request) ?: run {
                    assertEquals("${fixture.path}/$ptyId", request.url.encodedPath)
                    fixture.assertScope(request, authenticated = true)
                    val body = when {
                        status >= 400 -> """{"_tag":"PtyError"}"""
                        request.method == HttpMethod.Delete -> if (modern) "" else "true"
                        else -> {
                            assertEquals(HttpMethod.Get, request.method)
                            val info = """{"id":"$returnedId","title":"Tab","command":"sh","args":[],"cwd":"/work tree","status":"exited","pid":42}"""
                            if (modern) """{"data":$info}""" else info
                        }
                    }
                    FixtureResponse(body, if (modern && request.method == HttpMethod.Delete && status == 200) 204 else status)
                }
            }
            fixtureClient(engine, json).use { client ->
                val api = api(client)
                assertEquals("exited", api.getPty(fixture.conn, ptyId, directory, fixture.workspace)?.status)
                returnedId = "pty_wrong"
                assertTrue(runCatching { api.getPty(fixture.conn, ptyId, directory, fixture.workspace) }.isFailure)
                assertTrue(api.removePty(fixture.conn, ptyId, directory, fixture.workspace))

                status = 404
                assertNull(api.getPty(fixture.conn, ptyId, directory, fixture.workspace))
                assertFalse(api.removePty(fixture.conn, ptyId, directory, fixture.workspace))

                for (errorStatus in listOf(403, 500)) {
                    status = errorStatus
                    val readError = runCatching { api.getPty(fixture.conn, ptyId, directory, fixture.workspace) }.exceptionOrNull()
                    val deleteError = runCatching { api.removePty(fixture.conn, ptyId, directory, fixture.workspace) }.exceptionOrNull()
                    assertEquals(errorStatus, (readError as? OpenCodeHttpException)?.statusCode)
                    assertEquals(errorStatus, (deleteError as? OpenCodeHttpException)?.statusCode)
                }
                status = 401
                val error = runCatching { api.removePty(fixture.conn, ptyId, directory, fixture.workspace) }.exceptionOrNull()
                assertTrue(error is ServerAuthenticationException)
            }
        }
    }

    @Test
    fun `ticketed V1 and V2 upgrades send the full Long cursor and preserve scope`() = runBlocking {
        for (modern in listOf(false, true)) {
            val fixture = ProtocolFixture(modern)
            var expectedCursor: String? = "4294967331"
            var upgrades = 0
            val engine = SocketFixtureEngine { request ->
                fixture.probe(request) ?: when (request.url.encodedPath) {
                    "${fixture.path}/$ptyId/connect-token" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        assertEquals("1", request.headers["x-opencode-ticket"])
                        fixture.assertScope(request, authenticated = true)
                        val token = """{"ticket":"one-use","expires_in":30}"""
                        FixtureResponse(if (modern) """{"data":$token}""" else token)
                    }
                    "${fixture.path}/$ptyId/connect" -> {
                        fixture.assertScope(request, authenticated = true)
                        assertEquals(URLProtocol.WSS, request.url.protocol)
                        assertEquals(expectedCursor, request.url.parameters["cursor"])
                        assertEquals("one-use", request.url.parameters["ticket"])
                        assertNull(request.url.parameters["auth_token"])
                        upgrades++
                        PtyFixtureSession(reason = CloseReason(4404.toShort(), "session exited")).also { it.outgoing.close() }
                    }
                    else -> error("Unexpected path: ${request.url.encodedPath}")
                }
            }
            try {
                HttpClient(engine) { install(WebSockets) }.use { client ->
                    withTimeout(5_000) {
                        val api = api(client)
                        val socket = api.openPtySocket(fixture.conn, ptyId, 4_294_967_331L, directory, fixture.workspace)
                        assertEquals(4404, socket.readLoop(onText = {}, onCursor = {})?.code?.toInt())
                        expectedCursor = "-1"
                        api.openPtySocket(fixture.conn, ptyId, directory = directory, workspaceId = fixture.workspace)
                        expectedCursor = "42"
                        val legacyCursor = 42
                        api.openPtySocket(fixture.conn, ptyId, legacyCursor, directory, fixture.workspace)
                        expectedCursor = null
                        api.openPtySocket(fixture.conn, ptyId, null, directory, fixture.workspace)
                        assertEquals(4, upgrades)
                    }
                }
            } finally {
                engine.close()
            }
        }
    }

    @Test
    fun `V1 without a ticket endpoint keeps the authenticated upgrade`() = runBlocking {
        for (unsupportedStatus in listOf(404, 405)) {
            val fixture = ProtocolFixture(modern = false)
            var upgrades = 0
            val engine = SocketFixtureEngine { request ->
                fixture.probe(request) ?: when (request.url.encodedPath) {
                    "${fixture.path}/$ptyId/connect-token" -> {
                        fixture.assertScope(request, authenticated = true)
                        FixtureResponse(status = unsupportedStatus)
                    }
                    "${fixture.path}/$ptyId/connect" -> {
                        fixture.assertScope(request, authenticated = true)
                        assertNull(request.url.parameters["ticket"])
                        assertNull(request.url.parameters["auth_token"])
                        upgrades++
                        PtyFixtureSession(reason = CloseReason(1000.toShort(), "closed")).also { it.outgoing.close() }
                    }
                    else -> error("Unexpected legacy PTY fixture path")
                }
            }
            try {
                HttpClient(engine) { install(WebSockets) }.use { client ->
                    withTimeout(5_000) {
                        val socket = api(client).openPtySocket(fixture.conn, ptyId, directory = directory, workspaceId = fixture.workspace)
                        assertEquals(1000, socket.readLoop(onText = {}, onCursor = {})?.code?.toInt())
                        assertEquals(1, upgrades)
                    }
                }
            } finally {
                engine.close()
            }
        }
    }

    @Test
    fun `real OkHttp V1 handshake reports numeric status without forwarding redirect or peer details`() = runBlocking {
        for ((status, lookupStatus) in listOf(401 to null, 308 to null, 101 to null, 404 to 200, 404 to 404)) {
            val worker = Executors.newSingleThreadExecutor()
            try {
                ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
                    listener.soTimeout = 5_000
                    val conn = ServerConnection.from("http://127.0.0.1:${listener.localPort}/prefix", password = "fixture-only")
                    val requests = worker.submit<Unit> {
                        serveLegacyHandshake(listener, conn, status, lookupStatus)
                    }
                    NetworkModule.provideHttpClient(json).use { client ->
                        val error = withTimeout(5_000) {
                            runCatching { openLegacyLoopbackSocket(client, conn) }.exceptionOrNull()
                        }
                        requests.get(5, TimeUnit.SECONDS)
                        val diagnostic = if (lookupStatus == 404) {
                            assertEquals(404, (error as? OpenCodeHttpException)?.statusCode)
                            error?.cause
                        } else error
                        assertTrue(diagnostic is IOException)
                        assertEquals(
                            "V1 PTY WebSocket handshake failed: ProtocolException; status=$status; ticketed=true",
                            diagnostic?.message,
                        )
                        assertNull(diagnostic?.cause)
                        assertTrue(diagnostic?.suppressed.orEmpty().isEmpty())
                    }
                }
            } finally {
                worker.shutdownNow()
            }
        }
    }

    @Test
    fun `real OkHttp V1 preserves scoped terminal attach through a proxy sensitive to directory query`() = runBlocking {
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 5_000
                val conn = ServerConnection.from("http://127.0.0.1:${listener.localPort}/prefix///", password = "fixture-only")
                val requests = worker.submit<Unit> {
                    serveLegacyHandshake(listener, conn, status = 101, canonicalizingProxy = true)
                }
                val output = StringBuilder()
                NetworkModule.provideHttpClient(json).use { client ->
                    withTimeout(5_000) {
                        val socket = openLegacyLoopbackSocket(client, conn)
                        assertEquals(1000, socket.readLoop(onText = { output.append(it) }, onCursor = {})?.code?.toInt())
                    }
                    requests.get(5, TimeUnit.SECONDS)
                }
                assertEquals("ok", output.toString())
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun `unrelated protocol exception does not invent a handshake response`() {
        assertNull(legacyPtyHandshakeStatus(ProtocolException("Invalid data; HTTP 401")))
    }

    private suspend fun openLegacyLoopbackSocket(client: HttpClient, conn: ServerConnection): PtySocket =
        api(client).openPtySocket(conn, ptyId, cursor = 0, directory = LOOPBACK_DIRECTORY, workspaceId = "wrk_1")

    private fun serveLegacyHandshake(
        listener: ServerSocket,
        conn: ServerConnection,
        status: Int,
        lookupStatus: Int? = null,
        canonicalizingProxy: Boolean = false,
    ) {
        fun reply(method: String, path: String, code: Int, body: String = "", scoped: Boolean = false, upgrade: Boolean = false) {
            listener.accept().use { socket ->
                socket.soTimeout = 5_000
                val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                val request = checkNotNull(input.readLine())
                val headers = buildMap {
                    while (true) {
                        val header = checkNotNull(input.readLine())
                        if (header.isEmpty()) break
                        put(header.substringBefore(':').lowercase(), header.substringAfter(':').trim())
                    }
                }
                assertEquals(conn.authHeader, headers["authorization"])
                if (method == "POST") assertEquals("1", headers["x-opencode-ticket"])
                if (upgrade) assertEquals("websocket", headers["upgrade"])
                if (scoped) {
                    assertEquals("%2Fwork%20tree%2Freports%252Fraw%20", headers["x-opencode-directory"])
                    // v1.19.6 resolves this header via one decodeURIComponent, preserving the literal %2F.
                    assertEquals(LOOPBACK_DIRECTORY, headers["x-opencode-directory"]?.decodeURLPart())
                }
                // Fixture models a possible intermediary policy, not Caddy's default behavior.
                val queryRedirect = canonicalizingProxy && upgrade && request.contains("&directory=")
                val previousTicketTarget = canonicalizingProxy && method == "POST" && request ==
                    "$method /prefix/pty/$ptyId/connect-token?directory=%2Fwork+tree%2Freports%252Fraw+&workspace=wrk_1 HTTP/1.1"
                if (!queryRedirect && !previousTicketTarget) assertEquals("$method /prefix$path HTTP/1.1", request)
                val actualCode = if (queryRedirect) 308 else code
                val accepted = canonicalizingProxy && actualCode == 101
                val response = if (actualCode == 101) {
                    val accept = if (accepted) {
                        val key = checkNotNull(headers["sec-websocket-key"]) + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
                        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(key.toByteArray()))
                    } else "invalid-fixture-accept"
                    "HTTP/1.1 101 fixture-reason\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                } else {
                    val location = if (actualCode == 308) "Location: /must-not-follow\r\n" else ""
                    "HTTP/1.1 $actualCode fixture-reason\r\n${location}Content-Type: application/json\r\n" +
                        "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                }
                val output = socket.getOutputStream()
                output.write(response.toByteArray(Charsets.US_ASCII))
                if (accepted) {
                    // Unmasked server text and close frames.
                    output.write(byteArrayOf(0x81.toByte(), 2, 'o'.code.toByte(), 'k'.code.toByte(),
                        0x88.toByte(), 2, 3, 0xe8.toByte()))
                }
                output.flush()
                if (accepted) {
                    // Keep the connection alive until the client's masked close acknowledgement.
                    assertEquals(8, socket.getInputStream().readNBytes(8).size)
                }
            }
        }
        reply("GET", "/api/info", 404)
        reply("GET", "/global/health", 200, """{"healthy":true,"version":"1.19.6"}""")
        reply("POST", "/pty/$ptyId/connect-token?workspace=wrk_1", 200,
            """{"ticket":"fixture-ticket","expires_in":30}""", scoped = true)
        reply("GET", "/pty/$ptyId/connect?cursor=0&ticket=fixture-ticket&workspace=wrk_1", status,
            """{"fixtureBody":true}""", scoped = true, upgrade = true)
        lookupStatus?.let { reply("GET", "/pty/$ptyId?workspace=wrk_1", it, scoped = true) }
    }

    private inner class ProtocolFixture(private val modern: Boolean) {
        val conn = ServerConnection("https://ordinary-pty-${if (modern) "v2" else "v1"}.example", "Bearer fixture")
        val workspace = if (modern) null else "wrk_1"
        val path = if (modern) "/api/pty" else "/pty"

        fun probe(request: HttpRequestData): FixtureResponse? = when (request.url.encodedPath) {
            "/api/info" -> if (modern) FixtureResponse("""{"version":"2.3.0"}""") else FixtureResponse(status = 404)
            "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
            else -> null
        }

        fun assertScope(request: HttpRequestData, authenticated: Boolean) {
            assertEquals(directoryHeaderValue(directory), request.headers["x-opencode-directory"])
            assertEquals(workspace, request.url.parameters["workspace"])
            assertNull(request.url.parameters["directory"])
            assertEquals(if (authenticated) conn.authHeader else null, request.headers[HttpHeaders.Authorization])
        }
    }

    private fun api(client: HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    @OptIn(InternalAPI::class)
    private class SocketFixtureEngine(private val handler: (HttpRequestData) -> Any) : HttpClientEngineBase("pty-fixture") {
        override val config = HttpClientEngineConfig()
        override val supportedCapabilities = setOf(WebSocketCapability)

        override suspend fun execute(data: HttpRequestData): HttpResponseData = when (val response = handler(data)) {
            is FixtureResponse -> HttpResponseData(
                HttpStatusCode.fromValue(response.status), GMTDate(), response.headers,
                HttpProtocolVersion.HTTP_1_1, ByteReadChannel(response.body), callContext(),
            )
            is PtyFixtureSession -> HttpResponseData(
                HttpStatusCode.SwitchingProtocols, GMTDate(), headersOf(),
                HttpProtocolVersion.HTTP_1_1, response, callContext(),
            )
            else -> error("Unexpected fixture response")
        }
    }

    private companion object {
        const val LOOPBACK_DIRECTORY = "/work tree/reports%2Fraw "
    }
}
