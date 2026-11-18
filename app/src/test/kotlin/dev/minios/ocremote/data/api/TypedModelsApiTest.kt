package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class TypedModelsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://models.example", "Bearer fixture")
    private fun model(type: String) = """{"id":"logical","modelID":"native","providerID":"p","name":"Model",$type
        "status":"active","enabled":true,"capabilities":{"input":["text","image"],"output":["image"],"tools":false},
        "cost":[{"input":1,"output":2,"cache":{"read":3,"write":4}},
          {"tier":{"type":"context","size":200000},"input":5,"output":6,"cache":{"read":7,"write":8}}],
        "variants":[{"id":"fast","headers":{"Authorization":"secret"},"body":{"key":"secret"}}],
        "headers":{"Authorization":"secret"},"body":{"key":"secret"}}"""

    @Test fun explicitTypesScopeAndSafeCatalogArePreservedOnEveryRead() = runBlocking {
        var calls = 0
        val engine = FixtureEngine { request ->
            calls++
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/model", request.url.encodedPath)
            assertEquals(listOf("chat", "image", "decision"), request.url.parameters.getAll("types"))
            assertEquals("Bearer fixture", request.headers["Authorization"])
            assertEquals("%2F%D0%BF%D1%80%D0%BE%D0%B5%D0%BA%D1%82%20x", request.headers["x-opencode-directory"])
            FixtureResponse("""{"data":[${model("\"type\":\"image\",")},${model("\"type\":\"future\",")},${model("")}]}""")
        }
        fixtureClient(engine, json).use { client ->
            val api = TypedModelsApi(client, json)
            repeat(2) {
                val items = api.list(conn, linkedSetOf(RequestedModelType.CHAT, RequestedModelType.IMAGE, RequestedModelType.DECISION), "/проект x")
                assertEquals(listOf("image", "future", "chat"), items.map { it.type })
                val item = items.first()
                assertEquals("native", item.modelId)
                assertEquals("p", item.providerId)
                assertEquals(listOf("image"), item.capabilities.output)
                assertEquals(2, item.cost.size)
                assertEquals(200000L, item.cost[1].tier!!.size)
                assertEquals(8.0, item.cost[1].cache.write, 0.0)
                assertEquals("fast", item.variants.single().id)
                assertFalse(item.toString().contains("secret"))
            }
            assertEquals(2, calls)
        }
    }

    @Test fun emptyTypesFailBeforeRequest() = runBlocking {
        fixtureClient(FixtureEngine { fail("Unexpected request"); FixtureResponse() }, json).use { client ->
            try { TypedModelsApi(client, json).list(conn, emptySet()); fail("empty types accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun credentialFieldsAreSkippedBeforeTheRetainedBudget() {
        val body = """{"data":[${model("\"type\":\"decision\",").replace("secret", "secret".repeat(2000))}]}"""
        val projected = readV2Response(json, body.reader(), "/typed-model-catalog",
            V2ResponseLimits(maxRetainedChars = 2048, maxLiteralChars = 16_384))
        assertFalse(projected.toString().contains("Authorization"))
        assertFalse(projected.toString().contains("secret"))
        assertTrue(projected.toString().contains("decision"))
    }

    @Test fun sizeAndDepthAreBoundedEvenInIgnoredFields() = runBlocking {
        val bodies = listOf(
            """{"data":[],"secret":"${"x".repeat(8 * 1024 * 1024)}"}""",
            """{"data":[],"secret":${"[".repeat(150)}0${"]".repeat(150)}}""",
        )
        for (body in bodies) fixtureClient(FixtureEngine { FixtureResponse(body) }, json).use { client ->
            try { TypedModelsApi(client, json).list(conn, setOf(RequestedModelType.IMAGE)); fail("limit not enforced") }
            catch (_: V2ResponseLimitException) { }
        }
    }

    @Test fun httpErrorsUseSharedPolicy() = runBlocking {
        for (status in listOf(401, 403, 503)) fixtureClient(
            FixtureEngine { FixtureResponse("""{"kind":"ServiceUnavailableError"}""", status) }, json,
        ).use { client ->
            try { TypedModelsApi(client, json).list(conn, setOf(RequestedModelType.DECISION)); fail("error ignored") }
            catch (_: ServerAuthenticationException) { assertEquals(401, status) }
            catch (e: OpenCodeHttpException) {
                assertEquals(status, e.statusCode)
                assertEquals("ServiceUnavailableError", e.kind)
            }
        }
    }
}
