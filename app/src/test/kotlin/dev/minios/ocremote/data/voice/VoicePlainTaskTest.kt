package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoicePlainTaskTest {
    @Test fun codingChatReceivesExactlyTheSelectedAssistantsTask() {
        val text = "Исправь ошибку загрузки моделей и запусти тесты."
        val call = VoiceLiveClientProtocol().tool("task", text)
        assertEquals("task", call.delegationId)
        assertEquals("delegate", call.name)
        val arguments = Json.parseToJsonElement(call.arguments).jsonObject
        assertEquals(setOf("text"), arguments.keys)
        assertEquals(text, arguments.getValue("text").jsonPrimitive.content)
        assertFalse(call.arguments.contains("READ-ONLY"))
        assertFalse(call.arguments.contains("conversationReferences"))
    }
    @Test fun explicitlyRequestedRestrictionsAreNotStrippedFromTheTask() {
        val text = "Посмотри исходники. Не изменяй файлы и не запускай команды."
        assertEquals(text, Json.parseToJsonElement(VoiceLiveClientProtocol().tool("task", text).arguments)
            .jsonObject.getValue("text").jsonPrimitive.content)
    }
    @Test fun taskSizeLimitRejectsRatherThanSilentlyClippingRestrictions() {
        for (text in listOf(" ", "x".repeat(VoiceLiveClientProtocol.MAX_UTTERANCE + 1))) {
            try { VoiceLiveClientProtocol().tool("task", text); fail("Invalid task") }
            catch (error: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.INVALID_ARGUMENTS, error.reason) }
        }
    }
}
