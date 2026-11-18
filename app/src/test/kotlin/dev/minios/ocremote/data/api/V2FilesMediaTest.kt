package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class V2FilesMediaTest {
    @Test fun fileChangesMatchOnlyTheSameResolvedServerPath() {
        assertTrue(sameServerFile("src/file.kt", "/project", "file.kt", "/project/src"))
        assertTrue(sameServerFile("src\\File.kt", "C:\\Project", "c:/project/src/file.kt", "C:/Project"))
        assertFalse(sameServerFile("file.kt", "/project", "file.kt", "/other"))
        assertFalse(sameServerFile("File.kt", "/project", "file.kt", "/project"))
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://files.example", "Bearer fixture")
    private val hash = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"

    @Test fun watchUsesReadConfinementAndOlderServersCanDecline() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/experimental/fs/watch", request.url.encodedPath)
            assertEquals("/project/src", request.headers["x-opencode-directory"])
            assertEquals("file.kt", request.jsonBody(json)["path"]!!.jsonPrimitive.content)
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client ->
            assertTrue(OpenCodeV2Api(client, json).watchFile(conn, "src/file.kt", "/project"))
        }
        fixtureClient(FixtureEngine { FixtureResponse(status = 404) }, json).use { client ->
            assertFalse(OpenCodeV2Api(client, json).watchFile(conn, "file", "/project"))
        }
    }

    @Test fun mediaUsesAuthenticatedBlobEndpointAndVerifiesContentHash() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/experimental/media/$hash", request.url.encodedPath)
            assertEquals("Bearer fixture", request.headers["Authorization"])
            FixtureResponse("hello")
        }
        val bytes = ByteArrayOutputStream()
        fixtureClient(engine, json).use { client ->
            downloadV2Media(client, conn, "media:$hash", bytes, 32, { _, _ -> })
        }
        assertEquals("hello", bytes.toString("UTF-8"))
    }

    @Test fun invalidReferenceNeverBecomesAnAuthenticatedRequest() = runBlocking {
        val engine = FixtureEngine { error("Unexpected network request") }
        fixtureClient(engine, json).use { client ->
            for (value in listOf("media:../secret", "https://other.example/$hash", "media:${hash.uppercase()}")) {
                try { downloadV2Media(client, conn, value, ByteArrayOutputStream(), 32, { _, _ -> }); fail("Invalid reference accepted") }
                catch (_: IllegalArgumentException) { }
            }
        }
        assertTrue(engine.requests.isEmpty())
    }

    @Test fun badHashAndOversizedPreviewFail() = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse("wrong bytes") }, json).use { client ->
            try { downloadV2Media(client, conn, "media:$hash", ByteArrayOutputStream(), 32, { _, _ -> }); fail("Hash mismatch accepted") }
            catch (_: IllegalArgumentException) { }
        }
        fixtureClient(FixtureEngine { FixtureResponse("hello") }, json).use { client ->
            try { downloadV2Media(client, conn, "media:$hash", ByteArrayOutputStream(), 2, { _, _ -> }); fail("Limit ignored") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun messageReadOptsInAndKeepsMediaReferenceForLazyLoading() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("experimental-media-uri", request.headers["X-OpenCode-Capabilities"])
            FixtureResponse("""{"data":{"id":"m","type":"user","text":"image","time":{"created":1},"files":[{"mime":"image/png","name":"image.png","uri":"media:$hash"}]}}""")
        }
        fixtureClient(engine, json).use { client ->
            val message = OpenCodeV2Api(client, json).message(conn, "s", "m")
            val file = message.parts.filterIsInstance<dev.minios.ocremote.domain.model.Part.File>().single()
            assertEquals("media:$hash", file.url)
            val prompt = v2PromptBody("new", listOf(PromptPart(type = "file", url = file.url, filename = file.filename)))
            assertTrue(prompt.toString().contains("media:$hash"))
        }
        assertEquals(1, engine.requests.size)
    }
}
