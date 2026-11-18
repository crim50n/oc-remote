package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ExtensionsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://extensions.example", "Bearer fixture")

    @Test fun legacyResourcesUseClientFieldNotCompositeMapKey() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/experimental/resource", request.url.encodedPath)
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("Bearer fixture", request.headers["Authorization"])
            FixtureResponse("""{"escaped:compound:key":{"client":"actual-server","name":"Readme","uri":"docs://readme","mimeType":"text/plain"}}""")
        }
        fixtureClient(engine, json).use { client ->
            val catalog = readV1McpResources(client, json, conn, "/project")
            assertEquals("actual-server", catalog.resources.single().server)
            assertEquals("docs://readme", catalog.resources.single().uri)
            assertTrue(catalog.templates.isEmpty())
        }
    }

    @Test fun v1SkillsRetainLegacyLocationAndContent() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/skill", request.url.encodedPath)
            assertEquals("/project", request.headers["x-opencode-directory"])
            FixtureResponse("""[{"name":"review","description":"Review code","location":"/skills/review/SKILL.md","content":"# Review"}]""")
        }
        fixtureClient(engine, json).use { client ->
            val skill = readV1Skills(client, json, conn, "/project").single()
            assertEquals("/skills/review/SKILL.md", skill.sourcePath)
            assertEquals("# Review", skill.content)
        }
    }

    @Test fun v2SkillActivationUsesIdAndExplicitResume() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.method == HttpMethod.Get) {
                assertEquals("/api/skill", request.url.encodedPath)
                FixtureResponse("""{"data":[{"id":"skill-id","name":"review","path":"/skills/review","content":"Instructions"}]}""")
            } else {
                assertEquals("/api/experimental/session/s/skill", request.url.encodedPath)
                assertEquals("skill-id", request.jsonBody(json)["id"]!!.jsonPrimitive.content)
                assertEquals(true, request.jsonBody(json)["resume"]!!.jsonPrimitive.boolean)
                FixtureResponse("", 204)
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertEquals("skill-id", api.skills(conn, "/project").single().id)
            api.activateSkill(conn, "s", "skill-id")
        }
    }

    @Test fun pluginUpdateTargetsPackageReferenceNotPluginId() = runBlocking {
        val plugin = """{"id":"display-id","source":{"type":"package","target":"@vendor/plugin@latest","version":"1.0","outdated":true},"features":{"server":true},"state":{"status":"active"}}"""
        val engine = FixtureEngine { request ->
            assertEquals("/project", request.headers["x-opencode-directory"])
            when (request.url.encodedPath) {
                "/api/plugin" -> FixtureResponse("""{"data":[$plugin]}""")
                "/api/plugin/check" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertTrue(request.jsonBody(json).isEmpty())
                    FixtureResponse("""{"data":[$plugin]}""")
                }
                else -> {
                    assertEquals("/api/plugin/update", request.url.encodedPath)
                    assertEquals(JsonArray(listOf(JsonPrimitive("@vendor/plugin@latest"))), request.jsonBody(json)["targets"])
                    FixtureResponse("", 204)
                }
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertEquals("display-id", api.plugins(conn, "/project").single().id)
            val checked = api.checkPlugins(conn, "/project").single()
            api.updatePlugin(conn, checked.source.target!!, "/project")
        }
    }

    @Test fun runtimeConfigKeepsLocalArgumentsSeparateAndHeadersAsStrings() {
        val config = runtimeMcpConfig(json, false, """["python", "a file.py", "--name=hello world"]""", """{"ENV":"value"}""")
        assertEquals(3, config["command"]!!.jsonArray.size)
        assertEquals("a file.py", config["command"]!!.jsonArray[1].jsonPrimitive.content)
        assertEquals("value", config["environment"]!!.jsonObject["ENV"]!!.jsonPrimitive.content)
        try { runtimeMcpConfig(json, true, "https://example.com/mcp", """{"Authorization":123}"""); fail("Invalid header accepted") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun v2RuntimeMcpAndResourceCatalogUseLocationScope() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/project", request.headers["x-opencode-directory"])
            when (request.method) {
                HttpMethod.Put -> {
                    assertEquals("/api/experimental/mcp/tools", request.url.encodedPath)
                    assertEquals("remote", request.jsonBody(json)["config"]!!.jsonObject["type"]!!.jsonPrimitive.content)
                    FixtureResponse("", 204)
                }
                HttpMethod.Delete -> FixtureResponse("", 204)
                else -> FixtureResponse("""{"data":{"resources":[{"server":"tools","name":"Readme","uri":"file:///README","mimeType":"text/plain"}],"templates":[{"server":"tools","name":"Docs","uriTemplate":"docs://{path}"}]}}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            api.addMcp(conn, "tools", runtimeMcpConfig(json, true, "https://example.com/mcp", "{}"), "/project")
            val catalog = api.mcpResources(conn, "/project")
            assertEquals("docs://{path}", catalog.templates.single().uriTemplate)
            api.removeMcp(conn, "tools", "/project")
        }
    }

    @Test fun v1RuntimeAddUsesNameAndConfigInPostBody() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/mcp", request.url.encodedPath)
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("tools", request.jsonBody(json)["name"]!!.jsonPrimitive.content)
            assertEquals("remote", request.jsonBody(json)["config"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            FixtureResponse("""{"tools":{"status":"connected"}}""")
        }
        fixtureClient(engine, json).use { client ->
            addV1Mcp(client, conn, "tools", runtimeMcpConfig(json, true, "https://example.com/mcp", "{}"), "/project")
        }
    }

    @Test fun catalogsReportUnsupportedInsteadOfInventingEmptyLists() = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse(status = 404) }, json).use { client ->
            try { OpenCodeV2Api(client, json).plugins(conn, null); fail("Missing endpoint ignored") }
            catch (_: UnsupportedOperationException) { }
            try { readV1Skills(client, json, conn, null); fail("Missing endpoint ignored") }
            catch (_: UnsupportedOperationException) { }
        }
    }
}
