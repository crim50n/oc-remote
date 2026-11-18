package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.FeatureAvailability
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException

class LegacyDiagnosticsApiTest {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
        prettyPrint = true
        encodeDefaults = true
    }
    private val conn = ServerConnection("https://diagnostics.example", "Bearer fixture")

    @Before fun reset() = ServerProtocolRegistry.clear()
    @After fun cleanup() = ServerProtocolRegistry.clear()

    private fun protocol(request: HttpRequestData): FixtureResponse? = when (request.url.encodedPath) {
        "/api/info" -> FixtureResponse("{}", 404)
        "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
        else -> null
    }

    @Test fun allFourReadsCarryDirectoryWorkspaceAuthAndExactModelSelectors(): Unit = runBlocking {
        val engine = FixtureEngine { request ->
            protocol(request) ?: run {
                assertEquals(HttpMethod.Get, request.method)
                assertEquals("Bearer fixture", request.headers["Authorization"])
                assertEquals("/repo with spaces", request.url.parameters["directory"])
                assertEquals("wrk_remote", request.url.parameters["workspace"])
                assertNotNull(request.headers["x-opencode-directory"])
                when (request.url.encodedPath) {
                    "/experimental/tool/ids" -> FixtureResponse("""["read","edit","custom-only"]""")
                    "/experimental/tool" -> {
                        assertEquals("provider/a", request.url.parameters["provider"])
                        assertEquals("model/b:free", request.url.parameters["model"])
                        FixtureResponse("""[{"id":"read","description":"Read a server file","parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"],"x-unknown":{"kept":true}}}]""")
                    }
                    "/lsp" -> FixtureResponse("""[{"id":"typescript","name":"TypeScript","root":"/repo with spaces","status":"connected"},{"id":"rust","name":"Rust","root":"/repo with spaces/sub","status":"error"}]""")
                    "/formatter" -> FixtureResponse("""[{"name":"prettier","extensions":[".ts",".tsx"],"enabled":true},{"name":"rustfmt","extensions":[".rs"],"enabled":false}]""")
                    else -> error("Unexpected route")
                }
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = LegacyDiagnosticsApi(client, json)
            assertEquals(listOf("read", "edit", "custom-only"), api.toolIds(conn, "/repo with spaces", "wrk_remote"))
            val schema = api.toolSchemas(conn, "/repo with spaces", "wrk_remote", "provider/a", "model/b:free").single()
            assertEquals("read", schema.id)
            assertFalse(schema.truncated)
            assertEquals("true", json.parseToJsonElement(schema.preview).jsonObject["x-unknown"]!!.jsonObject["kept"]!!.jsonPrimitive.content)
            val lsp = api.lsp(conn, "/repo with spaces", "wrk_remote")
            assertEquals(listOf("connected", "error"), lsp.map { it.status })
            assertEquals("/repo with spaces/sub", lsp.last().root)
            val formatters = api.formatters(conn, "/repo with spaces", "wrk_remote")
            assertEquals(listOf(".ts", ".tsx"), formatters.first().extensions)
            assertTrue(formatters.first().enabled)
            assertFalse(formatters.last().enabled)
        }
    }

    @Test fun schemaParametersRemainUnknownJsonAndPreviewIsBounded(): Unit = runBlocking {
        val parameters = listOf("true", "null", "42", "\"text\"", "[false,1,{}]", "\"${"x".repeat(20_000)}\"")
        fixtureClient(FixtureEngine { request ->
            protocol(request) ?: FixtureResponse(parameters.mapIndexed { index, value ->
                """{"id":"tool-$index","description":"Fixture","parameters":$value}"""
            }.joinToString(",", "[", "]"))
        }, json).use { client ->
            val tools = LegacyDiagnosticsApi(client, json).toolSchemas(conn, null, null, "p", "m")
            assertEquals(parameters.take(5), tools.take(5).map { it.preview })
            assertTrue(tools.take(5).none { it.truncated })
            assertEquals(LegacyDiagnosticsApi.SCHEMA_PREVIEW_CHARS, tools.last().preview.length)
            assertTrue(tools.last().truncated)
        }
    }

    @Test fun emptySelectorsNeverSendRequestsAndBlankOptionalScopesAreOmitted(): Unit = runBlocking {
        val engine = FixtureEngine { request ->
            protocol(request) ?: run {
                assertFalse(request.url.parameters.contains("directory"))
                assertFalse(request.url.parameters.contains("workspace"))
                assertNull(request.headers["x-opencode-directory"])
                FixtureResponse("[]")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = LegacyDiagnosticsApi(client, json)
            for ((provider, model) in listOf("" to "m", "p" to " ", " " to "")) {
                try { api.toolSchemas(conn, null, null, provider, model); fail("Empty selectors accepted") }
                catch (_: IllegalArgumentException) { }
            }
            assertTrue(engine.requests.isEmpty())
            assertTrue(api.toolIds(conn, " ", "").isEmpty())
        }
    }

    @Test fun v2RejectsAllDiagnosticsWithoutInventingApiRoutes(): Unit = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/info", request.url.encodedPath)
            FixtureResponse("""{"version":"2.2.5"}""")
        }
        fixtureClient(engine, json).use { client ->
            val api = LegacyDiagnosticsApi(client, json)
            val reads: List<suspend () -> Any> = listOf(
                { api.toolIds(conn, "/repo", "w") }, { api.toolSchemas(conn, "/repo", "w", "p", "m") },
                { api.lsp(conn, "/repo", "w") }, { api.formatters(conn, "/repo", "w") },
            )
            reads.forEach { read ->
                try { read(); fail("V2 diagnostics accepted") }
                catch (e: UnsupportedOperationException) { assertEquals(FeatureAvailability.UNSUPPORTED, apiFailureAvailability(e)) }
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun authenticationMissingEndpointBadSelectionAndOutageRemainDistinct(): Unit = runBlocking {
        for ((status, expected) in listOf(401 to FeatureAvailability.AUTHENTICATION_REQUIRED,
            403 to FeatureAvailability.RESTRICTED, 404 to FeatureAvailability.UNSUPPORTED,
            400 to null, 503 to FeatureAvailability.SERVICE_UNAVAILABLE)) {
            fixtureClient(FixtureEngine { request ->
                protocol(request) ?: FixtureResponse("""{"message":"secret payload","parameters":{"private":true}}""", status)
            }, json).use { client ->
                try { LegacyDiagnosticsApi(client, json).toolSchemas(conn, "/repo", "w", "bad", "model"); fail("HTTP error accepted") }
                catch (e: Exception) {
                    assertEquals(expected, apiFailureAvailability(e))
                    assertFalse(e.toString().contains("secret payload"))
                }
            }
        }
    }

    @Test fun byteNodeDepthLiteralRetentionAndItemLimitsRejectPayloadWithoutEchoingIt(): Unit = runBlocking {
        val invalid = listOf(
            " ".repeat(LegacyDiagnosticsApi.MAX_RESPONSE_BYTES.toInt() + 1) + "[]", // byte budget
            "[" + List(50_001) { "null" }.joinToString(",") + "]", // node budget
            "[".repeat(50) + "0" + "]".repeat(50), // depth
            "[\"private-value" + "x".repeat(131_072) + "\"]", // literal before decoder allocation
            List(12) { "\"${"x".repeat(100_000)}\"" }.joinToString(",", "[", "]"), // retained chars
            List(1025) { "\"read\"" }.joinToString(",", "[", "]"), // entries
            """{"data":["private-value"]}""", // V2 envelope is not the V1 contract
            """["private-value",{}]""", // wrong ID type
            "[42]", // JSON numbers are not tool IDs
        )
        invalid.forEach { body ->
            fixtureClient(FixtureEngine { request -> protocol(request) ?: FixtureResponse(body) }, json).use { client ->
                try { LegacyDiagnosticsApi(client, json).toolIds(conn, null, null); fail("Unbounded/invalid response accepted") }
                catch (e: IOException) {
                    assertFalse(e.toString().contains("private-value"))
                    assertTrue(generateSequence(e as Throwable?) { it.cause }.take(8).none {
                        it.toString().contains("private-value")
                    })
                }
            }
        }
    }

    @Test fun missingRequiredStatusAndSchemaFieldsAreNotReportedAsHealthyEmptyLists(): Unit = runBlocking {
        fixtureClient(FixtureEngine { request ->
            protocol(request) ?: FixtureResponse(when (request.url.encodedPath) {
                "/lsp" -> """[{"id":"rust","name":"Rust","status":"connected"}]"""
                "/formatter" -> """[{"name":"rustfmt","extensions":[".rs"]}]"""
                else -> """[{"id":"read","description":"private-value"}]"""
            })
        }, json).use { client ->
            val api = LegacyDiagnosticsApi(client, json)
            val reads: List<suspend () -> Any> = listOf({ api.lsp(conn, null, null) },
                { api.formatters(conn, null, null) }, { api.toolSchemas(conn, null, null, "p", "m") })
            reads.forEach { read ->
                try { read(); fail("Missing required field accepted") }
                catch (e: IOException) { assertFalse(e.toString().contains("private-value")) }
            }
        }
    }

    @Test fun productionLenientJsonDoesNotCoerceDiagnosticsWireTypes(): Unit = runBlocking {
        val invalidSchemas = listOf(
            """[{"id":42,"description":"Read","parameters":{}}]""",
            """[{"id":"read","description":false,"parameters":{}}]""",
        )
        val invalidLsp = listOf(
            """[{"id":"ts","name":"TS","root":42,"status":"connected"}]""",
            """[{"id":"ts","name":"TS","root":"/repo","status":true}]""",
        )
        val invalidFormatters = listOf(
            """[{"name":"fmt","extensions":[42],"enabled":true}]""",
            """[{"name":"fmt","extensions":[".kt"],"enabled":"true"}]""",
        )
        for ((path, body) in invalidSchemas.map { "/experimental/tool" to it } +
            invalidLsp.map { "/lsp" to it } + invalidFormatters.map { "/formatter" to it }) {
            fixtureClient(FixtureEngine { request -> protocol(request) ?: FixtureResponse(body) }, json).use { client ->
                val api = LegacyDiagnosticsApi(client, json)
                try {
                    when (path) {
                        "/experimental/tool" -> api.toolSchemas(conn, null, null, "p", "m")
                        "/lsp" -> api.lsp(conn, null, null)
                        else -> api.formatters(conn, null, null)
                    }
                    fail("Lenient diagnostics coercion accepted")
                } catch (_: IOException) { }
            }
        }
    }
}
