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

    @Test fun initialStandbyOutlivesConnectingWatchdogAndOnlyValidatedCommandsCanSend() = runTest {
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
        controller.textDraft("Do not send before session validation")
        assertEquals("", controller.state.value.textDraft)
        assertFalse(controller.sendText())
        advanceTimeBy(120_001); runCurrent()
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertEquals(0, sends)
        assertEquals(1, starts)

        controller.liveInferenceState(identity, VoiceLiveInferenceState(false, true))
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
