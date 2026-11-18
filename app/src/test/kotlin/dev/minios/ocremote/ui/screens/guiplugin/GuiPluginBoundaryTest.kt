package dev.minios.ocremote.ui.screens.guiplugin

import dev.minios.ocremote.data.api.ModelCost
import dev.minios.ocremote.data.api.ModelLimit
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.ui.screens.chat.ChatMessage
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class GuiPluginBoundaryTest {
    @Test fun `JavaScript injection carries JSON data rather than executable input`() {
        val input = buildJsonObject { put("code", "</script>\";globalThis.pwned=true;//\u2028\u2029") }
        val script = guiPluginJavascriptValue(input)
        assertTrue(script.startsWith("JSON.parse(\""))
        assertTrue(script.contains("\\u2028"))
        assertFalse(script.contains('\u2028'))
    }

    @Test fun `only exact offline assets can be requested`() {
        for (file in listOf("index.html", "host.js", "plugin.css", "layout.css")) {
            assertEquals(file, guiPluginAsset("$GUI_PLUGIN_ORIGIN/$file", "GET"))
        }
        for (url in listOf(
            "http://gui-prototype.ocremote.invalid/host.js",
            "https://server.example/host.js",
            "$GUI_PLUGIN_ORIGIN:443/host.js",
            "https://user@gui-prototype.ocremote.invalid/host.js",
            "$GUI_PLUGIN_ORIGIN/host.js?token=secret",
            "$GUI_PLUGIN_ORIGIN/host.js#fragment",
            "$GUI_PLUGIN_ORIGIN/%68ost.js",
            "$GUI_PLUGIN_ORIGIN/a/../host.js",
            "$GUI_PLUGIN_ORIGIN/../files/secret",
            "$GUI_PLUGIN_ORIGIN/BUILD.json",
            "file:///data/data/private",
            "content://private",
            "javascript:alert(1)",
        )) assertNull(url, guiPluginAsset(url, "GET"))
        assertNull(guiPluginAsset(GUI_PLUGIN_ENTRY, "POST"))
        val first = guiPluginServerOrigin("11111111-1111-1111-1111-111111111111")
        val second = guiPluginServerOrigin("22222222-2222-2222-2222-222222222222")
        assertEquals("host.js", guiPluginAsset("$first/host.js", "GET", first))
        assertNull(guiPluginAsset("$second/host.js", "GET", first))
        assertNull(guiPluginAsset("$GUI_PLUGIN_ORIGIN/host.js", "GET", first))
        val headers = guiPluginResponseHeaders(true, "index.html")
        assertEquals("sandbox allow-scripts", headers["Content-Security-Policy"])
        assertFalse(headers["Content-Security-Policy"]!!.contains("allow-same-origin"))
        assertEquals("no-store", headers["Cache-Control"])
        assertNull(guiPluginResponseHeaders(false, "index.html")["Content-Security-Policy"])
    }

    @Test fun `projection excludes credentials settings content and other sessions`() {
        val assistant = Message.Assistant(
            id = "m1", sessionId = "selected", time = TimeInfo(1), parentId = "parent-secret",
            modelId = "model", providerId = "provider", tokens = Message.Assistant.Tokens(input = 10, output = 20),
            structured = JsonPrimitive("structured-secret"),
            path = Message.Assistant.PathInfo("cwd-secret", "root-secret"),
            error = Message.Assistant.ErrorInfo("error-secret", JsonPrimitive("error-content-secret")),
        )
        val state = ChatUiState(
            messages = listOf(
                ChatMessage(assistant, listOf(Part.Text("part", "selected", "m1", text = "message-content-secret"))),
                ChatMessage(Message.User("m2", "selected", time = TimeInfo(2), system = "system-secret"), emptyList()),
                ChatMessage(assistant.copy(id = "other-message-secret", sessionId = "other"), emptyList()),
            ),
            providers = listOf(ProviderInfo(
                id = "provider", name = "provider-label-secret", key = "provider-key-secret",
                env = listOf("env-secret"), source = "source-secret",
                options = mapOf("headers" to JsonPrimitive("headers-secret")),
                models = mapOf("model" to ProviderModel("model", name = "model-name-secret",
                    cost = ModelCost(1.0, 2.0), limit = ModelLimit(context = 1000),
                    variants = mapOf("variant-secret" to JsonPrimitive("variant-body-secret")))),
            )),
        )
        val projected = guiPluginSnapshot("selected", state, false)
        assertEquals(setOf("sessionId", "title", "connected", "messages", "models"), projected.keys)
        assertFalse(projected.toString().contains("secret"))
        assertEquals(2, projected.getValue("messages").jsonArray.size)
        assertEquals(setOf("id", "type", "time", "model", "cost", "tokens"),
            projected.getValue("messages").jsonArray.first().jsonObject.keys)
        assertEquals(setOf("id", "providerID", "context", "cost"),
            projected.getValue("models").jsonArray.single().jsonObject.keys)
        val incomplete = guiPluginSnapshot("selected", state.copy(messages = listOf(
            ChatMessage(assistant.copy(modelId = null), emptyList()),
        )), true)
        assertFalse(incomplete.getValue("messages").jsonArray.single().jsonObject.containsKey("tokens"))
    }

    @Test fun `projection bounds retained messages and text and normalizes non finite cost`() {
        val state = ChatUiState(sessionTitle = "x".repeat(10_000), messages = (0..300).map {
            ChatMessage(Message.Assistant("m$it", "selected", time = TimeInfo(it.toLong()), parentId = "",
                cost = Double.NaN, tokens = Message.Assistant.Tokens(input = -1)), emptyList())
        })
        val projected = guiPluginSnapshot("selected", state, true)
        assertEquals(256, projected.getValue("messages").jsonArray.size)
        assertEquals(JsonPrimitive("m45"), projected.getValue("messages").jsonArray.first().jsonObject["id"])
        assertEquals(JsonPrimitive("x".repeat(256)), projected["title"])
        assertFalse(projected.toString().contains("NaN"))
        assertFalse(projected.toString().contains(":-1"))
    }
}
