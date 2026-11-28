package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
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
                        fixture.assertScope(request, authenticated = modern)
                        assertEquals(URLProtocol.WSS, request.url.protocol)
                        assertEquals(expectedCursor, request.url.parameters["cursor"])
                        assertEquals("one-use", request.url.parameters["ticket"])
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
            assertEquals(if (modern) null else directory, request.url.parameters["directory"])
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
}
