package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.WebSearchInput
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap

class WebSearchApiTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val conn = ServerConnection("https://websearch.example", "Bearer fixture-server-auth")

    private suspend fun fixture(
        handler: suspend (HttpRequestData) -> FixtureResponse,
        block: suspend (WebSearchApi, FixtureEngine, HttpClient) -> Unit,
    ) {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""") else handler(request)
        }
        try {
            fixtureClient(engine, json).use { block(WebSearchApi(it, json), engine, it) }
        } finally { ServerProtocolRegistry.clear() }
    }

    @Test fun locationEnvelopeExactRequestAndDefaultOmissionAreIndependentOfJsonDefaults() = runBlocking {
        var searches = 0
        fixture({ request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            assertEquals(directoryHeaderValue("/repo/тест path"), request.headers["x-opencode-directory"])
            assertNull(request.url.parameters["sessionID"])
            when (request.url.encodedPath) {
                "/api/websearch/provider" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    FixtureResponse("""{"location":{"directory":"/repo/тест path"},"data":[{"id":"actual/provider","name":"Provider"}]}""")
                }
                "/api/websearch" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(buildJsonObject {
                        put("query", "query with spaces")
                        if (searches++ > 0) put("providerID", "actual/provider")
                    }, request.jsonBody(json))
                    FixtureResponse("""{"data":{"providerID":"actual/provider","results":[{"url":"https://public.example/a","title":"Title","content":"Text","time":{"published":1735689600123.5}}]},"location":{"directory":"/repo/тест path"}}""")
                }
                else -> error("Unexpected websearch request")
            }
        }) { api, engine, _ ->
            assertEquals("actual/provider", api.providers(conn, " /repo/тест path ").single().id)
            val response = api.search(conn, "/repo/тест path", WebSearchInput("query with spaces"))
            assertEquals(1735689600123.5, response.results.single().time.published!!, 0.0)
            assertEquals("Text", response.results.single().content)
            api.search(conn, "/repo/тест path", WebSearchInput("query with spaces", "actual/provider"))
            assertEquals(2, searches)
            assertEquals(4, engine.requests.size) // Includes one protocol probe; never fetches external result URLs.
        }
    }

    @Test fun retainsOnlyWhitelistedProviderAndResultFieldsIncludingAbsentOptionalValues() = runBlocking {
        fixture({ request ->
            if (request.url.encodedPath.endsWith("/provider")) FixtureResponse("""{"data":[{"id":"p","name":"Provider","settings":{"apiKey":"SECRET_FIXTURE"}}],"auth":"SECRET_FIXTURE"}""")
            else FixtureResponse("""{"data":{"providerID":"p","headers":{"Authorization":"SECRET_FIXTURE"},"results":[{"url":"https://public.example","time":{},"native":{"key":"SECRET_FIXTURE"}}]},"metadata":{"token":"SECRET_FIXTURE"}}""")
        }) { api, _, _ ->
            assertFalse(json.encodeToString(api.providers(conn, null)).contains("SECRET_FIXTURE"))
            val result = api.search(conn, null, WebSearchInput("q"))
            assertNull(result.results.single().time.published)
            assertNull(result.results.single().title)
            assertNull(result.results.single().content)
            assertFalse(json.encodeToString(result).contains("SECRET_FIXTURE"))
        }
    }

    @Test fun rejectsMalformedWireTypesDuplicatesTrailingDataAndNonFiniteDatesWithoutPayloadDiagnostics() = runBlocking {
        val result = """{"url":"https://example.test","time":{}}"""
        val valid = """{"data":{"providerID":"p","results":[$result]}}"""
        val invalid = listOf(
            valid.replace("\"providerID\":\"p\"", "\"providerID\":123"),
            valid.replace("\"time\":{}", "\"time\":{\"published\":\"1735689600123\"}"),
            valid.replace("\"time\":{}", "\"time\":{\"published\":1e999}"),
            valid.replace("\"time\":{}", "\"time\":{\"published\":\"SECRET_FIXTURE\"}"),
            valid.replace("\"providerID\":\"p\"", "\"providerID\":\"p\",\"providerID\":\"other\""),
            valid.replace("\"time\":{}", "\"unexpected\":{}"),
            valid + "{}",
            """{"providerID":"p","results":[]}""", // Location envelope is mandatory.
        )
        for (body in invalid) fixture({ FixtureResponse(body) }) { api, _, _ ->
            val error = try {
                api.search(conn, null, WebSearchInput("PRIVATE_QUERY_FIXTURE")); null
            } catch (e: IOException) { e }
            assertNotNull("Malformed response was accepted", error)
            assertSanitizedDecodeFailure(error!!)
        }
    }

    private fun assertSanitizedDecodeFailure(error: IOException) {
        val pending = ArrayDeque<Throwable>().apply { addLast(error) }
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!seen.add(current)) continue
            // Recovery can attach sanitized copies; the original parser error must not survive
            // anywhere in the cause/suppressed graph, even when its message has no fixture marker.
            assertTrue("Only sanitized IOExceptions may escape decoding", current is IOException)
            assertEquals("Invalid or oversized web search response", current.message)
            val diagnostics = current.stackTraceToString()
            for (privateValue in listOf("SECRET_FIXTURE", "PRIVATE_QUERY_FIXTURE", "fixture-server-auth", "https://example.test")) {
                assertFalse("Decode diagnostics exposed a private fixture value", diagnostics.contains(privateValue))
            }
            current.cause?.let(pending::addLast)
            current.suppressed.forEach(pending::addLast)
        }
    }

    @Test fun enforcesEightMiBForDeclaredAndChunkedBodiesAndSkippedValues() = runBlocking {
        val padding = " ".repeat(WebSearchApi.MAX_RESPONSE_BYTES.toInt())
        val valid = """{"data":{"providerID":"p","results":[]}}"""
        for (declared in listOf(false, true)) fixture({
            FixtureResponse(padding + valid, headers = Headers.build {
                append(HttpHeaders.ContentType, "application/json")
                if (declared) append(HttpHeaders.ContentLength, (padding.length + valid.length).toString())
            })
        }) { api, _, _ ->
            val failure = runCatching { api.search(conn, null, WebSearchInput("q")) }.exceptionOrNull()
            assertTrue(failure is IOException)
        }
        val deep = """{"data":{"providerID":"p","results":[]},"ignored":${"[".repeat(64)}0${"]".repeat(64)}}"""
        fixture({ FixtureResponse(deep) }) { api, _, _ ->
            assertTrue(runCatching { api.search(conn, null, WebSearchInput("q")) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun boundsCatalogAndResultCountsAndContentBeforeUiRetention() = runBlocking {
        val oversized = listOf(
            "/api/websearch/provider" to """{"data":[${List(257) { """{"id":"p$it","name":"Provider"}""" }.joinToString(",")}]}""",
            "/api/websearch" to """{"data":{"providerID":"p","results":[${List(1025) { """{"url":"https://example.test/$it","time":{}}""" }.joinToString(",")}]}}""",
            "/api/websearch" to """{"data":{"providerID":"p","results":[{"url":"https://example.test","content":"${"x".repeat(2 * 1024 * 1024 + 1)}","time":{}}]}}""",
        )
        for ((path, body) in oversized) fixture({ FixtureResponse(body) }) { api, _, _ ->
            val failure = runCatching {
                if (path.endsWith("/provider")) api.providers(conn, null) else api.search(conn, null, WebSearchInput("q"))
            }.exceptionOrNull()
            assertTrue(failure is IOException)
        }
    }

    @Test fun honestV1UnavailabilityDoesNotCallAnySearchOrGenerationRoute() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("{}", 404)
            "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
            else -> error("V1 must not receive websearch calls")
        } }
        try {
            fixtureClient(engine, json).use { client ->
                val api = WebSearchApi(client, json)
                assertTrue(runCatching { api.providers(conn, null) }.exceptionOrNull() is UnsupportedOperationException)
                assertTrue(runCatching { api.search(conn, null, WebSearchInput("q")) }.exceptionOrNull() is UnsupportedOperationException)
                assertEquals(2, engine.requests.size)
            }
        } finally { ServerProtocolRegistry.clear() }
    }

    @Test fun statusClassificationNeverReturnsProviderErrorPayloadOrCredentials() = runBlocking {
        for ((status, expected) in listOf(401 to FeatureAvailability.AUTHENTICATION_REQUIRED,
            403 to FeatureAvailability.RESTRICTED, 503 to FeatureAvailability.SERVICE_UNAVAILABLE,
            404 to FeatureAvailability.UNSUPPORTED)) {
            fixture({ FixtureResponse("""{"message":"SECRET_FIXTURE"}""", status) }) { api, _, _ ->
                val error = runCatching { api.search(conn, null, WebSearchInput("q")) }.exceptionOrNull() as Exception
                assertEquals(expected, apiFailureAvailability(error))
                assertFalse(error.toString().contains("SECRET_FIXTURE"))
            }
        }
    }

    @Test fun changedScopeDuringProtocolNegotiationNeverDispatchesTheSearch() = runBlocking {
        ServerProtocolRegistry.clear()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var current = true
        val engine = FixtureEngine { request ->
            assertEquals("/api/info", request.url.encodedPath)
            entered.complete(Unit)
            release.await()
            FixtureResponse("""{"version":"2.2.5"}""")
        }
        try {
            fixtureClient(engine, json).use { client ->
                val result = async {
                    runCatching { WebSearchApi(client, json).search(conn, "/old", WebSearchInput("private query")) { current } }
                }
                withTimeout(5000) { entered.await() }
                current = false
                release.complete(Unit)
                assertTrue(withTimeout(5000) { result.await() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
                assertEquals(1, engine.requests.size)
            }
        } finally {
            release.complete(Unit)
            ServerProtocolRegistry.clear()
        }
    }
}
