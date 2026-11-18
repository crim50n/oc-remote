package dev.minios.ocremote.data.api

import io.ktor.client.request.HttpRequestData
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class LegacyPatchApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://patch.example", "Bearer fixture-token")
    @Before fun reset() = ServerProtocolRegistry.clear()
    @After fun cleanup() = ServerProtocolRegistry.clear()

    private fun protocol(request: HttpRequestData): FixtureResponse? = when (request.url.encodedPath) {
        "/api/info" -> FixtureResponse("{}", 404)
        "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
        else -> null
    }

    private fun raw(text: String, length: Int? = null) = FixtureResponse(text, headers = Headers.build {
        append(HttpHeaders.ContentType, "text/x-diff; charset=utf-8")
        length?.let { append(HttpHeaders.ContentLength, it.toString()) }
    })

    @Test fun rawTextAndApplyUseExactInstanceScopeAndWireTypes(): Unit = runBlocking {
        val patch = "diff --git a/hello.txt b/hello.txt\n--- a/hello.txt\n+++ b/hello.txt\n@@ -1 +1 @@\n-old\n+Привет 😀\n"
        val engine = FixtureEngine { request ->
            protocol(request) ?: run {
                assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
                assertEquals("/project path", request.url.parameters["directory"])
                assertEquals("/project path", request.headers["x-opencode-directory"])
                assertEquals("remote-workspace", request.url.parameters["workspace"])
                assertEquals(setOf("directory", "workspace"), request.url.parameters.names())
                when (request.url.encodedPath) {
                    "/vcs/diff/raw" -> { assertEquals(HttpMethod.Get, request.method); raw(patch) }
                    "/vcs/apply" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        assertEquals(setOf("patch"), request.jsonBody(json).keys)
                        assertEquals(patch, request.jsonBody(json)["patch"]!!.jsonPrimitive.content)
                        FixtureResponse("""{"applied":true}""")
                    }
                    else -> error("Unexpected route")
                }
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = LegacyPatchApi(client, json)
            assertEquals(patch, api.raw(conn, "/project path", "remote-workspace"))
            assertTrue(api.apply(conn, "/project path", "remote-workspace", patch))
        }
    }

    @Test fun nonGitRawEmptyIsNotAnUnsupportedEndpoint(): Unit = runBlocking {
        fixtureClient(FixtureEngine { protocol(it) ?: raw("") }, json).use { client ->
            assertEquals("", LegacyPatchApi(client, json).raw(conn, "/project", null))
        }
    }

    @Test fun rawRejectsJsonHtmlAndOversizedBodiesWithOrWithoutLength(): Unit = runBlocking {
        val responses = listOf(FixtureResponse("\"not raw\""),
            FixtureResponse("<html>UI</html>", headers = headersOf(HttpHeaders.ContentType, "text/html")),
            raw("a", MAX_WORKSPACE_PATCH_BYTES + 1), raw("a".repeat(MAX_WORKSPACE_PATCH_BYTES + 1)))
        responses.forEachIndexed { index, response ->
            fixtureClient(FixtureEngine { protocol(it) ?: response }, json).use { client ->
                try { LegacyPatchApi(client, json).raw(conn, "/project", null); fail("Expected rejection") }
                catch (e: Exception) {
                    if (index < 2) assertTrue(e is PatchFormatException) else assertTrue(e is PatchSizeException)
                }
            }
        }
    }

    @Test fun sourceReaderUsesByteCapRejectsInvalidUtf8AndNeverReadsPastCapPlusOne(): Unit = runBlocking {
        val exact = "я".repeat(MAX_WORKSPACE_PATCH_BYTES / 2)
        assertEquals(exact, readWorkspacePatch(ByteArrayInputStream(exact.toByteArray())))
        var read = 0
        val endless = object : InputStream() {
            override fun read(): Int { read++; return 65 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill(65, off, off + len); read += len; return len
            }
        }
        try { readWorkspacePatch(endless); fail("Expected size error") } catch (_: PatchSizeException) { }
        assertEquals(MAX_WORKSPACE_PATCH_BYTES + 1, read)
        try { readWorkspacePatch(ByteArrayInputStream(byteArrayOf(0xc3.toByte()))); fail("Expected UTF-8 error") }
        catch (_: PatchFormatException) { }
    }

    @Test fun applyBoundsInputBeforeNetworkAndRequiresBooleanAcknowledgement(): Unit = runBlocking {
        val engine = FixtureEngine { error("Oversized input must not make any request") }
        fixtureClient(engine, json).use { client ->
            try { LegacyPatchApi(client, json).apply(conn, "/p", null, "😀".repeat(MAX_WORKSPACE_PATCH_BYTES / 4 + 1)); fail() }
            catch (_: PatchSizeException) { }
            assertTrue(engine.requests.isEmpty())
        }
        listOf("{}", """{"applied":"true"}""", "[]", """{"applied":1}""").forEach { body ->
            fixtureClient(FixtureEngine { protocol(it) ?: FixtureResponse(body) }, json).use { client ->
                try { LegacyPatchApi(client, json).apply(conn, "/p", null, "patch"); fail("Invalid acknowledgement") }
                catch (_: PatchFormatException) { }
            }
        }
        fixtureClient(FixtureEngine { protocol(it) ?: FixtureResponse("""{"applied":false}""") }, json).use { client ->
            assertFalse(LegacyPatchApi(client, json).apply(conn, "/p", null, "patch"))
        }
    }

    @Test fun typedApplyFailuresRetainOnlyReasonNeverServerMessage(): Unit = runBlocking {
        for (reason in listOf("non-git", "not-clean")) {
            fixtureClient(FixtureEngine { protocol(it) ?: FixtureResponse(
                """{"name":"VcsApplyError","data":{"reason":"$reason","message":"SECRET_PATCH_CONTENT"}}""", 400)
            }, json).use { client ->
                try { LegacyPatchApi(client, json).apply(conn, "/p", null, "patch"); fail("Expected typed error") }
                catch (e: VcsApplyException) {
                    assertEquals(reason, e.reason)
                    assertFalse(e.toString().contains("SECRET"))
                    assertNull(e.cause)
                }
            }
        }
    }

    @Test fun typedFailureMetadataIsBoundedAndUnknownReasonsAreNotInvented(): Unit = runBlocking {
        for (body in listOf("""{"name":"VcsApplyError","data":{"reason":"future-reason"}}""",
            """{"name":"VcsApplyError","data":{"reason":"non-git","message":"${"x".repeat(70_000)}"}}""",
            "[".repeat(100) + "0" + "]".repeat(100))) {
            fixtureClient(FixtureEngine { protocol(it) ?: FixtureResponse(body, 400) }, json).use { client ->
                try { LegacyPatchApi(client, json).apply(conn, "/p", null, "patch"); fail() }
                catch (e: Exception) { assertTrue(e is OpenCodeHttpException || e is PatchFormatException) }
            }
        }
    }

    @Test fun authMissingAndOutageRemainDistinctFromApplyFailures(): Unit = runBlocking {
        for ((code, availability) in listOf(401 to dev.minios.ocremote.domain.model.FeatureAvailability.AUTHENTICATION_REQUIRED,
            403 to dev.minios.ocremote.domain.model.FeatureAvailability.RESTRICTED,
            404 to dev.minios.ocremote.domain.model.FeatureAvailability.UNSUPPORTED,
            503 to dev.minios.ocremote.domain.model.FeatureAvailability.SERVICE_UNAVAILABLE)) {
            fixtureClient(FixtureEngine { protocol(it) ?: FixtureResponse("{}", code) }, json).use { client ->
                try { LegacyPatchApi(client, json).apply(conn, "/p", null, "patch"); fail() }
                catch (e: Exception) { assertEquals(availability, apiFailureAvailability(e)) }
            }
        }
    }

    @Test fun v2NeverReceivesInventedRawOrApplyRoutes(): Unit = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/info", request.url.encodedPath)
            FixtureResponse("""{"version":"2.2.5"}""")
        }
        fixtureClient(engine, json).use { client ->
            val api = LegacyPatchApi(client, json)
            try { api.raw(conn, "/p", null); fail() } catch (_: UnsupportedOperationException) { }
            try { api.apply(conn, "/p", null, "patch"); fail() } catch (_: UnsupportedOperationException) { }
            assertEquals(1, engine.requests.size)
        }
    }
}
