package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.BackgroundCommand
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BackgroundCommandsApiTest {
    @Test fun cancellationBodyIsEmptyAndCannotBeReplayedByOkHttp() {
        val convert = Class.forName("io.ktor.client.engine.okhttp.OkHttpEngineKt").getMethod(
            "convertToOkHttpBody", OutgoingContent::class.java, kotlin.coroutines.CoroutineContext::class.java,
        )
        val body = convert.invoke(null, OneShotEmptyRequestBody(), kotlin.coroutines.EmptyCoroutineContext) as okhttp3.RequestBody
        assertEquals(0L, body.contentLength())
        assertTrue(body.isOneShot())
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://commands-fixture.example", "Bearer fixture-only")
    private val command = BackgroundCommand("job", "child", "sh_shell", "./gradlew test", "Build", "running", 10)
    private val selectedCommand = command.copy(sessionId = "parent")

    @Test fun rateLimitedCancellationIsAnExplicitRejection() = runBlocking {
        val engine = cancelFixture(post = FixtureResponse(status = 429))
        fixtureClient(engine, json).use {
            assertEquals(BackgroundCommandsApi.CancelResult.REJECTED,
                cancellationApi(it).cancel(conn, "parent", "/parent", selectedCommand, "/parent") { true })
        }
        assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
    }
    private fun cancellationApi(client: io.ktor.client.HttpClient) = BackgroundCommandsApi(client, json, client)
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
                """{"kind":"shell","id":"job$i","sessionID":"parent /?%","shellID":"sh_$i",
                "command":"./gradlew test","title":"Build","status":"$status","time":{"started":$i}}"""
            }.joinToString(",")},{"kind":"subagent","id":"ignored"}]}""")
        }
        fixtureClient(engine, json).use {
            val jobs = BackgroundCommandsApi(it, json).list(conn, "parent /?%")!!
            assertEquals(listOf("running", "completed", "error", "cancelled", "future"), jobs.map { it.status })
            assertEquals("parent /?%", jobs.first().sessionId)
            assertEquals("sh_0", jobs.first().shellId)
        }
    }

    @Test fun standaloneCommandsAreLocalAndOnlySettledVerifiedDescendantsAppearInHistory() = runBlocking {
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/experimental/job" -> {
                    assertEquals("true", request.url.parameters["descendants"])
                    val rows = listOf("parent" to "running", "child-a" to "running", "child-b" to "completed",
                        "nested" to "error", "unrelated" to "completed", "hidden" to "cancelled")
                    FixtureResponse(rows.joinToString(",", """{"data":[""", "]}") { (id, status) ->
                        """{"kind":"shell","id":"job-$id","sessionID":"$id","shellID":"shell-$id","command":"check","status":"$status","time":{"started":1}}"""
                    })
                }
                "/api/session/hidden" -> FixtureResponse("{}", 403)
                else -> {
                    val id = request.url.encodedPath.substringAfterLast('/')
                    val parent = when (id) {
                        "child-a", "child-b" -> """"parentID":"parent","""
                        "nested" -> """"parentID":"child-a","""
                        else -> ""
                    }
                    FixtureResponse("""{"data":{"id":"$id",$parent"title":"Task $id","location":{"directory":"/$id"}}}""")
                }
            }
        }
        fixtureClient(engine, json).use {
            val api = BackgroundCommandsApi(it, json)
            assertEquals(listOf("parent" to "running", "child-b" to "completed", "nested" to "error"),
                api.list(conn, "parent")!!.map { it.sessionId to it.status })
            assertEquals(listOf("child-a" to "running", "nested" to "error"),
                api.list(conn, "child-a")!!.map { it.sessionId to it.status })
            assertEquals(setOf("nested"), api.retainedOwners(conn, "child-a", setOf("child-b", "nested", "hidden")))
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

    private fun observedJob(
        id: String = "job",
        owner: String = "parent",
        shellId: String = "sh_shell",
        status: String = "running",
        time: String = """{"started":10}""",
        command: String = "./gradlew test",
    ) = """{"kind":"shell","id":"$id","sessionID":"$owner","shellID":"$shellId",
        "command":"$command","status":"$status","time":$time}"""

    private fun cancelFixture(
        jobs: String = observedJob(),
        sessionResponseId: String = "parent",
        parentLocation: String = "/parent",
        shellResponse: String = shell(owner = "parent", directory = "/parent"),
        version: String = "2.4.1",
        post: FixtureResponse = FixtureResponse("", 204),
    ) = FixtureEngine { request ->
        assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
        if (request.method == HttpMethod.Post) {
            assertNull(request.headers["x-opencode-directory"])
            assertTrue(request.url.parameters.isEmpty())
            assertTrue(request.body is OneShotEmptyRequestBody)
            assertEquals(0L, (request.body as OutgoingContent.ReadChannelContent).contentLength)
            post
        } else {
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"$version"}""")
                "/api/session/parent" ->
                    FixtureResponse("""{"data":{"id":"$sessionResponseId","location":{"directory":"$parentLocation"}}}""")
                "/api/shell/sh_shell" -> {
                    assertEquals("/parent", request.headers["x-opencode-directory"])
                    FixtureResponse(shellResponse)
                }
                "/api/experimental/job" -> {
                    assertEquals("parent", request.url.parameters["sessionID"])
                    assertEquals("shell", request.url.parameters["kind"])
                    assertEquals("true", request.url.parameters["descendants"])
                    FixtureResponse("""{"data":[$jobs]}""")
                }
                else -> error("Unexpected cancellation preflight route ${request.url.encodedPath}")
            }
        }
    }

    @Test fun exactVerifiedJobGetsOneBodylessPostToJobIdNotShellId() = runBlocking {
        val engine = cancelFixture(jobs = observedJob(id = "job/42?"))
        fixtureClient(FixtureEngine { error("Cancellation must use the exact transport") }, json).use { ordinary ->
            fixtureClient(engine, json).use { exact ->
                val api = BackgroundCommandsApi(ordinary, json, cancellationClient = exact)
                assertEquals(BackgroundCommandsApi.CancelResult.ACKNOWLEDGED,
                    api.cancel(conn, "parent", "/parent", selectedCommand.copy(id = "job/42?"), "/parent") { true })
            }
        }
        assertEquals(listOf("/api/info", "/api/session/parent", "/api/shell/sh_shell",
            "/api/experimental/job", "/api/experimental/job/job%2F42%3F/cancel"),
            engine.requests.map { it.url.encodedPath })
        assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        assertFalse(engine.requests.any { it.method == HttpMethod.Delete })
    }

    @Test fun retainedTerminalGenerationsOfTheSameStockShellDoNotBlockTheExactActiveRun() = runBlocking {
        val selected = selectedCommand.copy(id = selectedCommand.shellId)
        val active = observedJob(id = selected.id)
        val historical = observedJob(id = selected.id, status = "completed", time = """{"started":4,"completed":9}""")
        for (jobs in listOf("$historical,$active", "$active,$historical")) {
            val engine = cancelFixture(jobs = jobs)
            fixtureClient(engine, json).use {
                assertEquals(BackgroundCommandsApi.CancelResult.ACKNOWLEDGED,
                    cancellationApi(it).cancel(conn, "parent", "/parent", selected, "/parent") { true })
            }
            assertEquals(listOf("/api/experimental/job/sh_shell/cancel"),
                engine.requests.filter { it.method == HttpMethod.Post }.map { it.url.encodedPath })
        }
    }

    @Test fun aPotentiallyDifferentGenerationOrChildCommandNeverGetsPosted() = runBlocking {
        val selected = selectedCommand.copy(id = selectedCommand.shellId)
        val active = observedJob(id = selected.id)
        val older = """{"started":4,"completed":9}"""
        val incompatibleRows = listOf(
            observedJob(id = selected.id, time = """{"started":4}"""),
            observedJob(id = selected.id, shellId = "sh_other", status = "completed", time = older),
            observedJob(id = selected.id, owner = "child", status = "completed", time = older),
            observedJob(id = selected.id, command = "other", status = "completed", time = older),
            observedJob(id = selected.id, status = "future", time = older),
            observedJob(id = selected.id, status = "completed", time = """{"started":10,"completed":11}"""),
            observedJob(id = selected.id, status = "completed", time = """{"started":11,"completed":12}"""),
        )
        val unboundHistory = observedJob(status = "completed", time = older)
        val cases = incompatibleRows.map { selected to cancelFixture(jobs = "$active,$it") } + listOf(
            selected.copy(started = 4) to cancelFixture(jobs = "$active,${observedJob(
                id = selected.id, status = "completed", time = older,
            )}"),
            selectedCommand to cancelFixture(jobs = "${observedJob()},$unboundHistory"),
        )
        for ((target, engine) in cases) {
            fixtureClient(engine, json).use {
                assertEquals(BackgroundCommandsApi.CancelResult.NOT_VERIFIED,
                    cancellationApi(it).cancel(conn, "parent", "/parent", target, "/parent") {
                        error("Ambiguous run passed admission")
                    })
            }
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
        val child = cancelFixture()
        fixtureClient(child, json).use {
            assertEquals(BackgroundCommandsApi.CancelResult.NOT_VERIFIED,
                cancellationApi(it).cancel(conn, "parent", "/parent", command, "/child") {
                    error("Child commands must be opened in the child session")
                })
        }
        assertTrue(child.requests.isEmpty())
    }

    @Test fun absentTerminalChangedOrAmbiguousJobsAndRetiredSelectionCannotPost() = runBlocking {
        val cases = listOf(
            cancelFixture(jobs = ""),
            cancelFixture(jobs = observedJob(status = "completed")),
            cancelFixture(jobs = observedJob(owner = "child")),
            cancelFixture(jobs = observedJob(shellId = "sh_replaced")),
            cancelFixture(jobs = observedJob(time = """{"started":11}""")),
            cancelFixture(jobs = observedJob(time = """{"started":10,"completed":11}""")),
            cancelFixture(jobs = "${observedJob()},${observedJob()}"),
            cancelFixture(shellResponse = shell(owner = "parent", directory = "/parent", status = "exited")),
        )
        for (engine in cases) {
            fixtureClient(engine, json).use {
                val api = cancellationApi(it)
                assertEquals(BackgroundCommandsApi.CancelResult.NOT_VERIFIED,
                    api.cancel(conn, "parent", "/parent", selectedCommand, "/parent") { error("No admission for stale job") })
            }
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
        val retired = cancelFixture()
        fixtureClient(retired, json).use {
            assertEquals(BackgroundCommandsApi.CancelResult.NOT_VERIFIED,
                cancellationApi(it).cancel(conn, "parent", "/parent", selectedCommand, "/parent") { false })
        }
        assertEquals("/api/experimental/job", retired.requests.last().url.encodedPath)
    }

    @Test fun invalidFamilyShellLocationAndMalformedCompletionCannotPost() = runBlocking {
        val cases = listOf(
            cancelFixture(sessionResponseId = "other"),
            cancelFixture(parentLocation = "/moved"),
            cancelFixture(shellResponse = shell(owner = "foreign", directory = "/parent")),
            cancelFixture(shellResponse = shell(owner = "parent", directory = "/different")),
            cancelFixture(jobs = observedJob(time = """{"started":10,"completed":"unknown"}""")),
            cancelFixture(jobs = """${observedJob()},{"kind":"subagent","id":"job"}"""),
        )
        for (engine in cases) {
            fixtureClient(engine, json).use {
                try {
                    cancellationApi(it).cancel(conn, "parent", "/parent", selectedCommand, "/parent") {
                        error("No admission for unverified job")
                    }
                    fail("Invalid preflight was accepted")
                } catch (_: IOException) { }
            }
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
        val movedOwner = cancelFixture()
        fixtureClient(movedOwner, json).use {
            assertEquals(BackgroundCommandsApi.CancelResult.NOT_VERIFIED,
                cancellationApi(it).cancel(conn, "parent", "/parent", selectedCommand, "/moved") {
                    error("No admission when the owner location changed")
                })
        }
        assertTrue(movedOwner.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun olderServersAndRouteAbsenceNeverFallBackToDeletingShellOrInterruptingSession() = runBlocking {
        for (version in listOf("1.19.5", "2.3.1", "2.4.0-next.1", "dev")) {
            val engine = cancelFixture(version = version)
            fixtureClient(engine, json).use {
                assertEquals(BackgroundCommandsApi.CancelResult.UNSUPPORTED,
                    cancellationApi(it).cancel(conn, "parent", "/parent", selectedCommand, "/parent") { true })
            }
            assertEquals(listOf("/api/info"), engine.requests.map { it.url.encodedPath })
        }
        for (code in listOf(404, 405, 501)) {
            val engine = cancelFixture(post = FixtureResponse("Not Found", code))
            fixtureClient(engine, json).use {
                assertEquals(BackgroundCommandsApi.CancelResult.UNSUPPORTED,
                    cancellationApi(it).cancel(conn, "parent", "/parent", selectedCommand, "/parent") { true })
            }
            assertEquals(listOf("/api/experimental/job/job/cancel"),
                engine.requests.filter { it.method != HttpMethod.Get }.map { it.url.encodedPath })
        }
    }

    @Test fun ordinaryRedirectingClientIsNeverUsedForCancellation() = runBlocking {
        val engine = FixtureEngine { error("No request without an exact cancellation transport") }
        fixtureClient(engine, json).use {
            val api = BackgroundCommandsApi(it, json)
            assertFalse(api.supportsCancellation(conn))
            assertEquals(BackgroundCommandsApi.CancelResult.UNSUPPORTED,
                api.cancel(conn, "parent", "/parent", selectedCommand, "/parent") { error("No admission") })
        }
        assertTrue(engine.requests.isEmpty())
    }

    @Test fun unexpectedSuccessStatusAndRedirectAreNotAcknowledgements() = runBlocking {
        for (code in listOf(200, 202, 307)) {
            val engine = cancelFixture(post = FixtureResponse("{}", code,
                headersOf(HttpHeaders.Location, "https://wrong-target.example/api/experimental/job/job/cancel")))
            io.ktor.client.HttpClient(engine) { followRedirects = false }.use {
                try {
                    cancellationApi(it).cancel(conn, "parent", "/parent", selectedCommand, "/parent") { true }
                    fail("Expected only 204 to acknowledge cancellation")
                } catch (e: OpenCodeHttpException) {
                    assertEquals(code, e.statusCode)
                }
            }
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            assertTrue(engine.requests.all { it.url.host == "commands-fixture.example" })
        }
    }
}
