package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.data.voice.VoiceAudioOutput
import dev.minios.ocremote.data.voice.VoiceAudioRouteBackend
import dev.minios.ocremote.data.voice.VoiceAudioRouteState
import dev.minios.ocremote.data.voice.VoiceCodingIdentity
import dev.minios.ocremote.data.voice.VoiceCodingTarget
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoicePreCallSpeakerTest {
    private val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
    private val catalog = VoiceModels(listOf(model), model.model)

    @Test fun choosingSpeakerWhileIdleOrLoadingDoesNotStartMediaOrAcquireAnAudioRoute() = runTest {
        val loaded = CompletableDeferred<Unit>()
        var calls = 0
        val controller = VoiceController(this, { loaded.await(); catalog },
            { _, _, _, _, _, _, _ -> calls++ }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        try {
            assertEquals(VoicePhase.LOADING, controller.state.value.phase)
            controller.toggleSpeaker()
            assertTrue(controller.state.value.speaker)
            assertEquals(VoiceAudioRouteState(), controller.audioRoutes.state.value)
            assertFalse(controller.microphoneMuted.value)
            loaded.complete(Unit); runCurrent()
            assertEquals(VoicePhase.IDLE, controller.state.value.phase)
            assertTrue(controller.state.value.speaker)
            controller.toggleSpeaker()
            assertFalse(controller.state.value.speaker)
            assertEquals(0, calls)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun permissionDenialRetainsChoiceAndConnectingDoesNotEraseItBeforeAudioBinds() = runTest {
        val received = mutableListOf<Boolean>()
        val controller = VoiceController(this, { catalog },
            { _, _, _, speaker, _, _, _ -> received += speaker; awaitCancellation() }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        try {
            controller.toggleSpeaker()
            controller.permissionResult(controller.permissionRequest()!!, false); runCurrent()
            assertTrue(controller.state.value.permissionDenied)
            assertTrue(controller.state.value.speaker)
            assertTrue(received.isEmpty())
            controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
            assertEquals(listOf(true), received)
            assertEquals(VoicePhase.CONNECTING, controller.state.value.phase)
            assertTrue("No observed route yet; retain the captured choice", controller.state.value.speaker)
            controller.toggleSpeaker(); runCurrent()
            assertTrue("The startup snapshot cannot change mid-connection", controller.state.value.speaker)
        } finally { controller.close(); runCurrent() }
        assertTrue(controller.state.value.speaker)
    }

    @Test fun turningPreselectionOffBeforePermissionResultKeepsDefaultRouting() = runTest {
        val received = mutableListOf<Boolean>()
        val controller = VoiceController(this, { catalog },
            { _, _, _, speaker, _, ready, _ -> received += speaker; ready(); awaitCancellation() }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        try {
            controller.toggleSpeaker()
            assertTrue(controller.state.value.speaker)
            val token = controller.permissionRequest()!!
            controller.toggleSpeaker()
            assertFalse(controller.state.value.speaker)
            controller.permissionResult(token, true); runCurrent()
            assertEquals(listOf(false), received)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun actualRouteWinsDuringCallButDoesNotOverwriteTheNextExplicitPreselection() = runTest {
        var writes = 0
        val backend = object : VoiceAudioRouteBackend {
            override fun read() = VoiceAudioRouteState(VoiceAudioOutput.EARPIECE, true)
            override fun setSpeaker(enabled: Boolean): Boolean { writes++; return false }
        }
        val received = mutableListOf<Boolean>()
        lateinit var controller: VoiceController
        controller = VoiceController(this, { catalog },
            { _, _, _, speaker, current, ready, _ ->
                received += speaker
                val binding = controller.audioRoutes.attach(backend, current)
                try {
                    if (speaker) controller.audioRoutes.speaker(true)
                    ready(); awaitCancellation()
                } finally { binding.close() }
            }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        try {
            controller.toggleSpeaker()
            assertTrue(controller.state.value.speaker)
            assertEquals(0, writes)
            controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
            assertEquals(listOf(true), received)
            assertEquals(1, writes)
            assertFalse("A refused route must not be painted as active speaker", controller.state.value.speaker)
            controller.stop(); runCurrent()
            assertEquals(VoicePhase.IDLE, controller.state.value.phase)
            assertTrue("Idle displays only the explicit pre-call choice", controller.state.value.speaker)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun linkedExecutionReceivesPreselectionWithoutAnyStandaloneCall() = runTest {
        var received: VoiceExecutionCall? = null
        val target = VoiceCodingTarget("server", ServerConnection("https://fixture.invalid", "Bearer FIXTURE"),
            ServerConnectionSnapshot(true, true, 1, 1), "session", VoiceCodingIdentity("/repo", "project", 1, "build", null))
        val controller = VoiceController(this, { catalog },
            { _, _, _, _, _, _, _ -> error("Must stay on the selected execution route") }, { true }, { 1 }).apply { credentialReady(true) }
        controller.executionRunner(object : VoiceExecutionRunner {
            override fun isCurrent(target: VoiceCodingTarget) = true
            override fun invalidate() = Unit
            override suspend fun run(call: VoiceExecutionCall) {
                assertTrue("Linked media must see the mute gate before its first capture", controller.microphoneMuted.value)
                received = call
                call.ready()
                awaitCancellation()
            }
        })
        controller.open(); runCurrent()
        try {
            controller.toggleSpeaker()
            controller.mute()
            controller.executionTarget(target)
            assertTrue("Preflight target binding must preserve the choice", controller.state.value.speaker)
            assertTrue(controller.state.value.muted)
            controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
            assertSame(target, received?.target)
            assertEquals(true, received?.speaker)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun initiallyMutedRtcAndSocketUseTheCheckedChoiceBeforeMediaAndRestoreItAfterActiveChanges() = runTest {
        val selectable = VoiceModel("gpt-realtime-2.1", "openai", listOf("webrtc", "websocket"), true)
        val startup = mutableListOf<Triple<String, Boolean, Boolean>>()
        val load = CompletableDeferred<Unit>()
        lateinit var controller: VoiceController
        controller = VoiceController(this, { load.await(); VoiceModels(listOf(selectable), selectable.model) },
            { _, transport, _, speaker, _, ready, _ ->
                startup += Triple(transport, speaker, controller.microphoneMuted.value)
                ready()
                awaitCancellation()
            }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        try {
            assertEquals(VoicePhase.LOADING, controller.state.value.phase)
            controller.mute()
            controller.toggleSpeaker()
            assertTrue(startup.isEmpty())
            assertEquals(VoiceAudioRouteState(), controller.audioRoutes.state.value)
            load.complete(Unit); runCurrent()
            assertTrue(controller.state.value.muted)
            assertTrue(controller.state.value.speaker)
            controller.permissionResult(requireNotNull(controller.permissionRequest()), false)
            assertTrue(controller.state.value.muted)
            assertTrue(startup.isEmpty())

            for (transport in selectable.transports) {
                controller.transport(transport)
                controller.permissionResult(requireNotNull(controller.permissionRequest()), true)
                assertTrue(controller.state.value.muted)
                controller.mute()
                assertTrue("Connecting cannot unmute", controller.microphoneMuted.value)
                runCurrent()
                assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
                controller.mute()
                assertFalse(controller.microphoneMuted.value)
                controller.stop(); runCurrent()
                assertEquals(VoicePhase.IDLE, controller.state.value.phase)
                assertTrue(controller.state.value.speaker)
                assertTrue(controller.microphoneMuted.value)
            }
            assertEquals(listOf(Triple("webrtc", true, true), Triple("websocket", true, true)), startup)
            controller.mute()
            controller.toggleSpeaker()
            assertFalse(controller.state.value.muted)
            assertFalse(controller.state.value.speaker)
        } finally { controller.close(); runCurrent() }
    }
}
