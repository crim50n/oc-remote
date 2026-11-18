package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64

class GenerationApiTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val conn = ServerConnection("https://generation.example", "Bearer fixture")
    private val model = GenerationModelRef("logical-id", "provider", "fast")

    private suspend fun fixture(handler: suspend (io.ktor.client.request.HttpRequestData) -> FixtureResponse,
        block: suspend (GenerationApi, FixtureEngine) -> Unit) {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""") else {
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("Bearer fixture", request.headers["Authorization"])
                assertNull(request.headers["x-opencode-directory"])
                assertNull(request.url.parameters["location[directory]"])
                assertNull(request.url.parameters["workspace"])
                handler(request)
            }
        }
        try { fixtureClient(engine, json).use { block(GenerationApi(it, json), engine) } }
        finally { ServerProtocolRegistry.clear() }
    }

    @Test fun textAndContextUseSeparateRoutesAndExactBodiesWithoutMutation() = runBlocking {
        fixture({ request ->
            when (request.url.encodedPath) {
                "/api/experimental/generate/text" -> assertEquals(json.parseToJsonElement("""{"prompt":"standalone","model":{"id":"logical-id","providerID":"provider","variant":"fast"}}"""), request.jsonBody(json))
                "/api/session/session%2Fwith%20space/generate" -> assertEquals(json.parseToJsonElement("""{"prompt":"summarize"}"""), request.jsonBody(json))
                else -> error("Unexpected/mutating route: ${request.url.encodedPath}")
            }
            FixtureResponse("""{"data":{"text":"ephemeral"}}""")
        }) { api, engine ->
            assertEquals("ephemeral", api.text(conn, GenerateTextRequest("standalone", model)))
            assertEquals("ephemeral", api.sessionText(conn, "session/with space", "summarize"))
            assertEquals(2, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun defaultTextModelIsOmittedAndImageEditPreservesReferenceOrderAndOptions() = runBlocking {
        val refs = listOf(GenerationFile("AQID", "image/png", "first"), GenerationFile("BAUG", "image/webp", "second"))
        fixture({ request ->
            val body = request.jsonBody(json)
            if (request.url.encodedPath.endsWith("/text")) {
                assertEquals(setOf("prompt"), body.keys)
                FixtureResponse("""{"data":{"text":"base"}}""")
            } else {
                assertEquals("/api/experimental/generate/image", request.url.encodedPath)
                assertEquals(listOf("first", "second"), body["images"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
                assertEquals(3, body["n"]!!.jsonPrimitive.int)
                assertEquals("16:9", body["aspect"]!!.jsonPrimitive.content)
                assertEquals("future-tier", body["resolution"]!!.jsonPrimitive.content)
                assertEquals("logical-id", body["model"]!!.jsonObject["id"]!!.jsonPrimitive.content)
                FixtureResponse("""{"data":{"images":[{"type":"image","data":"AQID","mime":"image/png","name":"generated"}],"cost":0.25,"tokens":{"input":10,"output":20},"native":{"seed":42}}}""")
            }
        }) { api, _ ->
            assertEquals("base", api.text(conn, GenerateTextRequest("prompt")))
            val result = api.image(conn, GenerateImageRequest(model, "edit", refs, 3, "16:9", "future-tier"))
            assertEquals("AQID", result.images.single().data)
            assertEquals(0.25, result.cost!!, 0.0)
            assertEquals(20.0, result.tokens!!.output!!, 0.0)
            assertEquals(42, result.native!!["seed"]!!.jsonPrimitive.int)
        }
    }

    @Test fun decisionsRetainTypedValuesAllEvidenceAndPartialQuestionFailures() = runBlocking {
        val questions = listOf(
            DecisionQuestion.Predicate("p", "is good"),
            DecisionQuestion.Choice("c", "select", listOf(DecisionChoice(JsonPrimitive(true)), DecisionChoice(JsonPrimitive("true")))),
            DecisionQuestion.Score("s", "rate", listOf(DecisionLevel("low"), DecisionLevel("high"))),
            DecisionQuestion.Predicate("refused", "private"),
        )
        fixture({ request ->
            assertEquals("/api/experimental/generate/decisions", request.url.encodedPath)
            val body = request.jsonBody(json)
            assertEquals(listOf("text", "json", "file"), body["input"]!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content })
            val choices = body["questions"]!!.jsonArray[1].jsonObject["choices"]!!.jsonArray
            assertFalse(choices[0].jsonObject["value"]!!.jsonPrimitive.isString)
            assertTrue(choices[1].jsonObject["value"]!!.jsonPrimitive.isString)
            FixtureResponse("""{"data":{"answers":[
                {"type":"predicate","name":"p","probability":0.8},
                {"type":"choice","name":"c","choice":"true","probabilities":[{"value":true,"probability":0.2},{"value":"true","probability":0.8}],"confidence":0.8},
                {"type":"score","name":"s","score":0.7,"probabilities":[{"value":0,"label":"low","probability":0.3},{"value":1,"label":"high","probability":0.7}],"confidence":0.7},
                {"type":"error","name":"refused","reason":"refusal","message":"Not answered"}],"cost":0.1,"tokens":{"input":50},"native":{"source":"test"}}}""")
        }) { api, _ ->
            val result = api.decisions(conn, GenerateDecisionsRequest(model, listOf(DecisionInput.Text("text"),
                DecisionInput.JsonValue(buildJsonObject { put("evidence", true) }), DecisionInput.File("AQID", "application/pdf", "file")), questions))
            val choice = result.answers[1] as DecisionAnswer.Choice
            assertTrue(choice.choice.isString)
            assertNotEquals(choice.probabilities[0].value, choice.probabilities[1].value)
            assertEquals(0.7, (result.answers[2] as DecisionAnswer.Score).score, 0.0)
            assertEquals("refusal", (result.answers[3] as DecisionAnswer.Error).reason)
            assertEquals(0.1, result.cost!!, 0.0)
        }
    }

    @Test fun invalidQuestionsAndImageOptionsFailBeforeNetwork() = runBlocking {
        fixture({ error("Invalid input reached server") }) { api, engine ->
            val invalid = listOf(
                listOf(DecisionQuestion.Predicate("same", "a"), DecisionQuestion.Predicate("same", "b")),
                listOf(DecisionQuestion.Choice("c", "", listOf(DecisionChoice(JsonPrimitive(1))))),
                listOf(DecisionQuestion.Score("s", "", emptyList())),
            )
            invalid.forEach { questions ->
                try { api.decisions(conn, GenerateDecisionsRequest(model, emptyList(), questions)); fail("accepted invalid request") }
                catch (_: IllegalArgumentException) { }
            }
            for (request in listOf(GenerateImageRequest(model, "x", n = 0), GenerateImageRequest(model, "x", aspect = "-1:2"))) {
                try { api.image(conn, request); fail("accepted invalid image options") } catch (_: IllegalArgumentException) { }
            }
            assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun oversizedAndDeepResponsesAndInvalidProbabilitiesAreRejected() = runBlocking {
        for (body in listOf(
            """{"data":{"text":"${"x".repeat(2 * 1024 * 1024)}"}}""",
            """{"data":{"native":${"[".repeat(40)}0${"]".repeat(40)},"text":"x"}}""",
        )) fixture({ FixtureResponse(body) }) { api, _ ->
            try { api.text(conn, GenerateTextRequest("x")); fail("unbounded body accepted") }
            catch (_: V2ResponseLimitException) { }
        }
        fixture({ FixtureResponse("""{"data":{"answers":[{"type":"predicate","name":"p","probability":1.2}]}}""") }) { api, _ ->
            try { api.decisions(conn, GenerateDecisionsRequest(model, emptyList(), listOf(DecisionQuestion.Predicate("p", "")))); fail("invalid probability") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun staleConfigurationAfterProtocolDiscoveryNeverPosts() = runBlocking {
        ServerProtocolRegistry.clear()
        var current = true
        val engine = FixtureEngine { request ->
            assertEquals("/api/info", request.url.encodedPath)
            current = false
            FixtureResponse("""{"version":"2.2.5"}""")
        }
        try {
            fixtureClient(engine, json).use { client ->
                try { GenerationApi(client, json).sessionText(conn, "s", "x") { current }; fail("stale request accepted") }
                catch (_: CancellationException) { }
                assertEquals(1, engine.requests.size)
            }
        } finally { ServerProtocolRegistry.clear() }
    }

    @Test fun v1NeverPostsGenerationAndHttpFailuresPreserveTheirTypes() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("{}", 404)
            "/global/health" -> FixtureResponse("""{"healthy":true}""")
            else -> error("V1 must not receive a generation POST")
        } }
        try {
            fixtureClient(engine, json).use { client ->
                try { GenerationApi(client, json).text(conn, GenerateTextRequest("x")); fail("V1 accepted") }
                catch (_: UnsupportedOperationException) { }
                assertTrue(engine.requests.none { it.method == HttpMethod.Post })
            }
        } finally { ServerProtocolRegistry.clear() }
        for ((status, kind) in listOf(401 to "UnauthorizedError", 404 to "ModelNotFoundError", 400 to "UnsupportedModelError", 503 to "ServiceUnavailableError")) {
            fixture({ FixtureResponse("""{"kind":"$kind","message":"SECRET"}""", status) }) { api, _ ->
                try { api.text(conn, GenerateTextRequest("x")); fail("HTTP failure accepted") }
                catch (e: ServerAuthenticationException) { assertEquals(401, status) }
                catch (e: OpenCodeHttpException) {
                    assertEquals(status, e.statusCode)
                    assertEquals(kind, e.kind)
                    assertFalse(e.toString().contains("SECRET"))
                }
            }
        }
    }

    @Test fun base64AndStreamLimitsAreStrictAndCancellable() = runBlocking {
        val bytes = ByteArray(65539) { it.toByte() }
        val output = ByteArrayOutputStream()
        decodeGenerationBase64(Base64.getEncoder().encodeToString(bytes), output)
        assertArrayEquals(bytes, output.toByteArray())
        for (data in listOf("AQID\n", "!!!!", "AQ==AAAA", "data:image/png;base64,AQ==")) {
            try { decodeGenerationBase64(data, ByteArrayOutputStream()); fail("malformed base64 accepted") }
            catch (_: IllegalArgumentException) { }
        }
        try { copyGenerationBytes(ByteArrayInputStream(ByteArray(17)), ByteArrayOutputStream(), 16); fail("oversize accepted") }
        catch (_: IllegalArgumentException) { }
        val partial = ByteArrayOutputStream()
        val job = launch {
            val running = currentCoroutineContext()[Job]!!
            val cancelAfterFirstChunk = object : java.io.OutputStream() {
                override fun write(value: Int) = error("Expected chunked writes")
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    partial.write(buffer, offset, length)
                    running.cancel()
                }
            }
            decodeGenerationBase64(Base64.getEncoder().encodeToString(bytes), cancelAfterFirstChunk)
            fail("cancelled decode completed")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(6144, partial.size()) // Exactly one 8192-character chunk, then cancellation.
    }
}
