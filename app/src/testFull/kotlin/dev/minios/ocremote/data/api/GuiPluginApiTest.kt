package dev.minios.ocremote.data.api

import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GuiPluginApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://gui-fixture.example", "Bearer native-secret")
    private val row = """{"id":"acme /?&","source":{"type":"local","path":"SECRET_PATH"},"features":{"gui":true},"state":{"status":"active"}}"""
    private fun bundle(code: String = "module.exports={setup(){}}", options: JsonElement = buildJsonObject {}) =
        buildJsonObject { put("data", buildJsonObject { put("code", code); put("revision", "r1"); put("options", options) }) }.toString()

    private suspend fun fixture(body: suspend (HttpRequestData) -> FixtureResponse, block: suspend (GuiPluginApi, FixtureEngine) -> Unit) {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""") else body(request)
        }
        try { fixtureClient(engine, json).use { block(GuiPluginApi(it, json), engine) } }
        finally { ServerProtocolRegistry.clear() }
    }

    @Test fun exactDirectoryIdEnvelopeEligibilityAndSecretFreeCatalog() = runBlocking {
        fixture({ request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            assertEquals(directoryHeaderValue("/repo/%20 тест"), request.headers["x-opencode-directory"])
            assertEquals("no-store", request.headers[HttpHeaders.CacheControl])
            assertNull(request.url.parameters["workspace"])
            assertNull(request.url.parameters["sessionID"])
            when (request.url.encodedPath) {
                "/api/plugin" -> FixtureResponse("""{"data":[$row,${row.replace("active", "failed")},${row.replace("local", "builtin")},{"source":{"type":"sdk"},"features":{},"state":{"status":"active"}}]}""")
                "/api/plugin/gui" -> {
                    assertEquals("acme /?&", request.url.parameters["id"])
                    FixtureResponse(bundle(options = buildJsonObject { put("key", "SERVER_OPTION_SECRET") }))
                }
                else -> error("Unexpected route")
            }
        }) { api, engine ->
            val ids = api.catalog(conn, "/repo/%20 тест") { true }
            assertEquals(listOf("acme /?&"), ids)
            val value = api.bundle(conn, "/repo/%20 тест", ids.single()) { true }
            assertEquals("r1", value.revision)
            assertEquals("SERVER_OPTION_SECRET", value.injection()["options"]!!.jsonObject["key"]!!.jsonPrimitive.content)
            assertFalse(value.toString().contains("SECRET"))
            assertFalse(value.injection().toString().contains("native-secret"))
            assertEquals(3, engine.requests.size)
        }
    }

    @Test fun boundedMalformedAndAmbiguousEnvelopesDoNotExposePayloadInErrors() = runBlocking {
        val secret = "SECRET_BUNDLE_FIXTURE"
        val valid = bundle()
        val malformed = listOf(
            """{"code":"$secret","revision":"r","options":{}}""", // No location data envelope.
            """{"data":{"code":123,"revision":"r","options":{}}}""",
            """{"data":{"code":"$secret","revision":"","options":{}}}""",
            """{"data":{"code":"$secret","revision":"r","options":[]}}""",
            valid.replace("\"revision\":\"r1\"", "\"revision\":\"r1\",\"revision\":\"$secret\""),
            valid + " $secret",
            bundle(secret + "x".repeat(GuiPluginApi.MAX_CODE_BYTES)),
            bundle("ю".repeat(600_000)), // UTF-8 byte bound, not only UTF-16 length.
            bundle(options = buildJsonObject { put("secret", secret + "x".repeat(GuiPluginApi.MAX_OPTIONS_BYTES)) }),
            bundle(options = json.parseToJsonElement("{\"nested\":" + "[".repeat(18) + "0" + "]".repeat(18) + "}")),
            bundle(options = buildJsonObject { put("many", buildJsonArray { repeat(2050) { add(JsonNull) } }) }),
            """{"data":{"code":"$secret","revision":"r","options":{"number":1e999}}}""",
        )
        for (body in malformed) fixture({ FixtureResponse(body) }) { api, _ ->
            try { api.bundle(conn, "/repo", "p") { true }; fail("Expected bounded rejection") }
            catch (e: Exception) {
                assertFalse(e.toString().contains(secret))
                var cause: Throwable? = e
                while (cause != null) { assertFalse(cause.toString().contains(secret)); cause = cause.cause }
            }
        }
    }

    @Test fun catalogBoundAndHttpFailuresAndStaleProbeNeverReturnBundle() = runBlocking {
        fixture({ FixtureResponse("{\"data\":[" + List(257) { row.replace("acme /?&", "p$it") }.joinToString(",") + "]}") }) { api, _ ->
            try { api.catalog(conn, "/repo") { true }; fail() } catch (_: java.io.IOException) { }
        }
        for (status in listOf(401, 404, 500)) fixture({ FixtureResponse("""{"message":"SECRET","kind":"SECRET"}""", status) }) { api, _ ->
            try { api.bundle(conn, "/repo", "p") { true }; fail() }
            catch (e: Exception) { assertFalse(e.toString().contains("SECRET")) }
        }
        fixture({ error("No obsolete plugin request") }) { api, engine ->
            try { api.catalog(conn, "/repo") { false }; fail() }
            catch (_: kotlinx.coroutines.CancellationException) { }
            assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun advertisedLengthOptionalFeatureTypesAndNegotiationGuards() = runBlocking {
        fixture({ FixtureResponse(bundle(), headers = io.ktor.http.Headers.build {
            append(HttpHeaders.ContentType, "application/json")
            append(HttpHeaders.ContentLength, "2097153")
        }) }) { api, _ ->
            try { api.bundle(conn, "/repo", "p") { true }; fail() } catch (_: java.io.IOException) { }
        }
        fixture({ FixtureResponse("{\"data\":[${row.replace("\"gui\":true", "\"gui\":\"true\"")}]}" ) }) { api, _ ->
            try { api.catalog(conn, "/repo") { true }; fail() } catch (_: java.io.IOException) { }
        }
        for (v1 in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            var current = true
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> {
                        if (!v1) current = false
                        if (v1) FixtureResponse(status = 404) else FixtureResponse("""{"version":"2.2.5"}""")
                    }
                    "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                    else -> error("No plugin endpoint after obsolete negotiation or on V1")
                }
            }
            try {
                fixtureClient(engine, json).use { client ->
                    try { GuiPluginApi(client, json).catalog(conn, "/repo") { current }; fail() }
                    catch (e: Exception) {
                        if (v1) assertTrue(e is UnsupportedOperationException)
                        else assertTrue(e is kotlinx.coroutines.CancellationException)
                    }
                }
            } finally { ServerProtocolRegistry.clear() }
        }
    }
}
