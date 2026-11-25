package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceStandbyControllerTest {
    private val model = VoiceModel("gpt-live-1.1", "openai", listOf("webrtc"), true)
    private val catalog = VoiceModels(listOf(model), model.model)

    @Test fun initialStandbyAllowsDraftingButOnlyAnExplicitSendAfterReadinessIsAdmitted() = runTest {
        lateinit var controller: VoiceController
        lateinit var transcript: (VoiceTranscriptUpdate) -> Unit
        var starts = 0
        var sends = 0
        controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, update ->
            starts++
            transcript = update
            controller.liveInferenceState(requireNotNull(controller.activeCallIdentity()),
                VoiceLiveInferenceState(standby = true, commandsReady = false))
            ready()
            awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.textSender = { _, _, _ -> sends++; true }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val identity = requireNotNull(controller.activeCallIdentity())
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertTrue(controller.state.value.liveStandby)
        controller.textDraft("Keep this unsent draft")
        assertEquals("Keep this unsent draft", controller.state.value.textDraft)
        assertFalse(controller.sendText())
        assertTrue(controller.state.value.transcript.isEmpty())
        advanceTimeBy(120_001); runCurrent()
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertEquals(0, sends)
        assertEquals(1, starts)

        controller.liveInferenceState(identity, VoiceLiveInferenceState(false, true))
        runCurrent()
        assertEquals("Keep this unsent draft", controller.state.value.textDraft)
        assertEquals(0, sends)
        transcript(VoiceTranscriptUpdate(VoiceTranscriptRole.USER, "Keep this conversation"))
        controller.assistantWorking(identity, true)
        controller.mute()
        controller.liveInferenceState(identity, VoiceLiveInferenceState(true, true))
        assertTrue(controller.state.value.muted)
        assertTrue(controller.state.value.assistantWorking)
        assertEquals("Keep this conversation", controller.state.value.transcript.single().text)
        assertEquals(identity, controller.activeCallIdentity())
        controller.textDraft("Continue the existing task")
        assertTrue(controller.sendText())
        assertEquals(1, sends)
        controller.liveInferenceState(identity, VoiceLiveInferenceState(false, true))
        assertTrue(controller.state.value.textSending)
        assertEquals(1, starts)
        controller.close(); runCurrent()
    }

    @Test fun laterStandbyReplyRemainsTextAfterResumeWithoutAnotherSendOrSpeech() = runTest {
        var sends = 0
        lateinit var requestId: String
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, _ ->
            ready(); awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.textSender = { _, id, _ -> sends++; requestId = id; true }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val call = requireNotNull(controller.activeCallIdentity())
        controller.liveInferenceState(call, VoiceLiveInferenceState(true, true))
        controller.textDraft("Show status")
        assertTrue(controller.sendText())
        val submitted = controller.state.value.transcript.single()
        assertEquals(VoiceTranscriptOrigin.TEXT, submitted.origin)
        controller.textResult(call, VoiceTextResult.Accepted(requestId))

        controller.liveInferenceState(call, VoiceLiveInferenceState(false, true))
        val unrelated = VoiceBackendAnswer("other", "Backend", "Unrelated", "Not this turn", typedItemId = "other")
        controller.backendAnswer(call, unrelated)
        assertFalse(controller.state.value.backendAnswers.single().replyInText)
        val exact = VoiceBackendAnswer(requestId, "Backend", "Show status", "All checks passed", typedItemId = requestId)
        controller.backendAnswer(call, exact)
        controller.backendAnswer(call, exact)
        val reply = controller.state.value.backendAnswers.single { it.replyInText }
        assertEquals(submitted.id, reply.requestMessageId)
        assertEquals("All checks passed", reply.text)
        assertEquals(listOf(submitted), controller.state.value.transcript)
        assertEquals(1, sends)
        assertFalse(controller.state.value.liveStandby)
        controller.close(); runCurrent()
    }

    @Test fun endedAndReplacedCallsRejectLateStandbyEvents() = runTest {
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, _ ->
            ready(); awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val previous = requireNotNull(controller.activeCallIdentity())
        controller.liveInferenceState(previous, VoiceLiveInferenceState(true, false))
        controller.stop(); runCurrent()
        controller.liveInferenceState(previous, VoiceLiveInferenceState(true, false))
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.liveStandby)
        assertTrue(controller.state.value.liveCommandsReady)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertNotEquals(previous, controller.activeCallIdentity())
        controller.liveInferenceState(previous, VoiceLiveInferenceState(true, false))
        assertFalse(controller.state.value.liveStandby)
        assertTrue(controller.state.value.liveCommandsReady)
        controller.close(); runCurrent()
    }

    @Test fun startupOptionChangeInvalidatesPermissionButNeverChangesAnActiveCall() = runTest {
        var starts = 0
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, _ ->
            starts++; ready(); awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        val pending = requireNotNull(controller.permissionRequest())
        assertTrue(controller.voiceOptionsChanged())
        controller.permissionResult(pending, true); runCurrent()
        assertEquals(0, starts)
        assertTrue(controller.state.value.loaded)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val identity = controller.activeCallIdentity()
        assertFalse(controller.voiceOptionsChanged())
        assertEquals(identity, controller.activeCallIdentity())
        assertEquals(1, starts)
        controller.close(); runCurrent()
    }
}
