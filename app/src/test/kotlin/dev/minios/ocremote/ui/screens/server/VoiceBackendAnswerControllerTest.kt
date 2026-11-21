package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceBackendAnswer
import dev.minios.ocremote.data.voice.VoiceCallIdentity
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.data.voice.VoiceTranscriptUpdate
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceBackendAnswerControllerTest {
    @Test fun backendDetailsFollowExactCallAndDisappearOnlyWhenANewCallStarts() = runTest {
        lateinit var transcript: (VoiceTranscriptUpdate) -> Unit
        var sentId: String? = null
        var revision = 1L
        val model = VoiceModel("gpt-realtime-2.1", "openai", listOf("webrtc"), true)
        val controller = VoiceController(this, { VoiceModels(listOf(model), model.model) },
            { _, _, _, _, _, ready, update -> transcript = update; ready(); awaitCancellation() },
            { true }, { revision }).apply { credentialReady(true) }
        controller.textSender = { _, id, _ -> sentId = id; true }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val oldCall = requireNotNull(controller.activeCallIdentity())
        controller.textDraft("Original input"); assertTrue(controller.sendText())
        val id = requireNotNull(sentId)
        val event = VoiceBackendAnswer(id, "Captured model", "Original input",
            "Exact final\n", typedItemId = id)
        controller.backendAnswer(VoiceCallIdentity("wrong-call", oldCall.epoch), event)
        assertTrue(controller.state.value.backendAnswers.isEmpty())
        controller.backendAnswer(oldCall, event)
        val originalMessageId = controller.state.value.transcript.single().id
        assertEquals(originalMessageId, controller.state.value.backendAnswers.single().requestMessageId)
        transcript(VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "Spoken answer", startMs = 100, endMs = 200))
        assertEquals(originalMessageId, controller.state.value.backendAnswers.single().requestMessageId)
        controller.stop(); runCurrent()
        assertEquals("Exact final\n", controller.state.value.backendAnswers.single().text)
        controller.backendAnswer(oldCall, VoiceBackendAnswer("late", "Model", "Late input", "Late answer"))
        assertEquals(1, controller.state.value.backendAnswers.size)

        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val newCall = requireNotNull(controller.activeCallIdentity())
        assertNotEquals(oldCall, newCall)
        assertTrue(controller.state.value.backendAnswers.isEmpty())
        controller.backendAnswer(oldCall, event)
        assertTrue(controller.state.value.backendAnswers.isEmpty())
        revision++
        controller.backendAnswer(newCall, event)
        assertTrue(controller.state.value.backendAnswers.isEmpty())
        controller.close(); runCurrent()
    }
}
