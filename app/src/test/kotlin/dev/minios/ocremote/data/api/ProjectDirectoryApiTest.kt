package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.core.readBytes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.FileAlreadyExistsException

class ProjectDirectoryApiTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://directory-fixture.example", "Bearer fixture-token")

    @Before fun resetProtocol() = ServerProtocolRegistry.clear()

    private fun api(client: HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    private suspend fun HttpRequestData.payload(): JsonObject {
        val bytes = when (val content = body) {
            is OutgoingContent.ByteArrayContent -> content.bytes()
            is OutgoingContent.ReadChannelContent -> content.readFrom().readRemaining().readBytes()
            else -> error("Unexpected request body")
        }
        return json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
    }

    private inner class Fixture(val modern: Boolean, val name: String = "new folder") {
        var beforeType: String? = null
        var afterType: String? = "directory"
        var beforeStatus = 200
        var postStatus = 200
        var processStatus = 200
        var processState = "exited"
        var deletionStatus = 200
        var created = false
        var processRead: () -> Unit = {}
        var afterCreateListing: (suspend () -> Unit)? = null
        var creationBody: JsonObject? = null
        val ptyPath = if (modern) "/api/pty" else "/pty"
        val listPath = if (modern) "/api/fs/list" else "/file"
        fun wrapped(value: String) = if (modern) """{"data":$value}""" else value
        fun info() = buildJsonObject {
            put("id", "pty_created"); put("title", "mkdir"); put("command", "mkdir")
            put("args", JsonArray(emptyList())); put("cwd", "/work")
            put("status", processState); put("pid", 42)
        }.toString()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> if (modern) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                listPath -> {
                    if (created) afterCreateListing?.invoke()
                    val relative = request.url.parameters["path"].orEmpty()
                    val segment = name.removePrefix(if (relative.isEmpty()) "" else "$relative/").substringBefore('/')
                    val entryPath = if (relative.isEmpty()) segment else "$relative/$segment"
                    val type = if (created) afterType else beforeType
                    // Actual V1 returns 500 when asked to list a missing nested directory.
                    val status = if (!created && relative.isNotEmpty() && beforeType == null) 500
                        else if (created) 200 else beforeStatus
                    val entries = if (type == null) "[]" else buildJsonArray {
                        add(buildJsonObject {
                            put("name", segment); put("path", entryPath)
                            put("type", if (entryPath == name) type else "directory"); put("ignored", false)
                        })
                    }.toString()
                    FixtureResponse(wrapped(entries), status)
                }
                ptyPath -> {
                    assertEquals(HttpMethod.Post, request.method)
                    creationBody = request.payload()
                    created = postStatus in 200..299
                    FixtureResponse(wrapped(info()), postStatus)
                }
                "$ptyPath/pty_created" -> if (request.method == HttpMethod.Delete) {
                    FixtureResponse("{}", deletionStatus)
                } else {
                    assertEquals(HttpMethod.Get, request.method)
                    processRead()
                    FixtureResponse(wrapped(info()), processStatus)
                }
                else -> error("Unexpected route: ${request.method.value} ${request.url.encodedPath}")
            }
        }
    }

    @Test fun v1AndV2CreateLiteralNamesWithoutSessionsProvidersOrSlashCommands() = runBlocking {
        for (modern in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            val name = "project ' ; $(touch SHOULD_NOT_EXIST)"
            val f = Fixture(modern, name)
            fixtureClient(f.engine, json).use { client ->
                assertEquals("/work/$name", api(client).createDirectory(conn, "/work", name))
            }
            val body = checkNotNull(f.creationBody)
            assertEquals("mkdir", body["command"]?.jsonPrimitive?.content)
            assertEquals(listOf("-p", "--", name), body["args"]?.jsonArray?.map { it.jsonPrimitive.content })
            assertEquals("/work", body["cwd"]?.jsonPrimitive?.content)
            assertEquals(1, f.engine.requests.count { it.method == HttpMethod.Post })
            assertTrue(f.engine.requests.any { it.method == HttpMethod.Delete && it.url.encodedPath.endsWith("/pty_created") })
            assertTrue(f.engine.requests.none { "/session" in it.url.encodedPath || "/provider" in it.url.encodedPath })
            assertTrue(f.engine.requests.all { it.headers[HttpHeaders.Authorization] == conn.authHeader })
            f.engine.requests.filter { it.url.encodedPath in setOf(f.listPath, f.ptyPath, "${f.ptyPath}/pty_created") }
                .forEach { assertEquals("/work", it.headers["x-opencode-directory"]) }
        }
    }

    @Test fun nestedFolderUsesStableParentScopeAndVerifiesTheLeaf() = runBlocking {
        for (modern in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            val f = Fixture(modern, "first/second")
            fixtureClient(f.engine, json).use { client ->
                assertEquals("/work/first/second", api(client).createDirectory(conn, "/work/", "first//second"))
            }
            assertTrue(f.engine.requests.any { it.url.encodedPath == f.listPath && it.url.parameters["path"] == "first" })
            f.engine.requests.takeWhile { it.method != HttpMethod.Post }.filter { it.url.encodedPath == f.listPath }.forEach {
                assertEquals("", it.url.parameters["path"])
            }
        }
    }

    @Test fun existingDirectoryIsIdempotentWithoutStartingAProcess() = runBlocking {
        val f = Fixture(false).apply { beforeType = "directory" }
        fixtureClient(f.engine, json).use { client ->
            assertEquals("/work/new folder", api(client).createDirectory(conn, "/work", "new folder"))
        }
        assertTrue(f.engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun existingFileIsNotReportedAsACreatedDirectory() = runBlocking {
        val f = Fixture(false).apply { beforeType = "file" }
        fixtureClient(f.engine, json).use { client ->
            val error = runCatching { api(client).createDirectory(conn, "/work", "new folder") }.exceptionOrNull()
            assertTrue(error is FileAlreadyExistsException)
        }
        assertTrue(f.engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun httpSuccessAndAnEmptyListingDoNotProveDirectoryCreation() = runBlocking {
        val f = Fixture(true).apply { afterType = null }
        fixtureClient(f.engine, json).use { client ->
            val error = runCatching { api(client).createDirectory(conn, "/work", "new folder") }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
        }
        assertTrue(f.engine.requests.any { it.method == HttpMethod.Delete })
        assertEquals(1, f.engine.requests.count { it.method == HttpMethod.Post })
    }

    @Test fun legacyExitBetweenListingAndProcessReadGetsOneFinalDirectoryCheck() = runBlocking {
        val f = Fixture(false).apply {
            afterType = null; processStatus = 404; deletionStatus = 404
            processRead = { afterType = "directory" }
        }
        fixtureClient(f.engine, json).use { client ->
            assertEquals("/work/new folder", api(client).createDirectory(conn, "/work", "new folder"))
        }
    }

    @Test fun traversalAndControlCharactersFailBeforeAnyNetworkOrMutation() = runBlocking {
        val f = Fixture(false)
        fixtureClient(f.engine, json).use { client ->
            val api = api(client)
            for (name in listOf("", " ", ".", "..", "../outside", "first/../../outside", "first/./second", "x\u0000y", "x\ny")) {
                assertTrue(runCatching { api.createDirectory(conn, "/work", name) }.exceptionOrNull() is IllegalArgumentException)
            }
        }
        assertTrue(f.engine.requests.isEmpty())
    }

    @Test fun creationFailureDoesNotInvokeAnyFallbackCommand() = runBlocking {
        val f = Fixture(false).apply { postStatus = 500 }
        fixtureClient(f.engine, json).use { client ->
            assertNotNull(runCatching { api(client).createDirectory(conn, "/work", "new folder") }.exceptionOrNull())
        }
        assertEquals(1, f.engine.requests.count { it.method == HttpMethod.Post })
        assertTrue(f.engine.requests.none { it.method == HttpMethod.Delete })
    }

    @Test fun authenticationFailureIsNotTreatedAsAnAbsentFolder() = runBlocking {
        val f = Fixture(false).apply { beforeStatus = 401 }
        fixtureClient(f.engine, json).use { client ->
            assertTrue(runCatching { api(client).createDirectory(conn, "/work", "new folder") }
                .exceptionOrNull() is ServerAuthenticationException)
        }
        assertTrue(f.engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun missingSelectedParentIsNotReinterpretedAsAnEmptyDirectory() = runBlocking {
        val f = Fixture(false).apply { beforeStatus = 404 }
        fixtureClient(f.engine, json).use { client ->
            val error = runCatching { api(client).createDirectory(conn, "/work", "new folder") }.exceptionOrNull()
            assertEquals(404, (error as OpenCodeHttpException).statusCode)
        }
        assertTrue(f.engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun processProbeFailurePropagatesAndStillRemovesOnlyTheOwnedPty() = runBlocking {
        val f = Fixture(true).apply { afterType = null; processStatus = 503 }
        fixtureClient(f.engine, json).use { client ->
            val error = runCatching { api(client).createDirectory(conn, "/work", "new folder") }.exceptionOrNull()
            assertEquals(503, (error as OpenCodeHttpException).statusCode)
        }
        assertEquals(listOf("/api/pty/pty_created"), f.engine.requests.filter { it.method == HttpMethod.Delete }.map { it.url.encodedPath })
    }

    @Test fun cancellationCleansUpWithoutStartingAnotherProcess() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val f = Fixture(true).apply {
            afterCreateListing = { entered.complete(Unit); awaitCancellation() }
        }
        fixtureClient(f.engine, json).use { client ->
            val job = launch { api(client).createDirectory(conn, "/work", "new folder") }
            withTimeout(5_000) { entered.await() }
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        }
        assertEquals(1, f.engine.requests.count { it.method == HttpMethod.Post })
        assertEquals(listOf("/api/pty/pty_created"), f.engine.requests.filter { it.method == HttpMethod.Delete }.map { it.url.encodedPath })
    }

    @Test fun windowsPathUsesALiteralPowerShellString() = runBlocking {
        val name = "a'b; $(touch nope)"
        val f = Fixture(true, name)
        fixtureClient(f.engine, json).use { client ->
            assertEquals("C:/Work/$name", api(client).createDirectory(conn, "C:\\Work", name))
        }
        val body = checkNotNull(f.creationBody)
        assertEquals("powershell.exe", body["command"]?.jsonPrimitive?.content)
        val args = body["args"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals("[System.IO.Directory]::CreateDirectory('C:/Work/a''b; $(touch nope)') | Out-Null", args.last())
    }

    @Test fun interactiveTerminalDefaultsRemainUnchanged() = runBlocking {
        for (modern in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            val f = Fixture(modern)
            fixtureClient(f.engine, json).use { client -> api(client).createPty(conn, "Terminal", "/work", "/work") }
            assertNull(f.creationBody?.get("command"))
            assertNull(f.creationBody?.get("args"))
        }
    }
}
