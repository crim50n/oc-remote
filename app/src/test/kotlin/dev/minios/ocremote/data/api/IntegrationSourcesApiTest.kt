package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.SseEvent
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class IntegrationSourcesApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://integration.example", "Bearer fixture-token")

    @Test fun sourceAddSendsOnlyUrlWithDirectoryAndAcceptsEmpty204() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/experimental/integration/wellknown", request.url.encodedPath)
            assertEquals("/repo with spaces", request.headers["x-opencode-directory"])
            assertEquals(conn.authHeader, request.headers["Authorization"])
            assertEquals(buildJsonObject { put("url", "https://source.example/path/") }, request.jsonBody(json))
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client ->
            IntegrationSourcesApi(OpenCodeV2Api(client, json)).add(conn, " https://source.example/path/ ", "/repo with spaces")
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun sourceErrorsAreTypedAndNeverRetainDiscoveryResponse() = runBlocking {
        for ((status, kind, availability) in listOf(
            Triple(400, "well_known_discovery", null),
            Triple(400, "integration_policy", FeatureAvailability.RESTRICTED),
            Triple(403, "InvalidRequestError", FeatureAvailability.RESTRICTED),
            Triple(404, "RouteNotFound", FeatureAvailability.UNSUPPORTED),
            Triple(503, "InvalidRequestError", FeatureAvailability.SERVICE_UNAVAILABLE),
        )) {
            fixtureClient(FixtureEngine { FixtureResponse("""{"kind":"$kind","message":"SECRET_FIXTURE"}""", status) }, json).use { client ->
                try {
                    IntegrationSourcesApi(OpenCodeV2Api(client, json)).add(conn, "https://source.example", null)
                    fail("Error response accepted")
                } catch (e: OpenCodeHttpException) {
                    assertEquals(status, e.statusCode)
                    assertEquals(kind, e.kind)
                    assertEquals(availability, apiFailureAvailability(e))
                    assertFalse(e.toString().contains("SECRET_FIXTURE"))
                    assertNull(e.cause)
                }
            }
        }
    }

    @Test fun catalogProjectsSecretsAndCommandArgumentsBeforeRetention() = runBlocking {
        val body = """{"location":{"directory":"/p"},"data":[{"id":"https://actual.example/path","name":"Discovered","metadata":{"token":"SECRET_FIXTURE"},"connections":[{"credentials":{"access":"SECRET_FIXTURE"}}],"config":{"apiKey":"SECRET_FIXTURE"},"methods":[{"type":"key","label":"Key"},{"id":"oauth-id","type":"oauth","label":"OAuth","form":[{"type":"string","key":"tenant"}]},{"id":"ext","type":"external","label":"External"},{"id":"cmd","type":"command","label":"Command","command":["SECRET_FIXTURE"]},{"type":"env","names":["SECRET_FIXTURE"]}]}]}"""
        fixtureClient(FixtureEngine { FixtureResponse(body) }, json).use { client ->
            val v2 = OpenCodeV2Api(client, json)
            val projected = v2.payload(conn, "/api/integration")
            assertFalse(projected.toString().contains("SECRET_FIXTURE"))
            val info = IntegrationSourcesApi(v2).list(conn, "/p").single()
            assertEquals("https://actual.example/path", info.id)
            assertEquals(listOf("key", "oauth", "external", "command", "env"), info.methods.map { it.type })
            assertEquals("tenant", info.methods[1].form!!.single().jsonObject["key"]!!.jsonPrimitive.content)
        }
    }

    @Test fun directMethodsUseActualEscapedIntegrationIdWithoutProviderLookup() = runBlocking {
        val id = "https://actual.example/path"
        val engine = FixtureEngine { request ->
            assertEquals("/api/integration/${id.encodeURLPathPart()}", request.url.encodedPath)
            assertEquals("/p", request.headers["x-opencode-directory"])
            FixtureResponse("""{"data":{"id":"$id","name":"Source","methods":[{"id":"real-method","type":"command","label":"Sign in","command":["SECRET_FIXTURE"]}]}}""")
        }
        fixtureClient(engine, json).use { client ->
            val methods = IntegrationSourcesApi(OpenCodeV2Api(client, json)).methods(conn, id, "/p")
            assertEquals(id, methods.integrationId)
            assertEquals("real-method", methods.methods.single().id)
            assertFalse(methods.toString().contains("SECRET_FIXTURE"))
        }
    }

    @Test fun accountMetadataRetainsPublicIdentityAndStatusButNeverCredentialValues() = runBlocking {
        val body = """{"data":[{"id":"shared-login","name":"Different display name","metadata":{"source":"mcp","apiKey":"SECRET_FIXTURE","nested":{"token":"SECRET_FIXTURE"}},"connections":[{"type":"credential","id":"cred-public","label":"Public label","method":"oauth","status":{"status":"needs_auth","message":"Sign in to organization","url":"https://login.example"},"value":{"access":"SECRET_FIXTURE"}},{"type":"env","name":"PUBLIC_ENV_NAME"}],"methods":[{"type":"key"}]}]}"""
        fixtureClient(FixtureEngine { FixtureResponse(body) }, json).use { client ->
            val v2 = OpenCodeV2Api(client, json)
            val projected = v2.payload(conn, "/api/integration").jsonObject["data"]!!.jsonArray.single().jsonObject
            assertEquals(setOf("source"), projected["metadata"]!!.jsonObject.keys)
            assertEquals(setOf("type", "id", "label", "method", "status"), projected["connections"]!!.jsonArray.first().jsonObject.keys)
            assertFalse(projected.toString().contains("SECRET_FIXTURE"))
            val info = IntegrationSourcesApi(v2).list(conn, null).single()
            assertEquals("shared-login", info.id)
            assertEquals("Different display name", info.name)
            assertEquals("mcp", info.source)
            assertEquals(setOf("credential", "env"), info.connectionTypes)
            assertEquals("cred-public", info.connections.first().id)
            assertEquals("oauth", info.connections.first().method)
            assertEquals("needs_auth", info.connections.first().status?.status)
            assertEquals("https://login.example", info.connections.first().status?.url)
            assertEquals("PUBLIC_ENV_NAME", info.connections.last().name)
            assertFalse(info.toString().contains("SECRET_FIXTURE"))
        }
    }

    @Test fun newMetadataProjectionStillEnforcesRetainedBudget() {
        val body = """{"data":[{"id":"a","name":"A","metadata":{"source":"${"x".repeat(512)}"},"methods":[],"connections":[]}]}"""
        try {
            readV2Response(json, body.reader(), "/api/integration", V2ResponseLimits(maxRetainedChars = 256))
            fail("Source metadata must be bounded")
        } catch (_: V2ResponseLimitException) { }
    }

    @Test fun sourceUrlValidationRejectsCredentialsAndKeepsServerPathSemantics() {
        listOf("", "example.com", "file:///tmp/source", "https://user:secret@example.com", "https://example.com?q=secret",
            "https://example.com#secret", "https://").forEach { assertFalse(it, isIntegrationSourceUrl(it)) }
        listOf("https://example.com", " http://localhost:4096/path/ ").forEach { assertTrue(it, isIntegrationSourceUrl(it)) }
    }

    @Test fun wellknownUpdatedInvalidatesTheSharedCatalog() {
        val event = parseV2SseEvent(json.parseToJsonElement("""{"id":"evt","type":"wellknown.updated","created":1,"data":{}}""").jsonObject, json)
        assertEquals(SseEvent.ServerCatalogChanged, event)
    }
}
