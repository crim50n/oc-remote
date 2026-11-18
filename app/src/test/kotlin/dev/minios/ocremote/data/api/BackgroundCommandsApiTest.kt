package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.BackgroundCommand
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BackgroundCommandsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://commands-fixture.example", "Bearer fixture-only")
    private val command = BackgroundCommand("job", "child", "sh_shell", "./gradlew test", "Build", "running", 10)
    private fun shell(owner: String = "child", id: String = "sh_shell", command: String = "./gradlew test",
        directory: String = "/child", status: String = "running", exit: String = "") =
        """{"location":{"directory":"$directory"},"data":{"id":"$id","status":"$status",
           "command":"$command","cwd":"/child","shell":"bash","file":"/capture",
           "metadata":{"sessionID":"$owner"},"time":{"started":9}$exit}}"""

    @Test fun exactShellKindAndDescendantScopeRetainsEveryReleasedStatus() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/experimental/job", request.url.encodedPath)
            assertEquals("parent /?%", request.url.parameters["sessionID"])
            assertEquals("shell", request.url.parameters["kind"])
            assertEquals("true", request.url.parameters["descendants"])
            assertNull(request.url.parameters["status"])
            assertNull(request.headers["x-opencode-directory"])
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            FixtureResponse("""{"data":[${listOf("running", "completed", "error", "cancelled", "future").mapIndexed { i, status ->
                """{"kind":"shell","id":"job$i","sessionID":"child","shellID":"sh_$i",
                "command":"./gradlew test","title":"Build","status":"$status","time":{"started":$i}}"""
            }.joinToString(",")},{"kind":"subagent","id":"ignored"}]}""")
        }
        fixtureClient(engine, json).use {
            val jobs = BackgroundCommandsApi(it, json).list(conn, "parent /?%")!!
            assertEquals(listOf("running", "completed", "error", "cancelled", "future"), jobs.map { it.status })
            assertEquals("child", jobs.first().sessionId)
            assertEquals("sh_0", jobs.first().shellId)
        }
    }

    @Test fun unsupportedIsDistinctFromEmptyAuthMissingParentAndMalformedResponses() = runBlocking {
        for (response in listOf(FixtureResponse("Not Found", 404), FixtureResponse("", 405), FixtureResponse("", 501),
            FixtureResponse("""{"error":{"kind":"RouteNotFoundError"}}""", 404))) {
            fixtureClient(FixtureEngine { response }, json).use {
                assertNull(BackgroundCommandsApi(it, json).list(conn, "parent"))
            }
        }
        fixtureClient(FixtureEngine { FixtureResponse("""{"data":[]}""") }, json).use {
            assertEquals(emptyList<BackgroundCommand>(), BackgroundCommandsApi(it, json).list(conn, "parent"))
        }
        for (response in listOf(FixtureResponse("""{"error":{"kind":"SessionNotFoundError"}}""", 404),
            FixtureResponse("<proxy>", 404), FixtureResponse("{}", 401), FixtureResponse("{}", 403),
            FixtureResponse("{}"), FixtureResponse("""{"data":[{"kind":"shell"}]}"""))) {
            fixtureClient(FixtureEngine { response }, json).use {
                try { BackgroundCommandsApi(it, json).list(conn, "parent"); fail("Invalid response accepted") }
                catch (_: IOException) { }
                catch (_: OpenCodeHttpException) { }
                catch (_: ServerAuthenticationException) { }
            }
        }
    }

    @Test fun ownerAncestryAndShellMetadataAreValidatedBeforePagedOutput() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/api/session/child" -> FixtureResponse("""{"data":{"id":"child","parentID":"parent","location":{"directory":"/child"}}}""")
                "/api/session/parent" -> FixtureResponse("""{"data":{"id":"parent","location":{"directory":"/parent"}}}""")
                "/api/shell/sh_shell" -> {
                    assertEquals("/child", request.headers["x-opencode-directory"])
                    FixtureResponse(shell(status = "exited", exit = ""","exit":7"""))
                }
                "/api/shell/sh_shell/output" -> {
                    assertEquals("/child", request.headers["x-opencode-directory"])
                    assertEquals("4", request.url.parameters["cursor"])
                    assertEquals("65536", request.url.parameters["limit"])
                    FixtureResponse("""{"location":{"directory":"/child"},"data":{"output":"log","cursor":7,"size":9,"truncated":false}}""")
                }
                else -> error("Unexpected route ${request.url}")
            }
        }
        fixtureClient(engine, json).use {
            val api = BackgroundCommandsApi(it, json)
            val target = api.resolve(conn, "parent", command)
            assertEquals(7.0, target.shell.exit)
            assertEquals("log", api.output(conn, target, 4).output)
        }
        assertEquals(0, engine.requests.count { it.method != HttpMethod.Get })
    }

    @Test fun wrongFamilyOrShellIdentityNeverReadsOutput() = runBlocking {
        for (badShell in listOf(shell(owner = "foreign"), shell(id = "sh_foreign"),
            shell(command = "other"), shell(directory = "/foreign"))) {
            val engine = FixtureEngine { request -> when (request.url.encodedPath) {
                "/api/session/child" -> FixtureResponse("""{"data":{"id":"child","parentID":"parent","location":{"directory":"/child"}}}""")
                "/api/session/parent" -> FixtureResponse("""{"data":{"id":"parent","location":{"directory":"/parent"}}}""")
                "/api/shell/sh_shell" -> FixtureResponse(badShell)
                else -> error("Output must not be read")
            } }
            fixtureClient(engine, json).use {
                try { BackgroundCommandsApi(it, json).resolve(conn, "parent", command); fail("Identity accepted") }
                catch (_: IOException) { }
            }
        }
        val engine = FixtureEngine { FixtureResponse("""{"data":{"id":"child","location":{"directory":"/child"}}}""") }
        fixtureClient(engine, json).use {
            try { BackgroundCommandsApi(it, json).resolve(conn, "parent", command); fail("Foreign root accepted") }
            catch (_: IOException) { }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun cancellationAndMalformedOutputCursorAreNotEmptySuccess() = runBlocking {
        fixtureClient(FixtureEngine { throw CancellationException("cancel") }, json).use {
            try { BackgroundCommandsApi(it, json).list(conn, "parent"); fail("Cancellation swallowed") }
            catch (_: CancellationException) { }
        }
        val engine = FixtureEngine { request -> if (request.url.encodedPath.endsWith("/output"))
            FixtureResponse("""{"location":{"directory":"/child"},"data":{"output":"bad","cursor":2,"size":1,"truncated":false}}""")
            else FixtureResponse(shell()) }
        fixtureClient(engine, json).use {
            val api = BackgroundCommandsApi(it, json)
            val target = BackgroundCommandsApi.Target("parent", command, "/child",
                json.decodeFromJsonElement(dev.minios.ocremote.domain.model.ServerShellJob.serializer(),
                    json.parseToJsonElement(shell()).let { it as kotlinx.serialization.json.JsonObject }.getValue("data")))
            try { api.output(conn, target, 0); fail("Malformed cursor accepted") }
            catch (_: IOException) { }
        }
    }
}
