package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceAudioOutput
import dev.minios.ocremote.data.voice.VoiceAudioRouteBackend
import dev.minios.ocremote.data.voice.VoiceAudioRouteControl
import dev.minios.ocremote.data.voice.VoiceAudioRouteState
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSpeakerControlTest {
    private class Backend : VoiceAudioRouteBackend {
        var actual = VoiceAudioRouteState(VoiceAudioOutput.EARPIECE, true)
        val requests = mutableListOf<Boolean>()
        override fun read() = actual
        override fun setSpeaker(enabled: Boolean): Boolean {
            requests += enabled
            return true
        }
    }

    @Test fun observedOutputOwnsSelectedStateAndSpeakerDoesNotChangeMuteOrRestartMedia() = runTest {
        val model = VoiceModel("gpt-realtime-2.1", "openai", listOf("websocket"), true)
        val backend = Backend()
        var calls = 0
        lateinit var binding: VoiceAudioRouteControl.Binding
        lateinit var controller: VoiceController
        controller = VoiceController(this, { VoiceModels(listOf(model), model.model) },
            { _, _, _, initialSpeaker, current, ready, _ ->
                calls++
                assertFalse(initialSpeaker)
                binding = controller.audioRoutes.attach(backend, current)
                try { ready(); awaitCancellation() } finally { binding.close() }
            }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        assertTrue(backend.requests.isEmpty())
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertTrue(controller.state.value.speakerAvailable)
        controller.mute()
        controller.toggleSpeaker(); runCurrent()
        assertEquals(listOf(true), backend.requests)
        assertFalse(controller.state.value.speaker)
        assertTrue(controller.state.value.muted)
        assertTrue(controller.microphoneMuted.value)
        backend.actual = VoiceAudioRouteState(VoiceAudioOutput.SPEAKER, true)
        binding.refresh(); runCurrent()
        assertTrue(controller.state.value.speaker)
        controller.toggleSpeaker(); runCurrent()
        assertEquals(listOf(true, false), backend.requests)
        // A system route change is observed, not fought with an automatic speaker request.
        backend.actual = VoiceAudioRouteState(VoiceAudioOutput.EXTERNAL, false)
        binding.refresh(); runCurrent()
        assertFalse(controller.state.value.speaker)
        assertFalse(controller.state.value.speakerAvailable)
        controller.toggleSpeaker()
        assertEquals(listOf(true, false), backend.requests)
        assertEquals(1, calls)
        controller.close(); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.speakerAvailable)
        assertFalse(controller.state.value.muted)
        assertEquals(1, calls)
    }

    @Test fun connectingStoppingAndReleasedCallsCannotRouteAndLateEventsDoNotReviveThem() = runTest {
        val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
        val backend = Backend()
        val release = CompletableDeferred<Unit>()
        lateinit var binding: VoiceAudioRouteControl.Binding
        lateinit var onReady: () -> Unit
        lateinit var controller: VoiceController
        controller = VoiceController(this, { VoiceModels(listOf(model), model.model) },
            { _, _, _, _, current, ready, _ ->
                onReady = ready
                binding = controller.audioRoutes.attach(backend, current)
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { release.await() }
                    binding.close()
                }
            }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.toggleSpeaker()
        assertTrue(backend.requests.isEmpty())
        onReady(); runCurrent()
        controller.stop(); runCurrent()
        assertEquals(VoicePhase.STOPPING, controller.state.value.phase)
        controller.toggleSpeaker()
        backend.actual = VoiceAudioRouteState(VoiceAudioOutput.SPEAKER, true)
        binding.refresh(); onReady(); runCurrent()
        assertFalse(controller.state.value.speakerAvailable)
        assertTrue(backend.requests.isEmpty())
        release.complete(Unit); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.speaker)
        binding.refresh(); runCurrent()
        controller.toggleSpeaker()
        assertTrue(controller.state.value.speaker) // Next-call preference only.
        assertFalse(controller.state.value.speakerAvailable)
        assertTrue(backend.requests.isEmpty())
        controller.close(); runCurrent()
    }
}
