package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PhoneSubscriptionCatalogTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val now = 1_800_000_000_000L
    private class Store(private val records: PhoneSubscriptionRecords) : PhoneSubscriptionPersistence {
        override fun read() = records
        override fun write(records: PhoneSubscriptionRecords) = error("Catalog must not write credentials")
        override fun forget(key: String) = error("Catalog must not sign out")
        override fun allow(key: String) = error("Catalog must not replace credentials")
        override fun beginRotation(key: String) = error("Fresh fixture token needs no refresh")
    }
    private fun store(): Store = Store(PhoneSubscriptionRecords(hostId = "fixture-host", accounts = listOf(
        PhoneSubscriptionAccount("account", "issued-client", SUBSCRIPTION_ISSUER, "fixture-user", null,
            PhoneSubscriptionTokens("fixture-access", "fixture-refresh", "fixture-id", setOf(DIRECT_SCOPE),
                now + 3600_000, now + 86_400_000, null)),
    )))
    private suspend fun catalog(body: String): List<PhoneSubscriptionModel> {
        val engine = FixtureEngine { request ->
            assertEquals("GET", request.method.value)
            assertEquals("https://api.openai.com/v1/models", request.url.toString())
            assertEquals("Bearer fixture-access", request.headers[HttpHeaders.Authorization])
            FixtureResponse(body)
        }
        val client = voiceBrokerClient(voiceEngineFactory(engine))
        return try {
            PhoneSubscriptionRepository(store(), PhoneSubscriptionAuth(json, client) { now }) { now }.catalog("account")
                .also { assertEquals(1, engine.requests.size) }
        } finally { client.close() }
    }
    private fun model(slug: String, visibility: String = "list", metadata: JsonElement = JsonNull) = buildJsonObject {
        put("slug", slug); put("display_name", "Model $slug"); put("visibility", visibility)
        put("model_messages", metadata)
    }

    @Test fun catalogLargerThan256KiBLoadsVisibleModelsInServerOrder() = runBlocking {
        val body = buildJsonObject {
            put("metadata", JsonArray(List(320) { JsonPrimitive("x".repeat(1024)) }))
            putJsonArray("models") { add(model("z")); add(model("hidden", "hide")); add(model("a")) }
        }.toString()
        assertTrue(body.toByteArray().size > 256 * 1024)
        val models = catalog(body)
        assertEquals(listOf("z", "a"), models.map { it.slug })
        assertEquals(listOf("Model z", "Model a"), models.map { it.displayName })
    }

    @Test fun largeModelMetadataDoesNotHitTheAuthenticationLiteralBudget() = runBlocking {
        val body = buildJsonObject {
            putJsonArray("models") { add(model("first", metadata = JsonPrimitive("context ".repeat(16 * 1024)))) }
        }.toString()
        assertTrue(body.length < 256 * 1024)
        assertEquals("first", catalog(body).single().slug)
    }
    @Test fun megabyteIgnoredFieldsAreNotRetainedByTheParser() {
        val body = buildJsonObject {
            put("ignored_root", "private model metadata ".repeat(32 * 1024))
            putJsonArray("models") { add(model("visible", metadata = JsonPrimitive("z".repeat(1024 * 1024)))) }
        }.toString()
        val projected = readSubscriptionCatalog(json, body.byteInputStream())
        assertEquals(setOf("models"), projected.keys)
        assertEquals(setOf("slug", "display_name", "visibility"), projected["models"]!!.jsonArray.single().jsonObject.keys)
        assertTrue(projected.toString().length < 256)
        assertEquals("visible", PhoneSubscriptionRepository.decodeModels(projected).single().slug)
    }

    @Test fun multibyteCatalogAboveByteLimitIsNotClippedOrReordered() = runBlocking {
        val metadata = "Данные 😀 ".repeat(30_000)
        val body = buildJsonObject { putJsonArray("models") {
            add(model("first", metadata = JsonPrimitive(metadata)))
            add(buildJsonObject { put("slug", "second"); put("display_name", "Модель 😀"); put("visibility", "list") })
        } }.toString()
        assertTrue(body.toByteArray().size > 256 * 1024)
        assertEquals(listOf("Model first", "Модель 😀"), catalog(body).map { it.displayName })
    }

    @Test fun duplicateCatalogAndModelFieldsAreRejected() = runBlocking {
        for (body in listOf(
            """{"models":[],"models":[]}""",
            """{"models":[{"slug":"a","slug":"b","display_name":"A","visibility":"list"}]}""",
            """{"models":[{"slug":"a","display_name":"A","visibility":"hide","visibility":"list"}]}""",
        )) assertCatalogFailure(body)
    }

    @Test fun malformedOrWrongShapeCannotBecomeAnEmptySuccessfulCatalog() = runBlocking {
        for (body in listOf("", "<html>failure</html>", "[]", "{}", "{\"models\":{}}",
            "{\"models\":[1]}", "{\"models\":[]} trailing", "{\"models\":[")) assertCatalogFailure(body)
    }

    @Test fun identityValidationAndModelCountLimitsRemainStrict() = runBlocking {
        for (entry in listOf(
            model("a".repeat(257)),
            buildJsonObject { put("slug", "a"); put("display_name", 3); put("visibility", "list") },
        )) assertCatalogFailure(buildJsonObject { put("models", JsonArray(listOf(entry))) }.toString())
        assertCatalogFailure(buildJsonObject { put("models", JsonArray(List(2049) { model("id-$it") })) }.toString())
        assertCatalogFailure(buildJsonObject { put("models", JsonArray(listOf(model("same"), model("same")))) }.toString())
    }

    @Test fun skippedLiteralsAndNestingAreStillBounded() = runBlocking {
        assertCatalogFailure("{\"models\":[],\"unknown\":\"" + "x".repeat(4 * 1024 * 1024 + 1) + "\"}", "catalog_limit_exceeded")
        assertCatalogFailure("{\"models\":[],\"unknown\":" + "[".repeat(40) + "null" + "]".repeat(40) + "}", "catalog_limit_exceeded")
    }

    @Test fun decodedByteBudgetAppliesEvenToDiscardedWhitespace() {
        val prefix = "{\"models\":[]}".byteInputStream()
        val spaces = object : java.io.InputStream() {
            var remaining = SUBSCRIPTION_CATALOG_MAX_BYTES + 1
            override fun read(): Int = if (remaining-- > 0) 32 else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (remaining <= 0) return -1
                val count = minOf(length, remaining)
                java.util.Arrays.fill(bytes, offset, offset + count, 32.toByte()); remaining -= count
                return count
            }
        }
        try {
            readSubscriptionCatalog(json, java.io.SequenceInputStream(prefix, spaces))
            fail("An oversized decoded response must fail, not return partial models")
        } catch (e: PhoneSubscriptionFailure) {
            assertEquals("catalog_limit_exceeded", e.code)
        }
    }

    @Test fun invalidUtf8IsRejectedInsteadOfChangingModelIdentifiers() {
        val body = "{\"models\":[{\"slug\":\"".toByteArray() + byteArrayOf(0xc3.toByte(), 0x28) +
            "\",\"display_name\":\"A\",\"visibility\":\"list\"}]}".toByteArray()
        try { readSubscriptionCatalog(json, body.inputStream()); fail("Invalid UTF-8") }
        catch (e: PhoneSubscriptionFailure) { assertEquals("invalid_model_catalog", e.code) }
    }

    @Test fun authenticationResponsesKeepTheirSmallBudget() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("{\"metadata\":\"" + "x".repeat(300 * 1024) + "\"}") }
        val client = voiceBrokerClient(voiceEngineFactory(engine))
        try {
            try { PhoneSubscriptionAuth(json, client).getJson("$SUBSCRIPTION_ISSUER/.well-known/openid-configuration")
                fail("Catalog fix must not increase OAuth limits") }
            catch (_: IllegalArgumentException) { }
            assertEquals(1, engine.requests.size)
        } finally { client.close() }
    }

    @Test fun httpErrorsRemainAttributedAndAreNotRetried() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("""{"error":{"code":"permission_denied"}}""", 403) }
        val client = voiceBrokerClient(voiceEngineFactory(engine))
        try {
            try { PhoneSubscriptionAuth(json, client).modelCatalog("fixture-access"); fail("Denied") }
            catch (e: PhoneSubscriptionFailure) {
                assertEquals(PhoneSubscriptionFailure.Kind.HTTP, e.kind)
                assertEquals(403, e.status); assertEquals("permission_denied", e.code)
                assertEquals(PhoneSubscriptionStage.CATALOG_HTTP, e.stage)
            }
            assertEquals(1, engine.requests.size)
        } finally { client.close() }
    }

    @Test fun cancellationSurvivesTheCatalogReader() {
        val cancelled = kotlinx.coroutines.CancellationException("fixture cancellation")
        val input = object : java.io.InputStream() { override fun read(): Int = throw cancelled }
        try { readSubscriptionCatalog(json, input); fail("Cancelled") }
        catch (e: kotlinx.coroutines.CancellationException) { assertSame(cancelled, e) }
    }

    private suspend fun assertCatalogFailure(body: String, code: String? = null) {
        try { catalog(body); fail("Invalid catalog") }
        catch (e: PhoneSubscriptionFailure) {
            assertEquals(PhoneSubscriptionFailure.Kind.PROTOCOL, e.kind)
            assertEquals(PhoneSubscriptionStage.CATALOG_DECODE, e.stage)
            assertEquals(200, e.status)
            if (code != null) assertEquals(code, e.code)
            assertFalse(e.message.orEmpty().contains(body.take(100).takeIf { it.isNotBlank() } ?: "UNUSED_SENTINEL"))
        }
    }

}
