package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceQueuedPermissionTest {
    private data class Admission(val target: VoiceCodingTarget, val prompt: String, val delivery: String)

    private class Repository : VoiceDelegationRepository {
        var requests = VoicePendingRequests()
        var beforePreflight: (Int) -> Unit = {}
        var preflights = 0
        var answer: String? = null
        val admissions = mutableListOf<Admission>()
        override fun isCurrent(target: VoiceCodingTarget) = true
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) {
            assertFalse(requireIdle)
            beforePreflight(++preflights)
        }
        override suspend fun preflightObservation(target: VoiceCodingTarget) = Unit
        override suspend fun pending(target: VoiceCodingTarget) = requests
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission =
            error("Explicit queue must use the delivery-aware admission path")
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String,
            delivery: String): VoicePromptAdmission {
            admissions += Admission(target, promptId, delivery)
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply =
            answer?.let { VoiceCodingReply.Final(it) } ?: VoiceCodingReply.Waiting
    }

    private class Harness(scope: TestScope) {
        val repository = Repository()
        val target = VoiceCodingTarget("server", ServerConnection("https://fixture.invalid", ""),
            ServerConnectionSnapshot(true, true, 1, 1), "ses_selected",
            VoiceCodingIdentity("/project", "project", 1, "build", null))
        val delivered = mutableListOf<List<JsonObject>>()
        val inputs = mutableListOf<VoiceDelegationInputEvent>()
        val bridge = VoiceDelegationBridge(scope, repository, VoiceDelegationProtocol(Json),
            deliver = { _, events -> delivered += events; true }, inputChanged = { inputs += it },
            timeoutMs = 1000, pollMs = 10, now = { scope.testScheduler.currentTime },
            promptId = { "msg_queued_fixture" })
        val owner = bridge.bind(VoiceCallIdentity("fixture-call", 1), target, VoiceEngine.LIVE)
        fun tool(delivery: String, current: () -> Boolean = { true }) = VoiceDelegationToolCall(
            "fixture-tool", "delegate", """{"text":"Do this after the current task"}""",
            VoiceDelegationDialect.LIVE_CLIENT_APPEND, delegationId = "fixture-tool",
            delivery = delivery, admissionCurrent = current)
        fun state() = bridge.state.value.requests.single()
        fun close() = bridge.invalidate(owner)
    }

    @Test fun queuedWorkIsAdmittedOnceAndWaitsWithoutAnsweringAnExistingPermission() = runTest {
        val h = Harness(this)
        val pending = VoicePendingRequests(permissions =
            listOf(PermissionRequest("perm_existing", "ses_selected", "shell")))
        h.repository.requests = pending
        try {
            val tool = h.tool("queue")
            val accepted = h.bridge.dispatch(h.owner, tool) as VoiceDelegationDispatch.Accepted
            runCurrent()
            assertEquals(listOf(Admission(h.target, accepted.promptId, "queue")), h.repository.admissions)
            assertEquals(2, h.repository.preflights)
            assertTrue(h.state().admitted)
            assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.state().phase)
            assertSame(pending, h.state().pendingInput)
            assertTrue(h.delivered.isEmpty())
            assertEquals(accepted.promptId, h.inputs.single().promptId)
            assertSame(pending, h.repository.requests)
            assertTrue(h.bridge.dispatch(h.owner, tool) is VoiceDelegationDispatch.Duplicate)
            assertEquals(1, h.repository.admissions.size)

            // Simulate the existing native permission flow completing, not another voice mutation.
            h.repository.requests = VoicePendingRequests()
            h.repository.answer = "The queued task finished."
            advanceTimeBy(11); runCurrent()
            assertEquals(VoiceDelegationPhase.DELIVERED, h.state().phase)
            assertEquals("The queued task finished.", h.state().observedResult?.text)
            assertEquals(1, h.delivered.size)
            assertEquals(1, h.repository.admissions.size)
        } finally { h.close() }
    }

    @Test fun steeringStillRefusesBothPendingPermissionsAndQuestionsBeforeAnyPost() = runTest {
        val cases = listOf(
            VoicePendingRequests(permissions =
                listOf(PermissionRequest("perm_existing", "ses_selected", "shell"))),
            VoicePendingRequests(questions =
                listOf(QuestionRequest("form_existing", "ses_selected", emptyList()))),
        )
        for (pending in cases) {
            val h = Harness(this)
            h.repository.requests = pending
            try {
                h.bridge.dispatch(h.owner, h.tool("steer"))
                runCurrent()
                assertTrue(h.repository.admissions.isEmpty())
                assertFalse(h.state().admissionAttempted)
                assertFalse(h.state().admitted)
                assertSame(pending, (h.state().outcome as VoiceDelegationOutcome.NeedsInput).requests)
                assertEquals(1, h.delivered.size)
            } finally { h.close() }
        }
    }

    @Test fun queuedWorkStillChecksNewInputAfterAsynchronousPreflight() = runTest {
        val h = Harness(this)
        var current = true
        h.repository.requests = VoicePendingRequests(permissions =
            listOf(PermissionRequest("perm_existing", "ses_selected", "shell")))
        h.repository.beforePreflight = { if (it == 2) current = false }
        try {
            h.bridge.dispatch(h.owner, h.tool("queue") { current })
            runCurrent()
            assertEquals(2, h.repository.preflights)
            assertTrue(h.repository.admissions.isEmpty())
            assertFalse(h.state().admissionAttempted)
            assertEquals(VoiceDelegationFailure.Reason.NEW_INPUT_BEFORE_ADMISSION,
                (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        } finally { h.close() }
    }

    @Test fun queuedWorkStillRejectsAChangedTargetBeforeAnyPost() = runTest {
        val h = Harness(this)
        h.repository.requests = VoicePendingRequests(questions =
            listOf(QuestionRequest("form_existing", "ses_selected", emptyList())))
        h.repository.beforePreflight = {
            if (it == 2) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        }
        try {
            h.bridge.dispatch(h.owner, h.tool("queue"))
            runCurrent()
            assertEquals(2, h.repository.preflights)
            assertTrue(h.repository.admissions.isEmpty())
            assertFalse(h.state().admissionAttempted)
            assertEquals(VoiceDelegationFailure.Reason.TARGET_CHANGED,
                (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        } finally { h.close() }
    }
}
