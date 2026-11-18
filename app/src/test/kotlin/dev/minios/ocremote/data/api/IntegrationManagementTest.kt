package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.McpOAuthMethod
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class IntegrationManagementTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://integration.example", null)

    @Test fun providerMethodsPreserveIntegrationIdentityAndForms() = runBlocking {
        val form = """[{"type":"string","key":"tenant","required":true}]"""
        val engine = FixtureEngine { request ->
            assertEquals("/project", request.headers["x-opencode-directory"])
            when (request.url.encodedPath) {
                "/api/provider/provider-a" -> FixtureResponse("""{"data":{"id":"provider-a","integrationID":"shared"}}""")
                "/api/integration/shared" -> FixtureResponse("""{"data":{"id":"shared","methods":[{"id":"oauth-id","type":"oauth","label":"OAuth","form":$form},{"type":"key","form":$form},{"id":"ext","type":"external","label":"External"},{"id":"cmd","type":"command","label":"Command"},{"type":"env","names":["ENV"]}]}}""")
                else -> error("Unexpected request")
            }
        }
        fixtureClient(engine, json).use { client ->
            val methods = OpenCodeV2Api(client, json).providerIntegrationMethods(conn, "provider-a", "/project")
            assertEquals("shared", methods.integrationId)
            assertEquals(listOf("oauth", "key", "external", "command"), methods.methods.map { it.type })
            assertEquals("oauth-id", methods.methods.first().id)
            assertEquals("tenant", methods.methods.first().form!!.single().jsonObject["key"]!!.jsonPrimitive.content)
        }
    }

    @Test fun keyAndExternalMethodsCarryTypedFormAnswers(): Unit = runBlocking {
        val answer = buildJsonObject { put("tenant", "company"); put("enabled", true) }
        val engine = FixtureEngine { request ->
            val body = request.jsonBody(json)
            assertEquals(answer, body["answer"])
            when (request.url.encodedPath) {
                "/api/integration/shared/connect/key" -> { assertEquals("fixture-key", body["key"]!!.jsonPrimitive.content); assertNull(body["methodID"]) }
                "/api/integration/shared/connect/external" -> assertEquals("external-id", body["methodID"]!!.jsonPrimitive.content)
                else -> error("Unexpected auth route")
            }
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertEquals("complete", api.connectIntegrationMethod(conn, "shared", McpOAuthMethod("", "Key", type = "key"), answer, "fixture-key", "/p").mode)
            api.connectIntegrationMethod(conn, "shared", McpOAuthMethod("external-id", "External", type = "external"), answer, null, "/p")
        }
    }

    @Test fun commandAttemptUsesStatusAndCancellationRoutes() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/p", request.headers["x-opencode-directory"])
            when (request.method) {
                HttpMethod.Post -> {
                    assertEquals("command-id", request.jsonBody(json)["methodID"]!!.jsonPrimitive.content)
                    FixtureResponse("""{"data":{"attemptID":"attempt","time":{"created":1,"expires":2}}}""")
                }
                HttpMethod.Get -> { assertTrue(request.url.encodedPath.endsWith("/command/attempt")); FixtureResponse("""{"data":{"status":"pending","message":"Waiting"}}""") }
                HttpMethod.Delete -> { assertTrue(request.url.encodedPath.endsWith("/command/attempt")); FixtureResponse("", 204) }
                else -> error("Unexpected method")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            val challenge = api.connectIntegrationMethod(conn, "shared", McpOAuthMethod("command-id", "Command", type = "command"), null, null, "/p")
            assertEquals("command", challenge.mode)
            assertEquals("pending", api.integrationCommandStatus(conn, "shared", challenge.attemptId!!, "/p").status)
            api.cancelIntegrationCommand(conn, "shared", challenge.attemptId, "/p")
        }
    }

    @Test fun credentialProjectionDropsSecretValuesBeforeRetainingMetadata() = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse("""{"data":[{"id":"c","integrationID":"shared","label":"Account","active":true,"value":{"type":"oauth","access":"SECRET_FIXTURE","refresh":"SECRET_FIXTURE","metadata":{"private":"SECRET_FIXTURE"}}}]}""") }, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            val projected = api.payload(conn, "/api/credential")
            assertFalse(projected.toString().contains("SECRET_FIXTURE"))
            val metadata = api.credentials(conn).single()
            assertEquals("shared", metadata.integrationId)
            assertEquals("oauth", metadata.value.type)
        }
    }

    @Test fun globalShellPatchCannotOverwriteOtherConfiguration() = runBlocking {
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/config/shell" -> FixtureResponse("""[{"path":"/bin/sh","name":"sh","acceptable":true}]""")
                "/api/config" -> FixtureResponse("""[{"type":"document","info":{"shell":"/bin/sh","model":{"providerID":"p","model":"m"}}},{"type":"directory","path":"/p"},{"type":"document","info":{"shell":"/bin/bash"}}]""")
                else -> {
                    assertEquals(HttpMethod.Patch, request.method)
                    assertEquals("/api/experimental/config", request.url.encodedPath)
                    assertEquals(setOf("shell"), request.jsonBody(json).keys)
                    assertEquals(JsonNull, request.jsonBody(json)["shell"])
                    FixtureResponse("", 204)
                }
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertEquals("/bin/bash", api.shellSettings(conn).effectiveShell)
            api.setGlobalShell(conn, null)
        }
    }

    @Test fun legacyConsoleSwitchUsesAccountAndOrganizationNotDisplayNames() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/experimental/console/switch", request.url.encodedPath)
            val body = request.jsonBody(json)
            assertEquals(setOf("accountID", "orgID"), body.keys)
            assertEquals("account", body["accountID"]!!.jsonPrimitive.content)
            assertEquals("org", body["orgID"]!!.jsonPrimitive.content)
            FixtureResponse("false")
        }
        fixtureClient(engine, json).use { client ->
            try {
                switchV1ConsoleOrganization(client, json, conn, ConsoleOrganization("account", "name@example.com", "https://example.com", "org", "Name", false))
                fail("False acknowledgement accepted")
            } catch (_: IllegalStateException) { }
        }
    }
}
