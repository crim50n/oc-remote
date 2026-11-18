package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.core.readBytes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ForkSessionApiTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://fork-fixture.example", "Bearer fixture-token")
    private val source = """{"info":{"id":"msg-selected","sessionID":"source","role":"user","time":{"created":2}},"parts":[{"id":"part","sessionID":"source","messageID":"msg-selected","type":"text","text":"Selected prompt"}]}"""
    private val legacySession = """{"id":"created","projectID":"project","directory":"/source-dir","workspaceID":"workspace-a","time":{"created":3,"updated":3}}"""
    private val modernSession = """{"data":{"id":"created","projectID":"project","location":{"directory":"/source-dir"},"time":{"created":3,"updated":3}}}"""

    private fun api(client: io.ktor.client.HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    private suspend fun io.ktor.client.request.HttpRequestData.forkBody(): JsonObject =
        json.parseToJsonElement(String((body as OutgoingContent.ReadChannelContent).readFrom()
            .readRemaining().readBytes(), Charsets.UTF_8)).jsonObject

    @Test fun v1UsesRawResponseMessageIdAndResolvedDirectoryWorkspaceForReadAndCreate() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/session/source/message/msg-selected", "/session/source/fork" -> {
                    assertEquals("/source-dir", request.headers["x-opencode-directory"])
                    assertEquals("/source-dir", request.url.parameters["directory"])
                    assertEquals("workspace-a", request.url.parameters["workspace"])
                    assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
                    if (request.method == HttpMethod.Get) FixtureResponse(source) else {
                        assertEquals(buildJsonObject { put("messageID", "msg-selected") }, request.forkBody())
                        FixtureResponse(legacySession)
                    }
                }
                else -> error("Unexpected request ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val created = api(client).forkSession(conn, "source", "msg-selected", "/source-dir", "workspace-a")
            assertEquals("created", created.id)
            assertEquals("/source-dir", created.directory)
            assertEquals("workspace-a", created.workspaceId)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun v2UsesBeforeAndUnwrapsDataWithoutCallerLocationOverride() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/source/fork" -> {
                    assertEquals(buildJsonObject { put("before", "msg-selected") }, request.forkBody())
                    assertNull(request.headers["x-opencode-directory"])
                    assertTrue(request.url.parameters.isEmpty())
                    FixtureResponse(modernSession)
                }
                else -> error("V2 must use session identity, not a legacy preflight")
            }
        }
        fixtureClient(engine, json).use { client ->
            val created = api(client).forkSession(conn, "source", "msg-selected", "/different-caller-dir", "not-v2-workspace")
            assertEquals("created", created.id)
            assertEquals("/source-dir", created.directory)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun deletedV1BoundaryFailsBeforePostRatherThanTriggeringUpstreamAllHistoryFallback() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            FixtureResponse("{}", 404)
        }
        fixtureClient(engine, json).use { client ->
            try {
                forkSessionRequest(client, json, conn, "source", "msg-deleted", false, "/source-dir", "workspace-a")
                fail("Missing boundary must not create")
            } catch (_: ForkSourceCheckException) { }
            assertFalse(engine.requests.any { it.method == HttpMethod.Post })
        }
    }

    @Test fun sourceHistoryUsesProtocolPaginationAndNeverCrossesTheCapturedSession() = runBlocking {
        for (v2 in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            var reads = 0
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> if (v2) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse("{}", 404)
                    "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                    "/api/session/source/message", "/session/source/message" -> {
                        assertEquals(HttpMethod.Get, request.method)
                        reads++
                        if (v2) {
                            assertNull(request.headers["x-opencode-directory"])
                            assertNull(request.url.parameters["workspace"])
                            if (reads == 1) assertEquals("desc", request.url.parameters["order"])
                            else assertEquals("opaque+/=cursor", request.url.parameters["cursor"])
                            FixtureResponse("""{"data":[{"id":"msg-selected","type":"user","time":{"created":2},"text":"Selected prompt"}],"cursor":{"next":"opaque+/=cursor"}}""")
                        } else {
                            assertEquals("/source-dir", request.headers["x-opencode-directory"])
                            assertEquals("workspace-a", request.url.parameters["workspace"])
                            if (reads == 2) assertEquals("opaque+/=cursor", request.url.parameters["before"])
                            FixtureResponse("[$source]", headers = headersOf(
                                HttpHeaders.ContentType to listOf("application/json"), "X-Next-Cursor" to listOf("opaque+/=cursor")))
                        }
                    }
                    else -> error("Wrong source history route")
                }
            }
            fixtureClient(engine, json).use { client ->
                val api = api(client)
                val page = api.listMessagesPage(conn, "source", 100, directory = "/source-dir", workspaceId = "workspace-a")
                assertEquals("opaque+/=cursor", page.nextCursor)
                assertEquals("source", page.messages.single().info.sessionId)
                assertEquals("msg-selected", page.messages.single().info.id)
                api.listMessagesPage(conn, "source", 100, page.nextCursor, "/source-dir", "workspace-a")
                assertEquals(2, reads)
                assertFalse(engine.requests.any { it.method == HttpMethod.Post })
            }
        }
    }

    @Test fun configurationMoveDuringProtocolProbePreventsMutationDispatch() = runBlocking {
        ServerProtocolRegistry.clear()
        var current = true
        val engine = FixtureEngine { request ->
            assertEquals("/api/info", request.url.encodedPath)
            current = false
            FixtureResponse("""{"version":"2.2.5"}""")
        }
        fixtureClient(engine, json).use { client ->
            try { api(client).forkSession(conn, "source", "selected", current = { current }); fail() }
            catch (_: CancellationException) { }
            assertFalse(engine.requests.any { it.method == HttpMethod.Post })
        }
    }

    @Test fun configurationMoveDuringV1SourceCheckPreventsPost() = runBlocking {
        var current = true
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            current = false
            FixtureResponse(source)
        }
        fixtureClient(engine, json).use { client ->
            try {
                forkSessionRequest(client, json, conn, "source", "msg-selected", false, current = { current })
                fail()
            } catch (_: CancellationException) { }
            assertFalse(engine.requests.any { it.method == HttpMethod.Post })
        }
    }

    @Test fun malformedSuccessAndServerErrorAreNotRetriedAndSharedClientRemainsUsable() = runBlocking {
        for (response in listOf(FixtureResponse("{}"), FixtureResponse("{}", 502))) {
            var posts = 0
            val engine = FixtureEngine { request ->
                if (request.method == HttpMethod.Post) { posts++; request.forkBody(); response }
                else FixtureResponse("""{"alive":true}""")
            }
            fixtureClient(engine, json).use { client ->
                try { forkSessionRequest(client, json, conn, "source", "selected", true); fail() }
                catch (_: Exception) { }
                assertEquals(1, posts)
                assertEquals("""{"alive":true}""", client.get("${conn.baseUrl}/alive").bodyAsText())
            }
        }
    }

    @Test fun forkDoesNotInheritApplicationPostRedirectReplayPolicy(): Unit = runBlocking {
        var posts = 0
        val engine = FixtureEngine { request ->
            if (request.method == HttpMethod.Post) {
                posts++
                request.forkBody()
                FixtureResponse("{}", 307, headersOf(HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.Location to listOf("${conn.baseUrl}/redirected-fork")))
            } else FixtureResponse("{}")
        }
        fixtureClient(engine, json).use { parent ->
            parent.config { install(HttpRedirect) { checkHttpMethod = false } }.use { client ->
                try { forkSessionRequest(client, json, conn, "source", "selected", true); fail() }
                catch (e: OpenCodeHttpException) { assertEquals(307, e.statusCode) }
                assertEquals(1, posts)
                client.get("${conn.baseUrl}/alive")
            }
        }
    }

    @Test fun productionOkHttpBodyIsOneShotEvenWhenGlobalEngineRetriesConnections() {
        val body = ForkRequestBody(buildJsonObject { put("before", "selected") })
        // Verify the actual Ktor 2.3.11 adapter, not merely our AtomicBoolean implementation.
        val convert = Class.forName("io.ktor.client.engine.okhttp.OkHttpEngineKt").getMethod(
            "convertToOkHttpBody", OutgoingContent::class.java, kotlin.coroutines.CoroutineContext::class.java)
        val adapted = convert.invoke(null, body, kotlin.coroutines.EmptyCoroutineContext) as okhttp3.RequestBody
        assertTrue(adapted.isOneShot())
    }
}
