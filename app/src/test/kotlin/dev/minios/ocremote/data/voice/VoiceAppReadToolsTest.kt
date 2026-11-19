package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.MessagePage
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.api.QuestionInfo
import dev.minios.ocremote.data.api.QuestionOption
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceAppReadToolsTest {
    private val user = Message.User("msg_a", "ses_target", time = TimeInfo(1))
    private val assistant = Message.Assistant("msg_b", "ses_target", time = TimeInfo(2),
        parentId = "msg_a")
    private fun text(messageId: String, value: String) =
        Part.Text("prt_" + messageId, "ses_target", messageId, text = value)
    private val page = MessagePage(listOf(
        MessageWithParts(user, listOf(text("msg_a", "Hello"))),
        MessageWithParts(assistant, listOf(
            Part.Reasoning("prt_hidden", "ses_target", "msg_b", text = "HIDDEN_REASONING"),
            text("msg_b", "Verified completion"),
            Part.Text("prt_ignored", "ses_target", "msg_b", "IGNORE_ME", ignored = true),
        )),
    ), "cursor_next")

    @Test fun boundedSessionReadKeepsExactIdsAndExcludesReasoningAndIgnoredParts() {
        val result = voiceReadSessionProjection("server_A", "ses_target", page, 8)
        assertEquals("ok", result.getValue("status").jsonPrimitive.content)
        assertEquals("server_A", result.getValue("server_id").jsonPrimitive.content)
        assertEquals("cursor_next", result.getValue("nextCursor").jsonPrimitive.content)
        assertTrue(result.getValue("historyIsPartial").jsonPrimitive.boolean)
        val messages = result.getValue("messages").jsonArray
        assertEquals(2, messages.size)
        assertEquals("assistant", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("Verified completion", messages[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("Hello", messages[1].jsonObject["text"]!!.jsonPrimitive.content)
        assertFalse(result.toString().contains("HIDDEN_REASONING"))
        assertFalse(result.toString().contains("IGNORE_ME"))
    }

    @Test fun sessionReadDoesNotSilentlyAcceptWrongScopeOrUnboundedResponse() {
        assertThrows(IllegalArgumentException::class.java) {
            voiceReadSessionProjection("server_A", "ses_other", page, 8)
        }
        assertThrows(IllegalArgumentException::class.java) {
            voiceReadSessionProjection("server_A", "ses_target", page, 1)
        }
        val wrongPart = MessageWithParts(user,
            listOf(Part.Text("part_1", "ses_other", "msg_a", "wrong")))
        assertThrows(IllegalArgumentException::class.java) {
            voiceReadSessionProjection("server_A", "ses_target",
                MessagePage(listOf(wrongPart), null), 8)
        }
        val large = voiceReadSessionProjection("server_A", "ses_target",
            MessagePage(listOf(MessageWithParts(user,
                listOf(text("msg_a", "X".repeat(20_000))))), null), 8)
        assertEquals(2000, large.getValue("messages").jsonArray[0]
            .jsonObject["text"]!!.jsonPrimitive.content.length)
    }

    @Test fun viewPreviewKeepsOnlySessionTextAndSanitizesCommonTokens() {
        val recent = MessagePage(listOf(
            MessageWithParts(user, listOf(text("msg_a", "Bearer VERY_PRIVATE_TOKEN sk-abcdef0123456789 " + "Тест".repeat(250)))),
            MessageWithParts(assistant, listOf(
                Part.Reasoning("prt_hidden", "ses_target", "msg_b", text = "NEVER_SHOW_THIS"),
                text("msg_b", "Новая сессия: проверка завершена."),
                Part.Tool("prt_tool", "ses_target", "msg_b", "call_1", "shell",
                    dev.minios.ocremote.domain.model.ToolState.Completed(output = "secret output")),
            ))
        ), null)
        val preview = voiceRecentMessages(recent, "ses_target")
        assertEquals(2, preview.size)
        assertEquals("assistant", preview[0].role)
        assertTrue(preview[0].excerpt.contains("проверка завершена"))
        assertFalse(preview.joinToString().contains("NEVER_SHOW_THIS"))
        assertFalse(preview.joinToString().contains("secret output"))
        assertFalse(preview.joinToString().contains("VERY_PRIVATE_TOKEN"))
        assertFalse(preview.joinToString().contains("sk-abcdef0123456789"))
        assertEquals("user", preview[1].role)
        assertTrue(preview[1].excerpt.length <= 384)
        assertThrows(IllegalArgumentException::class.java) {
            voiceRecentMessages(recent, "ses_other")
        }
    }

    @Test fun recentViewCanIncludeSixVerifiedMessagesButNotSeventh() {
        val six = (0 until 6).map { i ->
            val id = "msg_" + i
            MessageWithParts(user.copy(id = id), listOf(text("msg_a", "result" + i)
                .copy(messageId = id)))
        }
        val preview = voiceRecentMessages(MessagePage(six, "old"), "ses_target")
        assertEquals(6, preview.size)
        assertEquals("result5", preview.first().excerpt)
        assertThrows(IllegalArgumentException::class.java) {
            voiceRecentMessages(MessagePage(six + six.first(), null), "ses_target")
        }
    }

    @Test fun listRequestsIsReadOnlyAndSeparatesPermissionFromQuestionContent() {
        val permissions = listOf(PermissionRequest("per_1", "ses_target", "shell",
            patterns = listOf("npm test", "printf")))
        val questions = listOf(QuestionRequest("form_1", "ses_target", listOf(
            QuestionInfo("Which environment?", "Environment", listOf(
                QuestionOption("Production", "Prod cluster"),
                QuestionOption("Staging", "Test cluster"))),
        ), requiresWebUi = true))
        val result = voiceRequestProjection("server_A", "ses_target", permissions, questions)
        assertEquals("ok", result.getValue("status").jsonPrimitive.content)
        assertEquals("per_1", result.getValue("permissions").jsonArray.single()
            .jsonObject["request_id"]!!.jsonPrimitive.content)
        assertEquals("form_1", result.getValue("questions").jsonArray.single()
            .jsonObject["form_id"]!!.jsonPrimitive.content)
        assertTrue(result.getValue("questions").jsonArray.single()
            .jsonObject["requires_app_ui"]!!.jsonPrimitive.boolean)
        assertTrue(result.toString().contains("existing permission and question controls"))
        assertFalse(result.toString().contains("approved"))
        assertThrows(IllegalArgumentException::class.java) {
            voiceRequestProjection("server_A", "ses_other", permissions, questions)
        }
    }

    @Test fun extendedSessionToolSchemaNeverPermitsForgedScopeOrUnknownKeys() {
        val valid = buildJsonObject {
            put("server_id", "server_A"); put("session_id", "ses_target")
            put("cursor", JsonNull); put("limit", 8)
        }
        VoiceAssistantProtocol.validate("read_session", valid)
        VoiceAssistantProtocol.validate("list_requests", buildJsonObject {
            put("server_id", JsonNull); put("session_id", JsonNull)
        })
        // Older in-flight model calls still use the historical one-argument contract.
        VoiceAssistantProtocol.validate("read_session", buildJsonObject { put("cursor", JsonNull) })
        for (bad in listOf(
            JsonObject(valid + ("session_id" to JsonPrimitive("../../other"))),
            JsonObject(valid + ("limit" to JsonPrimitive(1000))),
            JsonObject(valid + ("approval" to JsonPrimitive("once"))),
            JsonObject(valid + ("server_id" to JsonPrimitive("server_A\nprivate"))),
        )) assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("read_session", bad)
        }
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("list_requests", buildJsonObject {
                put("server_id", "server_A"); put("session_id", "ses_target")
                put("decision", "always")
            })
        }
    }
}
