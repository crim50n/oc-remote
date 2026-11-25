package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoiceCallIdentity
import dev.minios.ocremote.data.voice.VoiceTextResult
import dev.minios.ocremote.data.voice.VoiceTextProblem
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.data.voice.VoiceTranscriptOrigin
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceComposerControllerTest {
    private fun controller(scope: TestScope, started: () -> Unit = {}): VoiceController {
        val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
        return VoiceController(scope, { VoiceModels(listOf(model), model.model) },
            { _, _, _, _, _, ready, _ -> started(); ready(); awaitCancellation() }, { true }, { 1 }).apply { credentialReady(true) }
    }
    @Test fun draftDoesNotStartAudioAndIsSentOnlyToCurrentCallWithOneSubmission() = runTest {
        var calls = 0
        val controller = controller(this) { calls++ }
        val sent = mutableListOf<Triple<VoiceCallIdentity, String, String>>()
        controller.textSender = { call, id, text -> sent += Triple(call,id,text); true }
        controller.open(); runCurrent()
        controller.textDraft("Проверь сессию, не меняя файлы.")
        assertFalse(controller.sendText()); assertEquals(0, calls); assertTrue(sent.isEmpty())
        assertEquals("Проверь сессию, не меняя файлы.", controller.state.value.textDraft)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.textDraft("Проверь сессию, не меняя файлы.")
        assertTrue(controller.sendText()); assertFalse(controller.sendText())
        assertEquals(1, sent.size); assertEquals(1, calls)
        assertEquals("", controller.state.value.textDraft)
        val message = controller.state.value.transcript.single()
        assertEquals(VoiceTranscriptRole.USER, message.role); assertEquals(VoiceTranscriptOrigin.TEXT,message.origin)
        val request = sent.single()
        controller.textResult(VoiceCallIdentity("wrong", 9), VoiceTextResult.Answer(request.second, "WRONG"))
        assertTrue(controller.state.value.textSending)
        controller.textResult(request.first, VoiceTextResult.Answer(request.second, "Готовый ответ помощника"))
        assertFalse(controller.state.value.textSending)
        assertEquals(1, controller.state.value.transcript.size)
        assertEquals(VoiceTranscriptRole.USER, controller.state.value.transcript.single().role)
        assertFalse(controller.state.value.transcript.any { it.text == "Готовый ответ помощника" })
        controller.close(); runCurrent()
    }
    @Test fun rejectedEnqueueKeepsTheDraftAndNeverAddsAnUnsentMessageToTranscript() = runTest {
        val controller = controller(this); controller.textSender = { _, _, _ -> false }
        controller.open(); runCurrent(); controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.textDraft("Keep exact text")
        assertFalse(controller.sendText())
        assertEquals("Keep exact text",controller.state.value.textDraft)
        assertTrue(controller.state.value.transcript.isEmpty())
        assertEquals(VoiceTextProblem.UNAVAILABLE,controller.state.value.textProblem)
        controller.close(); runCurrent()
    }
    @Test fun nextDraftAndMuteSurviveReplyWhileLateOldCallResultCannotChangeNewState() = runTest {
        val controller = controller(this)
        var request: Pair<VoiceCallIdentity,String>? = null
        controller.textSender = { call,id,_ -> request=call to id;true }
        controller.open(); runCurrent(); controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.mute();controller.textDraft("First");assertTrue(controller.sendText())
        controller.textDraft("Unsent next draft")
        val (call,id)=request!!
        controller.textResult(call,VoiceTextResult.Answer(id,"Actual answer"))
        assertEquals("Unsent next draft",controller.state.value.textDraft)
        assertTrue(controller.state.value.muted)
        controller.close();runCurrent()
        controller.textResult(call,VoiceTextResult.Answer(id,"Late"))
        assertFalse(controller.state.value.transcript.any { it.text=="Late" })
    }
    @Test fun layoutFollowsWindowShapeNotTheDeviceName() {
        assertTrue(voiceWideCall(900f,400f)); assertTrue(voiceWideCall(600f,260f))
        assertFalse(voiceWideCall(392f,700f)); assertFalse(voiceWideCall(500f,900f))
    }
    @Test fun catalogRefreshKeepsSuccessfulCallEvidenceButCredentialRevisionClearsIt() = runTest {
        var revision = 1L
        val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
        val controller = VoiceController(this, { VoiceModels(listOf(model), model.model) },
            { _, _, _, _, _, ready, _ -> ready(); awaitCancellation() }, { true }, { revision }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(VoiceModelCallStatus.CONNECTED, controller.state.value.modelCallStatus[model.model])
        controller.stop(); runCurrent(); controller.refresh(); runCurrent()
        assertEquals(VoiceModelCallStatus.CONNECTED, controller.state.value.modelCallStatus[model.model])
        revision++; controller.environmentChanged()
        assertTrue(controller.state.value.modelCallStatus.isEmpty())
        controller.close(); runCurrent()
    }

    @Test fun visualMeterCannotSurviveMuteEndOrOldCallIdentity() = runTest {
        val controller = controller(this)
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val identity = controller.activeCallIdentity()!!
        controller.audioLevels(identity, dev.minios.ocremote.data.voice.VoiceAudioLevels(0.8f,0.6f))
        assertEquals(0.8f,controller.audioLevels.value.user)
        controller.mute()
        assertEquals(0f,controller.audioLevels.value.user)
        assertEquals(0.6f,controller.audioLevels.value.assistant)
        controller.assistantWorking(identity,true);assertTrue(controller.state.value.assistantWorking)
        controller.stop();runCurrent()
        controller.audioLevels(identity, dev.minios.ocremote.data.voice.VoiceAudioLevels(1f,1f))
        controller.assistantWorking(identity,true)
        assertEquals(dev.minios.ocremote.data.voice.VoiceAudioLevels(),controller.audioLevels.value)
        assertFalse(controller.state.value.assistantWorking)
        controller.textDraft("Prepare the next call")
        assertEquals("Prepare the next call", controller.state.value.textDraft)
        controller.close();runCurrent()
    }

}
