package dev.minios.ocremote.data.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SubagentJobsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://subagent-fixture.example", "Bearer fixture-only")

    @Test fun exactExperimentalFilterIncludesAllDescendantJobKindsAndStatusesWithoutDirectoryGuessing() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/experimental/job", request.url.encodedPath)
            assertEquals("parent /?%", request.url.parameters["sessionID"])
            assertNull(request.url.parameters["kind"])
            assertEquals("true", request.url.parameters["descendants"])
            assertNull(request.url.parameters["status"])
            assertNull(request.headers["x-opencode-directory"])
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            FixtureResponse("""{"data":[
                {"kind":"shell","id":"shell","sessionID":"child","status":"running","time":{"started":10}},
                {"kind":"codemode","id":"code","sessionID":"grandchild","status":"running","time":{"started":11}},
                {"kind":"image","id":"image","sessionID":"child","status":"running","time":{"started":11}},
                {"kind":"video","id":"video","sessionID":"child","status":"error","time":{"started":11}},
                {"kind":"future-job","id":"ignored"},
                {"kind":"subagent","id":"job","sessionID":"parent /?%","childSessionID":"child",
                 "agent":"sol-developer","description":"Task","title":"Job title","status":"running",
                 "time":{"started":12}},
                {"kind":"subagent","id":"nested","sessionID":"child","childSessionID":"grandchild",
                 "agent":"explore","description":"Nested","status":"cancelled","time":{"started":13,"completed":14}}
            ]}""")
        }
        fixtureClient(engine, json).use { client ->
            val jobs = listV2FamilyBackgroundJobs(client, json, conn, "parent /?%")!!
            assertEquals(listOf("shell", "code", "image", "video", "job", "nested"), jobs.map { it.id })
            assertEquals(listOf("child", "grandchild", "child", "child", "child", "grandchild"),
                jobs.map { it.ownerSessionId })
            assertEquals(listOf("shell", "code", "image", "job"), jobs.filter { it.isRunning }.map { it.id })
            val subagents = jobs.mapNotNull { it.subagent }
            assertEquals("child", subagents[0].childSessionId)
            assertEquals("sol-developer", subagents[0].agent)
            assertNull(subagents[0].completed)
            assertEquals(14L, subagents[1].completed)
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun allReleasedStatusValuesAreRetainedForEvidenceProjection() = runBlocking {
        for (status in listOf("running", "completed", "error", "cancelled")) {
            val engine = FixtureEngine { FixtureResponse("""{"data":[{"kind":"subagent","id":"j",
                "sessionID":"parent","childSessionID":"child","agent":"a","description":"d",
                "status":"$status","time":{"started":1,"completed":2}}]}""") }
            fixtureClient(engine, json).use { client ->
                assertEquals(status, listV2FamilyBackgroundJobs(client, json, conn, "parent")!!.single().subagent?.status)
            }
        }
    }

    @Test fun onlyRecognizableUnsupportedRoutesReturnNull() = runBlocking {
        for (response in listOf(FixtureResponse("Not Found", 404),
            FixtureResponse("""{"message":"Not Found"}""", 404), FixtureResponse("", 405), FixtureResponse("", 501))) {
            fixtureClient(FixtureEngine { response }, json).use { client ->
                assertNull(listV2FamilyBackgroundJobs(client, json, conn, "parent"))
            }
        }
        fixtureClient(FixtureEngine { FixtureResponse("""{"data":[]}""") }, json).use { client ->
            assertEquals(emptyList<Any>(), listV2FamilyBackgroundJobs(client, json, conn, "parent"))
        }
    }

    @Test fun authenticationTypedMissingResourceAndMalformed404AreNeverUnsupported() = runBlocking {
        for (response in listOf(
            FixtureResponse("""{"kind":"SessionNotFoundError"}""", 404),
            FixtureResponse("""{"message":"unknown failure"}""", 404),
            FixtureResponse("<unexpected proxy response>", 404),
            FixtureResponse("{}", 401), FixtureResponse("{}", 403), FixtureResponse("{}", 503),
        )) {
            fixtureClient(FixtureEngine { response }, json).use { client ->
                try {
                    listV2FamilyBackgroundJobs(client, json, conn, "parent")
                    fail("HTTP ${response.status} must propagate rather than silently disable the endpoint")
                } catch (error: ServerAuthenticationException) {
                    assertEquals(401, response.status)
                } catch (error: OpenCodeHttpException) {
                    assertEquals(response.status, error.statusCode)
                    if (response.body.contains("SessionNotFoundError")) assertEquals("SessionNotFoundError", error.kind)
                }
            }
        }
    }

    @Test fun missingEnvelopeAndOversizedContentFailRatherThanBecomeSuccessfulEmptySnapshots() = runBlocking {
        for (body in listOf("{}", """{"data":[{"kind":"subagent"}]}""",
            """{"data":[{"kind":"subagent","description":"${"x".repeat(20_000)}"}]}""")) {
            fixtureClient(FixtureEngine { FixtureResponse(body) }, json).use { client ->
                try { listV2FamilyBackgroundJobs(client, json, conn, "parent"); fail("Invalid evidence accepted") }
                catch (_: java.io.IOException) { }
            }
        }
    }

    @Test fun cancellationPropagatesWithoutDisablingTheEndpoint() = runBlocking {
        fixtureClient(FixtureEngine { throw CancellationException("fixture cancellation") }, json).use { client ->
            try { listV2FamilyBackgroundJobs(client, json, conn, "parent"); fail("Cancellation swallowed") }
            catch (_: CancellationException) { }
        }
    }
}
