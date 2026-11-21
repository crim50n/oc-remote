package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallIdentity
import dev.minios.ocremote.data.voice.VoiceDelegationFailure
import dev.minios.ocremote.data.voice.VoiceDelegationOutcome
import dev.minios.ocremote.data.voice.VoiceTranscriptUpdate
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoiceCodingTarget
import dev.minios.ocremote.data.voice.VoiceCodingIdentity
import dev.minios.ocremote.data.voice.VoiceDelegationInputEvent
import dev.minios.ocremote.data.voice.VoicePendingRequests
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerTest {
    private val model = VoiceModel("gpt-realtime-2.1", "openai", listOf("webrtc", "websocket"), true)
    private val catalog = VoiceModels(listOf(model), model.model)

    @Test fun defaultApiRouteCannotStartUntilCredentialReadinessIsExplicit() = runTest {
        var calls = 0
        val controller = VoiceController(this, { catalog },
            { _, _, _, _, _, _, _ -> calls++ }, { true }, { 1 })
        assertEquals(dev.minios.ocremote.data.voice.VoiceCredentialSource.PHONE_OPENAI_KEY,
            controller.state.value.credentialSource)
        controller.open(); runCurrent()
        assertTrue(controller.state.value.loaded)
        assertFalse(controller.state.value.canStart)
        assertNull(controller.permissionRequest())
        assertEquals(0, calls)
        controller.credentialReady(true)
        assertTrue(controller.state.value.canStart)
        controller.close(); runCurrent()
    }

    @Test fun transcriptKeepsRolesWhileDetachedAndResetsForANewCall() = runTest {
        lateinit var text: (VoiceTranscriptUpdate) -> Unit
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, update ->
            text = update; ready(); awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        text(VoiceTranscriptUpdate(VoiceTranscriptRole.USER, "Привет"))
        text(VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "Здравствуйте"))
        assertEquals(listOf(VoiceTranscriptRole.USER, VoiceTranscriptRole.ASSISTANT), controller.state.value.transcript.map { it.role })
        assertEquals(listOf("Привет", "Здравствуйте"), controller.state.value.transcript.map { it.text })
        controller.stop(); runCurrent()
        assertEquals(2, controller.state.value.transcript.size) // Review remains available after End.
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertTrue(controller.state.value.transcript.isEmpty())
        controller.close(); runCurrent()
    }

    @Test fun playbackLimitIsNonfatalVisibleAndResetsOnlyForTheNextExplicitCall() = runTest {
        var calls = 0
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, _ ->
            calls++; ready(); awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.playbackLimited()
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertTrue(controller.state.value.playbackLimited)
        assertNull(controller.state.value.error)
        assertEquals(1, calls)
        controller.stop(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertFalse(controller.state.value.playbackLimited)
        assertEquals(2, calls)
        controller.close(); runCurrent()
    }

    @Test fun ambiguousReplyIsDistinctFromUnconfirmedAdmissionAndUnavailableSession() = runTest {
        var starts = 0
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, _ ->
            starts++; ready(); awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val call = requireNotNull(controller.activeCallIdentity())
        controller.executionResult(call, VoiceDelegationOutcome.Failed(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY))
        assertEquals(VoiceCodingProblem.REPLY_UNCERTAIN, controller.state.value.codingProblem)
        assertEquals(R.string.voice_target_reply_uncertain, codingErrorSummaryString(VoiceCodingProblem.REPLY_UNCERTAIN))
        assertEquals(R.string.voice_target_reply_uncertain_details, codingErrorString(VoiceCodingProblem.REPLY_UNCERTAIN))
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertNull(controller.state.value.error)
        controller.executionResult(VoiceCallIdentity("stale", -1),
            VoiceDelegationOutcome.Failed(VoiceDelegationFailure.Reason.NETWORK))
        assertEquals(VoiceCodingProblem.REPLY_UNCERTAIN, controller.state.value.codingProblem)
        controller.executionResult(call, VoiceDelegationOutcome.Failed(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION))
        assertEquals(VoiceCodingProblem.UNCERTAIN, controller.state.value.codingProblem)
        controller.executionResult(call, VoiceDelegationOutcome.Failed(VoiceDelegationFailure.Reason.NETWORK))
        assertEquals(VoiceCodingProblem.UNAVAILABLE, controller.state.value.codingProblem)
        assertEquals(1, starts)
        controller.close(); runCurrent()
    }

    @Test fun modelAccessDenialReachesUiWithoutRetryOrChangingSelectedModel() = runTest {
        val live = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
        var calls = 0
        val controller = VoiceController(this, { VoiceModels(listOf(live), live.model) },
            { chosen, _, _, _, _, ready, _ ->
                calls++
                assertEquals(live, chosen)
                ready()
                throw VoiceFailure(VoiceFailure.Reason.MODEL_ACCESS_DENIED)
            }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertEquals(VoiceFailure.Reason.MODEL_ACCESS_DENIED, controller.state.value.error)
        assertEquals(live.model, controller.state.value.selected)
        advanceTimeBy(120_001); runCurrent()
        assertEquals(1, calls)
        controller.close(); runCurrent()
    }

    @Test fun noCallWithoutExplicitPermissionAndNoHandshakeOnlyReadiness() = runTest {
        var calls = 0
        lateinit var ready: () -> Unit
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, onReady, _ ->
            calls++; ready = onReady; awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        assertEquals(0, calls)
        val denied = controller.permissionRequest()!!
        controller.permissionResult(denied, false); runCurrent()
        assertTrue(controller.state.value.permissionDenied)
        assertEquals(0, calls)
        val accepted = controller.permissionRequest()!!
        controller.permissionResult(accepted, true); runCurrent()
        assertEquals(1, calls)
        assertEquals(VoicePhase.CONNECTING, controller.state.value.phase)
        ready()
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        controller.close(); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
    }

    @Test fun closeOrConfigurationAbaInvalidatesPendingPermission() = runTest {
        var calls = 0
        var revision = 1L
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, _, _ -> calls++ }, { true }, { revision }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        val token = controller.permissionRequest()!!
        revision += 2
        controller.permissionResult(token, true); runCurrent()
        assertEquals(0, calls)
        controller.environmentChanged()
        assertFalse(controller.state.value.loaded)
        controller.refresh(); runCurrent()
        val next = controller.permissionRequest()!!
        controller.close()
        controller.permissionResult(next, true); runCurrent()
        assertEquals(0, calls)
    }

    @Test fun cancellationWaitsForAudioReleaseAndLateCallbacksCannotReviveOldCall() = runTest {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        lateinit var ready: () -> Unit
        lateinit var text: (VoiceTranscriptUpdate) -> Unit
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, onReady, onText ->
            calls++; ready = onReady; text = onText
            try { awaitCancellation() } finally { withContext(NonCancellable) { release.await() } }
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.stop(); runCurrent()
        assertEquals(VoicePhase.STOPPING, controller.state.value.phase)
        assertNull(controller.permissionRequest())
        ready(); text(VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "stale"))
        assertEquals(VoicePhase.STOPPING, controller.state.value.phase)
        assertTrue(controller.state.value.transcript.isEmpty())
        release.complete(Unit); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertEquals(1, calls)
    }

    @Test fun activeCallStopsOnRevisionChangeAndDoesNotAutomaticallyRestart() = runTest {
        var revision = 1L
        var calls = 0
        var released = 0
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, _ ->
            calls++; ready()
            try { awaitCancellation() } finally { released++ }
        }, { true }, { revision }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        revision += 2
        controller.environmentChanged(); runCurrent()
        assertEquals(1, released)
        assertFalse(controller.state.value.loaded)
        controller.refresh(); runCurrent()
        assertEquals(1, calls)
        assertTrue(controller.state.value.canStart)
    }

    @Test fun immediateCompletionOnMainLikeScopeDoesNotLeaveCompletedJobOrStoppingState() = runTest {
        val immediate = CoroutineScope(coroutineContext + UnconfinedTestDispatcher(testScheduler))
        var calls = 0
        val controller = VoiceController(immediate, { catalog }, { _, _, _, _, _, ready, _ ->
            calls++; ready(); awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open()
        assertTrue(controller.state.value.loaded)
        repeat(2) {
            controller.permissionResult(controller.permissionRequest()!!, true)
            assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
            controller.stop()
            assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        }
        assertEquals(2, calls)
    }

    @Test fun mutedRemoteErrorClearsBothMuteFieldsAndRetryCapturesAudio() {
        assertRemoteTerminationResetsMute(VoiceFailure.Reason.CONNECTION)
    }

    @Test fun mutedNormalRemoteCompletionClearsBothMuteFieldsAndRetryCapturesAudio() {
        assertRemoteTerminationResetsMute(null)
    }

    private fun assertRemoteTerminationResetsMute(error: VoiceFailure.Reason?) = runTest {
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val captureEnabled = mutableListOf<Boolean>()
        lateinit var controller: VoiceController
        controller = VoiceController(this, { catalog }, { _, _, _, _, _, ready, _ ->
            calls++
            // This is the same mute flow consumed by the media capture adapters.
            captureEnabled += !controller.microphoneMuted.value
            if (calls == 1) {
                ready()
                finish.await()
                if (error != null) throw VoiceFailure(error)
            } else {
                awaitCancellation()
            }
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.mute()
        assertTrue(controller.state.value.muted)
        assertTrue(controller.microphoneMuted.value)

        // No explicit End, refresh, route or key change between remote termination and retry.
        finish.complete(Unit); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertEquals(error, controller.state.value.error)
        assertFalse(controller.state.value.muted)
        assertFalse(controller.microphoneMuted.value)
        assertTrue(controller.state.value.canStart)
        controller.permissionResult(controller.permissionRequest()!!, true)
        assertEquals(VoicePhase.CONNECTING, controller.state.value.phase)
        assertFalse(controller.state.value.muted)
        assertFalse(controller.microphoneMuted.value)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(listOf(true, true), captureEnabled)
        controller.close(); runCurrent()
    }

    @Test fun delayedOldTeardownAndLateCallbacksCannotReviveOrUnmuteReplacementCall() = runTest {
        val release = CompletableDeferred<Unit>()
        val readyCallbacks = mutableListOf<() -> Unit>()
        val textCallbacks = mutableListOf<(VoiceTranscriptUpdate) -> Unit>()
        val currentCallbacks = mutableListOf<() -> Boolean>()
        var calls = 0
        val controller = VoiceController(this, { catalog }, { _, _, _, _, current, ready, text ->
            val first = ++calls == 1
            readyCallbacks += ready
            textCallbacks += text
            currentCallbacks += current
            ready()
            try { awaitCancellation() }
            finally { if (first) withContext(NonCancellable) { release.await() } }
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.mute()
        controller.stop(); runCurrent()
        assertEquals(VoicePhase.STOPPING, controller.state.value.phase)
        assertNull(controller.permissionRequest()) // Replacement waits for old audio release.
        assertFalse(currentCallbacks[0]())
        release.complete(Unit); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        readyCallbacks[0](); textCallbacks[0](VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "stale before retry"))
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)

        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.mute()
        readyCallbacks[0](); textCallbacks[0](VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "stale after retry")); runCurrent()
        assertEquals(2, calls)
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertTrue(controller.state.value.muted)
        assertTrue(controller.microphoneMuted.value)
        assertTrue(controller.state.value.transcript.isEmpty())
        assertTrue(currentCallbacks[1]())
        controller.close(); runCurrent()
    }

    @Test fun unavailableOrUnknownEngineCannotBeStartedAndStalledCallTimesOut() = runTest {
        var calls = 0
        val controller = VoiceController(this, { VoiceModels(listOf(model.copy(available = false),
            VoiceModel("future-engine", "provider", listOf("websocket"), true))) },
            { _, _, _, _, _, _, _ -> calls++ }, { true }, { 1 }).apply { credentialReady(true) }
        controller.open(); runCurrent()
        assertNull(controller.permissionRequest())
        assertEquals(0, calls)
        val stalled = VoiceController(this, { catalog }, { _, _, _, _, _, _, _ -> awaitCancellation() }, { true }, { 1 }).apply { credentialReady(true) }
        stalled.open(); runCurrent()
        stalled.permissionResult(stalled.permissionRequest()!!, true); runCurrent()
        advanceTimeBy(60_001); runCurrent()
        assertEquals(VoicePhase.IDLE, stalled.state.value.phase)
        assertEquals(VoiceFailure.Reason.CONNECTION, stalled.state.value.error)
    }

    private class Runner : VoiceExecutionRunner {
        var active: VoiceExecutionCall? = null
        var invalidations = 0
        override fun isCurrent(target: VoiceCodingTarget) = true
        override fun invalidate() { invalidations++ }
        override suspend fun run(call: VoiceExecutionCall) { active = call; call.ready(); awaitCancellation() }
    }

    @Test fun targetIsTypedOptInAndExecutionNeverFallsBackToStandalone() = runTest {
        var standalone = 0
        val runner = Runner()
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, _, _ ->
            standalone++; awaitCancellation()
        }, { true }, { 1 }).apply { credentialReady(true) }
        controller.executionRunner(runner)
        controller.open(); runCurrent()
        assertFalse(controller.state.value.executionRequested)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(1, standalone)
        assertNull(runner.active)
        controller.stop(); runCurrent()
        val target = target()
        controller.executionTarget(target)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertSame(target, runner.active!!.target)
        assertEquals(1, standalone)
        assertEquals("coding-server", controller.state.value.codingServerId)
        assertEquals("ses_target", controller.state.value.codingSessionId)
        assertTrue(controller.state.value.capabilities.delegation)
        controller.close(); runCurrent()
    }

    @Test fun pendingInputIsStateOnlyAndLateInputReadyTextOrEndCannotAffectReplacementCall() = runTest {
        val runner = Runner()
        val controller = VoiceController(this, { catalog }, { _, _, _, _, _, _, _ -> fail("No fallback") }, { true }, { 1 }).apply { credentialReady(true) }
        controller.executionRunner(runner)
        val target = target()
        controller.executionTarget(target)
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        val old = runner.active!!
        val requests = VoicePendingRequests(permissions = listOf(PermissionRequest("p", "ses_target", "shell")))
        val input = VoiceDelegationInputEvent(old.identity, "tool", "coding-server", "ses_target", "msg_prompt", requests)
        old.input(input)
        assertEquals("p", controller.state.value.pendingPermissions.single().id)
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        controller.stop(); runCurrent()
        assertTrue(controller.state.value.pendingPermissions.isEmpty())
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        old.input(input); old.ready(); old.transcript(VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "stale")); old.end(); runCurrent()
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        assertTrue(controller.state.value.pendingPermissions.isEmpty())
        assertTrue(controller.state.value.transcript.isEmpty())
        assertNotEquals(old.identity, runner.active!!.identity)
        controller.close(); runCurrent()
    }

    @Test fun unsupportedEngineWithExecutionSelectedCannotStartOrSilentlyBecomeStandalone() = runTest {
        val grok = VoiceModel("grok-voice-3.0", "xai", listOf("websocket"), true)
        var standalone = 0
        val controller = VoiceController(this, { VoiceModels(listOf(grok), grok.model) },
            { _, _, _, _, _, _, _ -> standalone++ }, { true }, { 1 }).apply { credentialReady(true) }
        controller.executionRunner(Runner())
        controller.executionTarget(target())
        controller.open(); runCurrent()
        assertTrue(controller.state.value.capabilities.standalone)
        assertFalse(controller.state.value.capabilities.delegation)
        assertFalse(controller.state.value.canStart)
        assertNull(controller.permissionRequest())
        assertEquals(0, standalone)
        controller.executionTarget(null)
        assertTrue(controller.state.value.canStart)
        controller.close(); runCurrent()
    }

    private fun target() = VoiceCodingTarget("coding-server", ServerConnection("https://coding.example", "Bearer CODE"),
        ServerConnectionSnapshot(true, true, 1, 1), "ses_target",
        VoiceCodingIdentity("/project", "prj", 1, null, null))
}
