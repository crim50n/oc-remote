package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SessionImportApiTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun importPreservesOpaqueLegacyAndNativeMessageData() {
        val document = """{"data":{"info":{"id":"ses_original","time":{"created":1,"updated":2}},"messages":[{"id":"m","type":"assistant","content":[{"type":"text","text":"Hello","state":{"providerSpecific":[1,true,"value"]}}]}]}}"""
        val transfer = readSessionImport(json, document.byteInputStream())
        assertEquals(json.parseToJsonElement(document).jsonObject["data"], transfer)
        assertEquals("ses_original", transfer["info"]!!.jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test fun rejectsUnrelatedJsonAndOversizedInputWithoutRetainingIt() {
        for (document in listOf("{}", "[]", """{"session":{},"messages":[]}""", """{"info":{},"messages":{}}""")) {
            try { readSessionImport(json, document.byteInputStream()); fail("Unrecognized export accepted") }
            catch (_: IllegalArgumentException) { }
        }
        val stream = object : java.io.InputStream() {
            var count = 0L
            override fun read(): Int { count++; return ' '.code }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                bytes.fill(' '.code.toByte(), offset, offset + length); count += length; return length
            }
        }
        try { readSessionImport(json, stream); fail("Unbounded input accepted") }
        catch (_: V2ResponseLimitException) { assertTrue(stream.count <= MAX_SESSION_IMPORT_BYTES + 8192) }
    }

    @Test fun importAddsExplicitTargetWithoutOverwritingOriginalIdentity() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/experimental/session/import", request.url.encodedPath)
            val body = request.jsonBody(json)
            assertEquals("ses_original", body["info"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("/destination", body["location"]!!.jsonObject["directory"]!!.jsonPrimitive.content)
            FixtureResponse("""{"data":{"id":"ses_original","time":{"created":1,"updated":2},"location":{"directory":"/destination"}}}""")
        }
        fixtureClient(engine, json).use { client ->
            val document = readSessionImport(json, """{"info":{"id":"ses_original"},"messages":[]}""".byteInputStream())
            assertEquals("/destination", OpenCodeV2Api(client, json).importSession(ServerConnection("https://fixture.example", null), document, "/destination").directory)
        }
    }
}
