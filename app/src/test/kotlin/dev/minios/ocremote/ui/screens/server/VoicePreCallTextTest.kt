package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceCallIdentity
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.data.voice.VoiceLiveInferenceState
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoiceTextProblem
import dev.minios.ocremote.data.voice.VoiceTextResult
import dev.minios.ocremote.data.voice.VoiceTranscriptOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoicePreCallTextTest {
    private val exact = "  Проверь это 👋\n Не вноси изменений.  "
    private val model = VoiceModel("gpt-live-1.1", "openai", listOf("webrtc"), true)

    private fun TestScope.newController(start: suspend (Boolean, () -> Unit) -> Unit) =
        VoiceController(this, { VoiceModels(listOf(model), model.model) },
            { _, _, _, speaker, _, ready, _ -> start(speaker, ready) }, { true }, { 1 },
            reportFailure = {}).apply {
            credentialReady(true)
            open()
            runCurrent()
        }

    @Test fun freezesExactDraftAndAudioChoicesAndSendsOnceOnlyAfterActiveAndCommandReady() = runTest {
        var speakerAtStart: Boolean? = null
        val sent = mutableListOf<Triple<VoiceCallIdentity, String, String>>()
        val transportReady = CompletableDeferred<Unit>()
        lateinit var announceActive: () -> Unit
        lateinit var controller: VoiceController
        controller = newController { speaker, ready ->
            speakerAtStart = speaker
            assertTrue(controller.microphoneMuted.value)
            controller.liveInferenceState(controller.activeCallIdentity()!!, VoiceLiveInferenceState(false, false))
            announceActive = ready
            transportReady.await()
            ready()
            awaitCancellation()
        }
        controller.textSender = { identity, id, text -> sent += Triple(identity, id, text); true }
        try {
            controller.mute()
            controller.toggleSpeaker()
            assertNull(controller.permissionRequest(sendDraft = true))
            controller.textDraft(exact)
            assertFalse(controller.sendText())
            val token = requireNotNull(controller.permissionRequest(sendDraft = true))
            assertNull(controller.permissionRequest(sendDraft = true))
            assertNull(speakerAtStart)
            assertTrue(sent.isEmpty())
            controller.textDraft("A newer unsent draft")

            controller.permissionResult(token, true)
            runCurrent()
            assertEquals(true, speakerAtStart)
            assertTrue(controller.state.value.muted)
            assertTrue(controller.state.value.startTextPending)
            assertTrue(sent.isEmpty())

            transportReady.complete(Unit)
            runCurrent()
            assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
            assertFalse(controller.sendText()) // The manual action cannot overtake the queued one.
            assertTrue(sent.isEmpty())
            val call = requireNotNull(controller.activeCallIdentity())
            controller.liveInferenceState(call, VoiceLiveInferenceState(false, true))
            runCurrent()
            val (sentCall, requestId, payload) = sent.single()
            assertEquals(call, sentCall)
            assertEquals(exact, payload)
            val message = controller.state.value.transcript.single()
            assertEquals(exact, message.text)
            assertEquals(VoiceTranscriptOrigin.TEXT, message.origin)
            assertEquals("A newer unsent draft", controller.state.value.textDraft)
            assertFalse(controller.state.value.startTextPending)
            assertTrue(controller.state.value.textSending)
            controller.textResult(VoiceCallIdentity("old", 9), VoiceTextResult.Accepted(requestId))
            assertTrue(controller.state.value.textSending)
            controller.textResult(call, VoiceTextResult.Accepted(requestId))
            assertFalse(controller.state.value.textSending)
            announceActive()
            controller.liveInferenceState(call, VoiceLiveInferenceState(true, true))
            runCurrent()
            assertEquals(1, sent.size)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun permissionDenialsAndCanceledPermissionNeverSendAndPlainStartDoesNotReplay() = runTest {
        var starts = 0
        var sends = 0
        val controller = newController { _, ready -> starts++; ready(); awaitCancellation() }
        controller.textSender = { _, _, _ -> sends++; true }
        try {
            controller.textDraft(exact)
            val notificationToken = requireNotNull(controller.permissionRequest(sendDraft = true))
            controller.notificationsDenied(notificationToken)
            controller.permissionResult(notificationToken, true)
            val microphoneToken = requireNotNull(controller.permissionRequest(sendDraft = true))
            controller.permissionResult(microphoneToken, false)
            controller.permissionResult(microphoneToken, true)
            val abandonedToken = requireNotNull(controller.permissionRequest(sendDraft = true))
            controller.cancelStartText()
            controller.permissionResult(abandonedToken, true)
            runCurrent()
            assertEquals(0, starts)
            assertEquals(0, sends)
            assertEquals(exact, controller.state.value.textDraft)
            controller.permissionResult(requireNotNull(controller.permissionRequest()), true)
            runCurrent()
            assertEquals(1, starts)
            assertEquals(0, sends)
            assertEquals(exact, controller.state.value.textDraft)
            assertTrue(controller.sendText()) // The user may still explicitly send it.
            assertEquals(1, sends)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun startFailureAndDefiniteEnqueueRejectionPreserveTheDraftWithoutAutomaticRetry() = runTest {
        var starts = 0
        val controller = newController { _, ready ->
            if (++starts == 1) throw VoiceFailure(VoiceFailure.Reason.AUDIO_FOCUS)
            ready(); awaitCancellation()
        }
        val sent = mutableListOf<String>()
        controller.textSender = { _, _, text -> sent += text; false }
        try {
            controller.textDraft(exact)
            controller.permissionResult(requireNotNull(controller.permissionRequest(sendDraft = true)), true); runCurrent()
            assertEquals(VoicePhase.IDLE, controller.state.value.phase)
            assertEquals(exact, controller.state.value.textDraft)
            assertFalse(controller.state.value.startTextPending)
            assertTrue(sent.isEmpty())
            controller.permissionResult(requireNotNull(controller.permissionRequest(sendDraft = true)), true); runCurrent()
            assertEquals(listOf(exact), sent)
            assertEquals(exact, controller.state.value.textDraft)
            assertEquals(VoiceTextProblem.UNAVAILABLE, controller.state.value.textProblem)
            assertTrue(controller.state.value.transcript.isEmpty())
            controller.liveInferenceState(controller.activeCallIdentity()!!, VoiceLiveInferenceState(true, true))
            runCurrent()
            assertEquals(listOf(exact), sent)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun endingAdmittedPermissionBeforeTheStartCoroutineRunsReturnsToIdleWithoutSending() = runTest {
        val controller = newController { _, _ -> fail("Canceled call must not start") }
        controller.textSender = { _, _, _ -> fail("Canceled call must not send"); false }
        try {
            controller.textDraft(exact)
            controller.mute()
            controller.toggleSpeaker()
            controller.permissionResult(requireNotNull(controller.permissionRequest(sendDraft = true)), true)
            controller.stop()
            runCurrent()
            assertEquals(VoicePhase.IDLE, controller.state.value.phase)
            assertEquals(exact, controller.state.value.textDraft)
            assertTrue(controller.state.value.canStart)
            assertTrue(controller.state.value.muted)
            assertTrue(controller.state.value.speaker)
            assertFalse(controller.state.value.startTextPending)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun losingForegroundBeforeDispatchRetiresTextWithoutEndingTheAdmittedCall() = runTest {
        lateinit var controller: VoiceController
        controller = newController { _, ready ->
            controller.liveInferenceState(controller.activeCallIdentity()!!, VoiceLiveInferenceState(false, false))
            ready(); awaitCancellation()
        }
        val sent = mutableListOf<String>()
        controller.textSender = { _, _, text -> sent += text; true }
        try {
            controller.textDraft(exact)
            controller.permissionResult(requireNotNull(controller.permissionRequest(sendDraft = true)), true); runCurrent()
            assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
            controller.liveInferenceState(controller.activeCallIdentity()!!, VoiceLiveInferenceState(false, true))
            // Same Main turn: the state changed, but the waiting dispatch coroutine has not run yet.
            controller.cancelStartText()
            runCurrent()
            assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
            assertFalse(controller.state.value.startTextPending)
            assertEquals(exact, controller.state.value.textDraft)
            assertTrue(sent.isEmpty())
        } finally { controller.close(); runCurrent() }
    }

    @Test fun unavailableBackendPreservesTheDraftAndDoesNotEndOrDisableAnotherCall() = runTest {
        lateinit var controller: VoiceController
        controller = newController { _, ready ->
            controller.liveInferenceState(controller.activeCallIdentity()!!, VoiceLiveInferenceState(false, false))
            ready(); awaitCancellation()
        }
        val sent = mutableListOf<String>()
        controller.textSender = { _, _, text -> sent += text; true }
        try {
            controller.textDraft(exact)
            controller.permissionResult(requireNotNull(controller.permissionRequest(sendDraft = true)), true)
            runCurrent()
            val first = requireNotNull(controller.activeCallIdentity())
            controller.liveResponsesUnavailable(first)
            controller.liveInferenceState(first, VoiceLiveInferenceState(false, true))
            runCurrent()
            val voiceOnly = controller.state.value
            assertEquals(VoicePhase.ACTIVE, voiceOnly.phase)
            assertEquals(exact, voiceOnly.textDraft)
            assertEquals(VoiceTextProblem.UNAVAILABLE, voiceOnly.textProblem)
            assertFalse(voiceOnly.startTextPending)
            assertFalse(controller.sendText())
            assertTrue(sent.isEmpty())

            controller.stop(); runCurrent()
            controller.permissionResult(requireNotNull(controller.permissionRequest()), true); runCurrent()
            controller.liveResponsesUnavailable(first)
            val nextCall = requireNotNull(controller.activeCallIdentity())
            assertNotEquals(first, nextCall)
            controller.liveInferenceState(nextCall, VoiceLiveInferenceState(false, true))
            assertFalse(controller.state.value.liveResponsesUnavailable)
            assertTrue(controller.sendText())
            assertEquals(listOf(exact), sent)
        } finally { controller.close(); runCurrent() }
    }

    @Test fun endingAnUnacknowledgedSubmissionDoesNotRestoreOrReplayItOnTheNextCall() = runTest {
        val controller = newController { _, ready -> ready(); awaitCancellation() }
        val sent = mutableListOf<String>()
        controller.textSender = { _, _, text -> sent += text; true }
        try {
            controller.textDraft(exact)
            controller.permissionResult(requireNotNull(controller.permissionRequest(sendDraft = true)), true); runCurrent()
            assertTrue(controller.state.value.textSending)
            controller.stop(); runCurrent()
            assertEquals(VoiceTextProblem.UNCERTAIN, controller.state.value.textProblem)
            assertEquals("", controller.state.value.textDraft)
            assertNull(controller.permissionRequest(sendDraft = true))
            controller.permissionResult(requireNotNull(controller.permissionRequest()), true); runCurrent()
            assertEquals(listOf(exact), sent)
            assertTrue(controller.state.value.transcript.isEmpty())
        } finally { controller.close(); runCurrent() }
    }
}
