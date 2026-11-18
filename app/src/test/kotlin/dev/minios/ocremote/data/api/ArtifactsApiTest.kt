package dev.minios.ocremote.data.api

import dev.minios.ocremote.ui.screens.sessions.validArtifactPath
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ArtifactsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://artifacts.example", "Bearer fixture")
    private val info = """{"id":"art_1","provider":"local","sessionID":"s","title":"Page","entry":"index.html","url":"https://artifacts.example/view","time":{"created":1,"updated":2}}"""

    @Test fun artifactCreateUpdateAndReadsStayInTheSelectedLocation() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("Bearer fixture", request.headers["Authorization"])
            when (request.method) {
                HttpMethod.Post, HttpMethod.Patch -> {
                    val body = request.jsonBody(json)
                    assertEquals("s", body["sessionID"]!!.jsonPrimitive.content)
                    assertEquals("<h1>Hello</h1>", body["files"]!!.jsonObject["index.html"]!!.jsonPrimitive.content)
                    if (request.method == HttpMethod.Post) assertEquals("local", body["provider"]!!.jsonPrimitive.content)
                    else assertNull(body["provider"])
                    FixtureResponse("""{"data":$info}""")
                }
                HttpMethod.Get -> if (request.url.encodedPath.endsWith("art_1")) FixtureResponse("""{"data":{"info":$info,"files":{"index.html":"<h1>Hello</h1>"}}}""")
                    else { assertEquals("s", request.url.parameters["sessionID"]); FixtureResponse("""{"data":[$info]}""") }
                else -> FixtureResponse("", 204)
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            val created = api.saveArtifact(conn, "/project", null, "s", "Page", "index.html", mapOf("index.html" to "<h1>Hello</h1>"), "local")
            val updated = api.saveArtifact(conn, "/project", created.id, "s", "Page", "index.html", mapOf("index.html" to "<h1>Hello</h1>"), "ignored-provider")
            assertEquals(created.id, updated.id)
            assertEquals(created.url, updated.url)
            assertEquals("<h1>Hello</h1>", api.artifact(conn, "/project", created.id).files["index.html"])
            assertEquals("s", api.artifacts(conn, "/project", "s").single().sessionId)
            api.removeArtifact(conn, "/project", created.id)
        }
    }

    @Test fun editorPathsCannotEscapePreviewRootAndRequireAnExistingEntry() = runBlocking {
        for (path in listOf("../index.html", "/index.html", "a/../index.html", "a\\index.html", "a//b", "a/./b")) assertFalse(path, validArtifactPath(path))
        assertTrue(validArtifactPath("assets/app.js"))
        fixtureClient(FixtureEngine { error("Invalid entry must not be sent") }, json).use { client ->
            try { OpenCodeV2Api(client, json).saveArtifact(conn, "/p", null, "s", "Page", "missing.html", mapOf("index.html" to ""), null); fail("Missing entry accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
