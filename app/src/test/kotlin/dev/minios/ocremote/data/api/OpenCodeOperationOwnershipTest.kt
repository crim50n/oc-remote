package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.HttpClient
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.core.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class OpenCodeOperationOwnershipTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://operation-fixture.example", "Bearer fixture-token")

    @Before fun resetProtocol() = ServerProtocolRegistry.clear()

    private fun api(client: HttpClient, transfers: HttpClient = client): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context),
            transferClient = transfers)
    }

    @Test fun legacyBinaryDownloadKeepsWorkspaceScopeAndAcknowledgesBytes() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse(status = 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/file/content" -> {
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    assertEquals("/project", request.url.parameters["directory"])
                    assertEquals("workspace-1", request.url.parameters["workspace"])
                    assertEquals("bin/report", request.url.parameters["path"])
                    FixtureResponse("""{"type":"binary","content":"aGVsbG8=","encoding":"base64","mimeType":"application/octet-stream"}""")
                }
                else -> error("Unexpected legacy route")
            }
        }
        fixtureClient(engine, json).use { client ->
            val output = ByteArrayOutputStream()
            val progress = mutableListOf<Pair<Long, Long?>>()
            val mime = api(client).workspaceFiles.download(
                conn, "bin/report", "/project", output, base64Encoded = true, workspaceId = "workspace-1",
            ) { bytes, total -> progress += bytes to total }
            assertEquals("hello", output.toString("UTF-8"))
            assertEquals("application/octet-stream", mime)
            assertEquals(5L to 5L, progress.last())
        }
    }

    @Test fun modernUploadValidatesBeforeDispatchAndUsesOnlyTransferClient() = runBlocking {
        val normal = FixtureEngine { request ->
            check(request.url.encodedPath == "/api/info") { "Upload must not use the ordinary client" }
            FixtureResponse("""{"version":"2.2.5"}""")
        }
        var checked = false
        val transfer = FixtureEngine { request ->
            assertTrue("Current-scope check must run before upload", checked)
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/experimental/fs/write", request.url.encodedPath)
            assertEquals("report.txt", request.url.parameters["path"])
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            coroutineScope {
                val channel = io.ktor.utils.io.ByteChannel(autoFlush = true)
                val writer = launch {
                    try { (request.body as OutgoingContent.WriteChannelContent).writeTo(channel) }
                    finally { channel.close(null) }
                }
                assertEquals("report", channel.readRemaining().readBytes().toString(Charsets.UTF_8))
                writer.join()
            }
            FixtureResponse("""{"data":{"path":"/project/report.txt"}}""")
        }
        fixtureClient(normal, json).use { ordinary ->
            fixtureClient(transfer, json).use { streaming ->
                val files = api(ordinary, streaming).workspaceFiles
                val input = "report".byteInputStream()
                try {
                    files.upload(conn, "report.txt", "/project", input, workspaceId = "legacy",
                        beforeDispatch = { fail("Invalid workspace must not reach dispatch") }) {}
                    fail("Legacy workspace must be rejected for V2")
                } catch (_: UnsupportedOperationException) {
                    assertTrue(transfer.requests.isEmpty())
                }
                try {
                    files.upload(conn, "report.txt", "/project", input,
                        beforeDispatch = { throw CancellationException("Retired scope") }) {}
                    fail("Retired upload must not be dispatched")
                } catch (_: CancellationException) {
                    assertTrue(transfer.requests.isEmpty())
                }
                var written = 0L
                files.upload(conn, "report.txt", "/project", input, beforeDispatch = { checked = true }) { written = it }
                assertEquals(6L, written)
                assertEquals(listOf("/api/info"), normal.requests.map { it.url.encodedPath })
                assertEquals(1, transfer.requests.size)
            }
        }
    }

    @Test fun legacyHistoryUsesScopedCursorButExportKeepsCompleteRawDocument() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse(status = 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/session/ses_history" -> FixtureResponse("""{"id":"ses_history","extra":"preserved"}""")
                "/session/ses_history/message" ->
                    FixtureResponse("[]", headers = io.ktor.http.headersOf("X-Next-Cursor", "next-1"))
                else -> error("Unexpected history route")
            }
        }
        fixtureClient(engine, json, withTimeouts = true).use { client ->
            val api = api(client)
            val page = api.listMessagesPage(conn, "ses_history", 2, "before-1", "/project", "workspace-1")
            assertTrue(page.messages.isEmpty())
            assertEquals("next-1", page.nextCursor)
            val scopedRead = engine.requests.last()
            assertEquals("/session/ses_history/message", scopedRead.url.encodedPath)
            assertEquals("2", scopedRead.url.parameters["limit"])
            assertEquals("before-1", scopedRead.url.parameters["before"])
            assertEquals("workspace-1", scopedRead.url.parameters["workspace"])
            assertEquals("/project", scopedRead.headers["x-opencode-directory"])
            val output = ByteArrayOutputStream()
            val progress = mutableListOf<Long>()
            api.sessionHistory.exportToStream(conn, "ses_history", output) { progress += it }
            assertEquals("""{"info":{"id":"ses_history","extra":"preserved"},"messages":[]}""", output.toString("UTF-8"))
            assertEquals(output.size().toLong(), progress.last())
            assertTrue(progress.zipWithNext().all { (before, after) -> before < after })
            assertTrue(engine.requests.last().url.parameters.names().isEmpty())
        }
    }

    @Test fun sessionMediaCannotTurnAnExternalUrlIntoAnAuthenticatedRequest() = runBlocking {
        val body = "fixture media"
        val hash = MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).joinToString("") { "%02x".format(it) }
        val engine = FixtureEngine { request ->
            assertEquals("operation-fixture.example", request.url.host)
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/experimental/media/$hash" -> FixtureResponse(body)
                else -> error("Unexpected media route")
            }
        }
        fixtureClient(engine, json).use { client ->
            val media = api(client).sessionMedia
            val output = ByteArrayOutputStream()
            try {
                media.download(conn, "https://external.example/image", output) { _, _ -> }
                fail("External URL was accepted as a media reference")
            } catch (_: IllegalArgumentException) {
                assertEquals(listOf("/api/info"), engine.requests.map { it.url.encodedPath })
                assertEquals(0, output.size())
            }
            media.download(conn, "media:$hash", output, maxBytes = 64) { _, _ -> }
            assertEquals(body, output.toString("UTF-8"))
        }
    }
}
