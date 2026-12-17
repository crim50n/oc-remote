package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class McpOAuthApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    @Test fun usesExplicitMcpIntegrationIdentityForTheWholeAttempt() = runBlocking {
        val conn = ServerConnection("https://oauth.example", "Bearer fixture")
        val engine = FixtureEngine { request ->
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals(listOf("/project"), request.url.parameters.getAll("location[directory]"))
            when (request.url.encodedPath) {
                "/api/mcp" -> FixtureResponse("""{"data":[{"name":"same-as-provider","integrationID":"mcp-only","status":{"status":"needs_auth"}}]}""")
                "/api/integration/mcp-only" -> FixtureResponse("""{"data":{"id":"mcp-only","methods":[{"id":"login","type":"oauth","label":"Login"}]}}""")
                "/api/integration/mcp-only/connect/oauth" -> {
                    assertEquals("login", request.jsonBody(json)["methodID"]!!.jsonPrimitive.content)
                    FixtureResponse("""{"data":{"attemptID":"attempt","url":"https://example.com/login?state=s","mode":"code","instructions":"Login"}}""")
                }
                "/api/integration/mcp-only/connect/oauth/attempt/complete" -> {
                    assertEquals("code", request.jsonBody(json)["code"]!!.jsonPrimitive.content)
                    FixtureResponse("", 204)
                }
                "/api/integration/mcp-only/connect/oauth/attempt" ->
                    if (request.method == HttpMethod.Delete) FixtureResponse("", 204)
                    else FixtureResponse("""{"data":{"status":"complete"}}""")
                else -> error("Wrong OAuth scope")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            val methods = api.mcpOAuthMethods(conn, "same-as-provider", "/project")
            assertEquals("mcp-only", methods.integrationId)
            val attempt = api.beginMcpOAuth(conn, methods.integrationId!!, "login", null, "/project")
            api.completeMcpOAuth(conn, methods.integrationId!!, attempt.attemptId!!, "code", "/project")
            assertEquals("complete", api.mcpOAuthStatus(conn, methods.integrationId!!, attempt.attemptId!!, "/project").status)
            api.cancelMcpOAuth(conn, methods.integrationId!!, attempt.attemptId!!, "/project")
        }
    }
    @Test fun callbackUrlsRequireMatchingStateAndUnambiguousCode() {
        assertEquals("raw-code", oauthAuthorizationCode("raw-code", null))
        assertEquals("a+b", oauthAuthorizationCode("http://localhost/callback?code=a%2Bb&state=expected", "expected"))
        for (url in listOf("http://localhost/?code=x&state=wrong", "http://localhost/?code=x&code=y&state=expected", "http://localhost/?code=x")) {
            assertTrue(runCatching { oauthAuthorizationCode(url, "expected") }.isFailure)
        }
    }
}
