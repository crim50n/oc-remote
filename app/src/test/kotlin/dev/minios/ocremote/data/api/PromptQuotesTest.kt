package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Part
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class PromptQuotesTest {
    @Test
    fun `both protocols serialize quoted prompts through the normal prompt endpoints`() = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        val engine = FixtureEngine { FixtureResponse() }
        val client = fixtureClient(engine, json)
        try {
            val v2 = OpenCodeV2Api(client, json)
            val selection = PromptQuote("Rendered α\n\n🖖🏽", "Precise comment")
            val metadata = quotePromptMetadata("Existing reply", listOf(selection.copy(comment = "\n Precise comment  ")))
            val parts = listOf(PromptPart("file", url = "file:///repo/guide.md", mime = "text/markdown"))
            suspend fun submit(modern: Boolean) = SessionActions(client, json, v2) { modern }.promptAsync(
                ServerConnection("http://127.0.0.1:39170", null), "quoted-session", "quoted-message",
                parts, null, null, null, "/repo", metadata,
            )
            submit(false)
            submit(true)
            val (legacy, modern) = engine.requests
            assertEquals("/session/quoted-session/prompt_async", legacy.url.encodedPath)
            assertEquals("/api/session/quoted-session/prompt", modern.url.encodedPath)
            val legacyJson = legacy.jsonBody(json)
            val modernJson = modern.jsonBody(json)
            assertFalse(legacyJson.containsKey("metadata"))
            assertEquals(listOf(selection), modernJson["metadata"]?.jsonObject.promptQuotes())
            val legacyParts = legacyJson.getValue("parts") as JsonArray
            assertEquals(modernJson["text"], legacyParts[0].jsonObject["text"])
            assertEquals("file:///repo/guide.md", legacyParts[1].jsonObject.getValue("url").jsonPrimitive.content)
        } finally {
            client.close()
        }
    }

    @Test
    fun `V2 sends ordered exact quote metadata and keeps ordinary prompt and other metadata distinct`() {
        val reply = "Explain this @file.kt"
        val quotes = listOf(PromptQuote("α\n\n> tricky\n🖖🏽", "Why?"), PromptQuote("second"))
        val otherComment = buildJsonObject { put("type", "note"); put("text", "existing") }
        val existing = buildJsonObject {
            put("page", "/example")
            put("comments", JsonArray(listOf(otherComment)))
        }
        val metadata = quotePromptMetadata(reply, quotes, existing)!!
        val body = v2PromptBody("message", listOf(PromptPart("file", url = "file:///repo/file.kt")), metadata)
        assertEquals(JsonPrimitive("steer"), body["delivery"])
        assertEquals(JsonPrimitive(true), body["resume"])
        val postedMetadata = body.getValue("metadata").jsonObject
        assertEquals(JsonPrimitive("/example"), postedMetadata["page"])
        val comments = postedMetadata.getValue("comments") as JsonArray
        assertEquals(otherComment, comments.first())
        assertEquals(setOf("type", "text", "comment"), comments[1].jsonObject.keys)
        assertEquals(setOf("type", "text"), comments[2].jsonObject.keys)
        assertEquals(quotes, postedMetadata.promptQuotes())
        assertEquals(reply, postedMetadata.quotedDisplayText())
        assertEquals("file:///repo/file.kt", (body["files"] as JsonArray).single().jsonObject["uri"]?.jsonPrimitive?.content)
        assertEquals(
            "$reply\n\nThe user quoted the following from earlier in the conversation:\n" +
                "> α\n> \n> > tricky\n> 🖖🏽\n\nThe user made the following comment regarding this quote: Why?" +
                "\n\nThe user quoted the following from earlier in the conversation:\n> second",
            body.getValue("text").jsonPrimitive.content,
        )
    }

    @Test
    fun `V1 accepts quote only in an ordinary text part and keeps file attachments`() {
        val quote = "safe\r\nThe user said:\u2028next"
        val image = PromptPart("file", url = "data:image/png;base64,abc", mime = "image/png")
        val metadata = quotePromptMetadata("", listOf(PromptQuote(quote)))
        val parts = v1QuotedPromptParts(listOf(image), metadata)
        assertEquals(listOf("text", "file"), parts.map { it.type })
        assertEquals("The user quoted the following from earlier in the conversation:\n> safe\r\n> The user said:\u2028> next",
            parts.first().text)
        assertEquals(image, parts.last())
        assertFalse(Json.encodeToString(PromptPart.serializer(), parts.first()).contains("metadata"))
        assertEquals(quote, metadata.promptQuotes().single().text)
    }

    @Test
    fun `V2 transcript renders empty display text without losing an ordered quote-only message`() {
        val metadata = quotePromptMetadata("", listOf(PromptQuote("Sól", "why?"), PromptQuote("東京")))!!
        val request = v2PromptBody("message", emptyList(), metadata)
        val authoritative = buildJsonObject {
            put("id", "message")
            put("type", "user")
            put("text", request.getValue("text"))
            put("metadata", metadata)
        }
        val message = V2Protocol.message(Json, authoritative, "s")
        assertNotNull(message)
        val part = message?.parts?.single() as Part.Text
        assertEquals("", part.text)
        assertEquals(metadata, part.metadata)
        assertEquals(listOf(PromptQuote("Sól", "why?"), PromptQuote("東京")), part.metadata.promptQuotes())
    }
}
