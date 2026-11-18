package dev.minios.ocremote.data.api

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ClientMcpProtocolTest {
    private val status = buildJsonObject { put("version", "test"); put("foreground", true) }
    private fun request(method: String, params: String = "{}") = Json.parseToJsonElement("""{"jsonrpc":"2.0","id":7,"method":"$method","params":$params}""").jsonObject
    @Test fun toolsAreUnavailableBeforeInitialization() {
        assertEquals(-32002, clientMcpReply(request("tools/call", """{"name":"oc_remote_status"}"""), status, false)!!["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }
    @Test fun initializationAndReadOnlyStatusToolUseJsonRpcIds() {
        val init = clientMcpReply(request("initialize", """{"protocolVersion":"2025-03-26"}"""), status, false)!!
        assertEquals(7, init["id"]!!.jsonPrimitive.int)
        assertEquals("2025-03-26", init["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        val reply = clientMcpReply(request("tools/call", """{"name":"oc_remote_status","arguments":{}}"""), status, true)!!
        val text = reply["result"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertEquals(status, Json.parseToJsonElement(text))
    }
    @Test fun arbitraryToolsAndResourcesAreRejected() {
        for (call in listOf(request("tools/call", """{"name":"shell","arguments":{"command":"id"}}"""),
            request("resources/read", """{"uri":"file:///secret"}"""))) {
            assertNotNull(clientMcpReply(call, status, true)!!["error"])
        }
        assertNull(clientMcpReply(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") }, status, false))
    }
}
