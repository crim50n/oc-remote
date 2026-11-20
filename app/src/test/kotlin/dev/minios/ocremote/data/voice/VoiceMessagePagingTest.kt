package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.MessagePage
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceMessagePagingTest {
    private fun message(value: String, id: String = "msg_long") = MessageWithParts(
        Message.Assistant(id, "ses_target", time = TimeInfo(1, 2), parentId = "msg_user"),
        listOf(
            Part.Reasoning("prt_hidden", "ses_target", id, text = "HIDDEN_REASONING"),
            Part.Text("prt_visible", "ses_target", id, text = value),
            Part.Text("prt_ignored", "ses_target", id, text = "IGNORE_ME", ignored = true),
        ),
    )
    private fun entry(result: JsonObject) = result.getValue("messages").jsonArray.single().jsonObject

    @Test fun historyPreviewCanContinueTheSameLongMessageToItsExactEnd() {
        val value = "a".repeat(5999) + "😀" + "полный ответ\n".repeat(2000)
        val original = message(value)
        var result = entry(voiceReadSessionProjection("other_server", "ses_target",
            MessagePage(listOf(original), null), 8))
        val joined = StringBuilder()
        var offset = 0
        var pages = 0
        while (true) {
            assertEquals(offset, result.getValue("offset").jsonPrimitive.int)
            assertEquals(value.length, result.getValue("total_characters").jsonPrimitive.int)
            assertEquals("msg_long", result.getValue("message_id").jsonPrimitive.content)
            val chunk = result.getValue("text").jsonPrimitive.content
            assertTrue(chunk.length <= 6000)
            assertFalse(chunk.lastOrNull()?.isHighSurrogate() == true)
            assertFalse(chunk.firstOrNull()?.isLowSurrogate() == true)
            joined.append(chunk)
            pages++
            val next = result["next_offset"].takeUnless { it == JsonNull }
                ?.jsonPrimitive?.int ?: break
            assertTrue(result.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(offset + chunk.length, next)
            assertTrue(next > offset)
            offset = next
            val read = voiceReadMessageProjection("other_server", "ses_target", "msg_long", original, offset)
            assertTrue(read.toString().length < VoiceAssistantProtocol.MAX_RESULT)
            assertEquals("message", read["read_kind"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, read["nextCursor"])
            assertFalse(read.toString().contains("HIDDEN_REASONING"))
            assertFalse(read.toString().contains("IGNORE_ME"))
            result = entry(read)
        }
        assertTrue(pages > 3)
        assertFalse(result.getValue("truncated").jsonPrimitive.boolean)
        assertEquals(value, joined.toString())
    }

    @Test fun characterChunkDoesNotSplitUnicodePairAtItsBoundary() {
        val value = "a".repeat(5999) + "😀z"
        val original = message(value)
        val first = entry(voiceReadMessageProjection("s", "ses_target", "msg_long", original, 0))
        assertEquals(5999, first["next_offset"]!!.jsonPrimitive.int)
        assertEquals("a".repeat(5999), first["text"]!!.jsonPrimitive.content)
        val last = entry(voiceReadMessageProjection("s", "ses_target", "msg_long", original, 5999))
        assertEquals("😀z", last["text"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, last["next_offset"])
        assertThrows(IllegalArgumentException::class.java) {
            voiceReadMessageProjection("s", "ses_target", "msg_long", original, 6000)
        }
    }

    @Test fun messageOffsetsAndReturnedIdsCannotEscapeTheRequestedScope() {
        val original = message("abc")
        for (offset in listOf(-1, 4, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                voiceReadMessageProjection("s", "ses_target", "msg_long", original, offset)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            voiceReadMessageProjection("s", "ses_other", "msg_long", original, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            voiceReadMessageProjection("s", "ses_target", "msg_wrong", original, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            voiceReadMessageProjection("s", "ses_target", "msg_long",
                original.copy(parts = original.parts +
                    Part.Text("prt_wrong", "ses_foreign", "msg_long", "FOREIGN")), 0)
        }
        val end = entry(voiceReadMessageProjection("s", "ses_target", "msg_long", original, 3))
        assertEquals("", end["text"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, end["next_offset"])
        assertFalse(end["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test fun controlHeavyTextIsBoundedAsJsonAndStillFullyReadable() {
        val value = "\u0001".repeat(7000) + "\"\\\n".repeat(4000)
        val original = message(value)
        var offset = 0
        val joined = StringBuilder()
        do {
            val output = voiceReadMessageProjection("s", "ses_target", "msg_long", original, offset)
            assertTrue(output.toString().length < VoiceAssistantProtocol.MAX_RESULT)
            val chunk = entry(output)
            joined.append(chunk["text"]!!.jsonPrimitive.content)
            val next = chunk["next_offset"].takeUnless { it == JsonNull }?.jsonPrimitive?.int
            if (next == null) break
            assertTrue(next > offset)
            offset = next
        } while (true)
        assertEquals(value, joined.toString())
        val page = voiceReadSessionProjection("s", "ses_target",
            MessagePage((0 until 8).map { message(value, "msg_" + it) }, "older"), 8)
        assertTrue(page.toString().length < VoiceAssistantProtocol.MAX_RESULT)
        assertEquals("older", page["nextCursor"]!!.jsonPrimitive.content)
    }

    @Test fun visiblePartsUseTheSameSeparatorOnEveryContinuation() {
        val original = message("a".repeat(4000)).let {
            it.copy(parts = it.parts + Part.Text("prt_second", "ses_target", "msg_long", "b".repeat(4000)))
        }
        val first = entry(voiceReadMessageProjection("s", "ses_target", "msg_long", original, 0))
        val second = entry(voiceReadMessageProjection("s", "ses_target", "msg_long", original,
            first["next_offset"]!!.jsonPrimitive.int))
        assertEquals("a".repeat(4000) + "\n" + "b".repeat(4000),
            first["text"]!!.jsonPrimitive.content + second["text"]!!.jsonPrimitive.content)
    }
}
