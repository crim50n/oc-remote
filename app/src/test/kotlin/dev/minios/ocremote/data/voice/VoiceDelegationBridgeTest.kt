package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceDelegationBridgeTest {
    private class FakeRepository : VoiceDelegationRepository {
        var current = true
        var readsToFail = 0
        var idleOnlyFailure: VoiceDelegationFailure.Reason? = null
        var preflightFailure: VoiceDelegationFailure.Reason? = null
        var requests = VoicePendingRequests()
        var beforeAdmit: suspend () -> Unit = {}
        var onPreflight: suspend () -> Unit = {}
        var onReply: suspend () -> VoiceCodingReply = { VoiceCodingReply.Waiting }
        var onReplyForPrompt: (suspend (String) -> VoiceCodingReply)? = null
        var afterAdmitRequests: VoicePendingRequests? = null
        var admitFailure: VoiceDelegationFailure.Reason? = null
        var ackSession: String? = null
        var ackPrompt: String? = null
        val admitted = mutableListOf<Triple<VoiceCodingTarget, String, String>>()
        val attachmentBatches = mutableListOf<List<PromptPart>>()
        var replyReads = 0
        val replyPromptIds = mutableListOf<String>()
        val preflightModes = mutableListOf<Boolean>()

        override fun isCurrent(target: VoiceCodingTarget) = current
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) {
            preflightModes += requireIdle
            onPreflight()
            if (readsToFail-- > 0) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NETWORK)
            preflightFailure?.let { throw VoiceDelegationFailure(it) }
            if (requireIdle) idleOnlyFailure?.let { throw VoiceDelegationFailure(it) }
        }
        override suspend fun pending(target: VoiceCodingTarget) =
            if (admitted.isNotEmpty()) afterAdmitRequests ?: requests else requests

        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            admitted += Triple(target, promptId, text)
            beforeAdmit()
            admitFailure?.let { throw VoiceDelegationFailure(it) }
            return VoicePromptAdmission(ackSession ?: target.sessionId, ackPrompt ?: promptId)
        }
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String,
            delivery: String, attachments: List<PromptPart>): VoicePromptAdmission {
            attachmentBatches += attachments.toList()
            return admit(target, promptId, text, delivery)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply {
            replyReads++
            replyPromptIds += promptId
            return onReplyForPrompt?.invoke(promptId) ?: onReply()
        }
    }

    private class Harness(scope: TestScope, maxQueued: Int = 8, maxRequests: Int = 128, maxAwaiting: Int = 1) {
        val json = Json { ignoreUnknownKeys = true }
        val repository = FakeRepository()
        val target = target()
        val sent = mutableListOf<Pair<VoiceCallIdentity, List<JsonObject>>>()
        val inputEvents = mutableListOf<VoiceDelegationInputEvent>()
        var enqueueSucceeds = true
        var sequence = 0
        val bridge = VoiceDelegationBridge(scope, repository, VoiceDelegationProtocol(json), { call, events ->
            sent += call to events
            enqueueSucceeds
        }, { inputEvents += it }, timeoutMs = 1000, pollMs = 10, maxQueued = maxQueued, maxRequests = maxRequests,
            now = { scope.testScheduler.currentTime }, promptId = { "msg_test_${++sequence}" }, maxAwaiting = maxAwaiting)
        val owner = bridge.bind(VoiceCallIdentity("phone-call", 1), target, VoiceEngine.REALTIME)
        fun tool(id: String = "tool-1", text: String = "inspect the project") =
            VoiceDelegationToolCall(id, "delegate", buildJsonObject { put("text", text) }.toString(),
                VoiceDelegationDialect.REALTIME_FUNCTION)
        fun state() = bridge.state.value.requests.last()
        fun output() = json.parseToJsonElement(sent.last().second.first()["item"]!!.jsonObject["output"]!!.jsonPrimitive.content).jsonObject
        fun close() = bridge.invalidate(owner)
    }

    @Test fun defaultAdmissionBudgetRetainsOneObserverUntilAFiveHundredSecondTaskReturns() = runTest {
        val repository = FakeRepository()
        val sent = mutableListOf<List<JsonObject>>()
        repository.onReply = {
            if (testScheduler.currentTime < 500_000) VoiceCodingReply.Waiting else VoiceCodingReply.Final("FINAL_947")
        }
        val bridge = VoiceDelegationBridge(this, repository, VoiceDelegationProtocol(Json),
            { _, events -> sent += events; true }, {}, now = { testScheduler.currentTime })
        val owner = bridge.bind(VoiceCallIdentity("fixture", 1), target(), VoiceEngine.REALTIME)
        val task = VoiceDelegationToolCall("call", "delegate", """{"text":"Review"}""",
            VoiceDelegationDialect.REALTIME_FUNCTION)
        bridge.dispatch(owner, task)
        runCurrent()
        advanceTimeBy(490_000); runCurrent()
        assertTrue(sent.isEmpty())
        assertEquals(VoiceDelegationPhase.WAITING, bridge.state.value.requests.single().phase)
        advanceTimeBy(20_000); runCurrent()
        assertEquals(1, repository.admitted.size)
        assertEquals(1, sent.size)
        assertTrue(sent.single().toString().contains("FINAL_947"))
        bridge.invalidate(owner)
    }

    @Test fun admissionAckDoesNotSpeakAndDuplicateCallsDeliverFinalOnlyOnce() = runTest {
        val h = Harness(this)
        val reply = CompletableDeferred<VoiceCodingReply>()
        h.repository.onReply = { reply.await() }
        val accepted = h.bridge.dispatch(h.owner, h.tool()) as VoiceDelegationDispatch.Accepted
        runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING, h.state().phase)
        assertTrue(h.state().admitted)
        assertTrue(h.sent.isEmpty())
        val duplicate = h.bridge.dispatch(h.owner, h.tool()) as VoiceDelegationDispatch.Duplicate
        assertEquals(accepted.promptId, duplicate.promptId)
        assertEquals(1, h.repository.admitted.size)
        reply.complete(VoiceCodingReply.Final("The actual final coding reply"))
        runCurrent()
        assertEquals("completed", h.output()["status"]!!.jsonPrimitive.content)
        assertEquals("The actual final coding reply", h.output()["text"]!!.jsonPrimitive.content)
        assertEquals(h.owner.call, h.sent.single().first)
        assertEquals(VoiceDelegationPhase.DELIVERED, h.state().phase)
        assertTrue(h.bridge.dispatch(h.owner, h.tool()) is VoiceDelegationDispatch.Duplicate)
        assertEquals(1, h.sent.size)
        h.close()
    }

    @Test fun diagnosticSnapshotCountsOnlyExactBindingAndRetainsNoRequestContent() = runTest {
        val h = Harness(this)
        h.bridge.dispatch(h.owner, h.tool(text = "PRIVATE_TRANSCRIPT"))
        runCurrent()
        val before = h.bridge.diagnostics(h.owner)
        assertEquals(1, before.requests)
        assertEquals(1, before.attempted)
        assertEquals(1, before.admitted)
        assertEquals(0, before.uncertain)
        assertEquals(mapOf(VoiceDelegationPhase.WAITING to 1), before.phases)
        assertFalse(before.fields().contains("PRIVATE_TRANSCRIPT"))
        assertFalse(before.fields().contains("ses_selected"))
        assertFalse(before.fields().contains("msg_test"))
        h.close(); runCurrent()
        val next = h.bridge.bind(VoiceCallIdentity("other-private-call", 2), target("ses_other"), VoiceEngine.REALTIME)
        assertEquals(0, h.bridge.diagnostics(next).requests)
        assertEquals(mapOf(VoiceDelegationPhase.CANCELLED to 1), h.bridge.diagnostics(h.owner).phases)
        h.bridge.invalidate(next)
    }

    @Test fun cancelledAdmissionDiagnosticsAreImmediatelyUncertainUntilValidLateAck() = runTest {
        val h = Harness(this)
        val ack = CompletableDeferred<Unit>()
        h.repository.beforeAdmit = { withContext(NonCancellable) { ack.await() } }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals(VoiceDelegationPhase.ADMITTING, h.state().phase)
        assertFalse(h.state().admissionUncertain)
        assertEquals(0, h.bridge.diagnostics(h.owner).uncertain)

        h.close()
        // No scheduler advancement: invalidate has published CANCELLED, but the suspended
        // worker has not processed cancellation or latched its admissionUncertain flag.
        assertEquals(VoiceDelegationPhase.CANCELLED, h.state().phase)
        assertFalse(h.state().admissionUncertain)
        val cancelled = h.bridge.diagnostics(h.owner)
        assertEquals(1, cancelled.attempted)
        assertEquals(0, cancelled.admitted)
        assertEquals(1, cancelled.uncertain)
        runCurrent() // A cancellation-resistant admission can prolong this interval.
        assertEquals(1, h.bridge.diagnostics(h.owner).uncertain)
        val next = h.bridge.bind(VoiceCallIdentity("next-call", 2), h.target, VoiceEngine.REALTIME)
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.bridge.dispatch(next, h.tool("no-retry")) as VoiceDelegationDispatch.Rejected).reason)

        ack.complete(Unit); runCurrent()
        val acknowledged = h.bridge.diagnostics(h.owner)
        assertEquals(1, acknowledged.attempted)
        assertEquals(1, acknowledged.admitted)
        assertEquals(0, acknowledged.uncertain)
        assertEquals(VoiceDelegationPhase.CANCELLED, h.state().phase)
        assertFalse(h.state().admissionUncertain)
        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.repository.admitted.size)
        h.bridge.invalidate(next)
    }

    @Test fun targetAndCodingSourceStayCapturedIndependentlyOfMediaOrNavigation() = runTest {
        val h = Harness(this)
        h.repository.onReply = { VoiceCodingReply.Final("done") }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        val actual = h.repository.admitted.single().first
        assertSame(h.target, actual)
        assertEquals("/selected/project", actual.directory)
        assertEquals("ses_selected", actual.sessionId)
        assertEquals("provider/source-account", actual.identity.model!!["providerID"]!!.jsonPrimitive.content)
        assertFalse(actual.toString().contains("CODING_SECRET"))
        h.close()
        val next = h.bridge.bind(VoiceCallIdentity("different-media-call", 2), target("ses_other"), VoiceEngine.REALTIME)
        assertEquals(VoiceDelegationFailure.Reason.STALE_SCOPE,
            (h.bridge.dispatch(h.owner, h.tool("late")) as VoiceDelegationDispatch.Rejected).reason)
        h.bridge.invalidate(next)
    }

    @Test fun boundedQueueSerializesTargetWorkAndEndRemovesUnadmittedRequests() = runTest {
        val h = Harness(this, maxQueued = 1)
        h.bridge.dispatch(h.owner, h.tool("first"))
        runCurrent()
        assertTrue(h.bridge.dispatch(h.owner, h.tool("second")) is VoiceDelegationDispatch.Accepted)
        assertEquals(VoiceDelegationFailure.Reason.CAPACITY,
            (h.bridge.dispatch(h.owner, h.tool("third")) as VoiceDelegationDispatch.Rejected).reason)
        assertEquals(1, h.repository.admitted.size)
        h.close()
        runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.bridge.state.value.requests.all { it.phase == VoiceDelegationPhase.CANCELLED })
        assertTrue(h.sent.isEmpty())
    }

    @Test fun replayMismatchAndLedgerCapacityNeverResubmitCompletedWork() = runTest {
        val h = Harness(this, maxRequests = 1)
        h.repository.onReply = { VoiceCodingReply.Final("done") }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals(VoiceDelegationFailure.Reason.DUPLICATE_MISMATCH,
            (h.bridge.dispatch(h.owner, h.tool(text = "do something else")) as VoiceDelegationDispatch.Rejected).reason)
        assertEquals(VoiceDelegationFailure.Reason.CAPACITY,
            (h.bridge.dispatch(h.owner, h.tool("another-call")) as VoiceDelegationDispatch.Rejected).reason)
        assertEquals(1, h.repository.admitted.size)
        h.close()
    }

    @Test fun queuedCallsRunInFifoOrderOnlyAfterTheEarlierCodingReplySettles() = runTest {
        val h = Harness(this)
        val first = CompletableDeferred<VoiceCodingReply>()
        h.repository.onReply = {
            if (h.repository.admitted.size == 1) first.await() else VoiceCodingReply.Final("second answer")
        }
        h.bridge.dispatch(h.owner, h.tool("first", "first request"))
        h.bridge.dispatch(h.owner, h.tool("second", "second request"))
        runCurrent()
        assertEquals(listOf("first request"), h.repository.admitted.map { it.third })
        assertTrue(h.sent.isEmpty())
        first.complete(VoiceCodingReply.Final("first answer"))
        runCurrent()
        assertEquals(listOf("first request", "second request"), h.repository.admitted.map { it.third })
        assertEquals(listOf("first", "second"), h.sent.map {
            it.second.first()["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content
        })
        assertTrue(h.bridge.state.value.requests.all { it.admitted && it.phase == VoiceDelegationPhase.DELIVERED })
        h.close()
    }

    @Test fun followupIsAdmittedWhileEarlierWorkIsStillRunningWithoutIdleOrAckCompletion() = runTest {
        val h = Harness(this, maxAwaiting = 2)
        h.repository.idleOnlyFailure = VoiceDelegationFailure.Reason.TARGET_BUSY
        val replies = mutableMapOf<String, VoiceCodingReply>()
        h.repository.onReplyForPrompt = { replies[it] ?: VoiceCodingReply.Waiting }
        val first = h.bridge.dispatch(h.owner, h.tool("first")) as VoiceDelegationDispatch.Accepted
        runCurrent()
        val second = h.bridge.dispatch(h.owner, h.tool("followup", "Use the existing work; do not restart")) as VoiceDelegationDispatch.Accepted
        runCurrent()
        assertEquals(listOf(first.promptId, second.promptId), h.repository.admitted.map { it.second })
        assertTrue(h.sent.isEmpty()) // Neither admission is a coding result.
        assertTrue(h.repository.preflightModes.none { it })
        assertTrue(h.bridge.dispatch(h.owner, h.tool("followup", "Use the existing work; do not restart")) is VoiceDelegationDispatch.Duplicate)
        replies[second.promptId] = VoiceCodingReply.Final("The steered result")
        advanceTimeBy(11); runCurrent()
        assertEquals("followup", h.sent.single().second.first()["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
        assertEquals("The steered result", h.output()["text"]!!.jsonPrimitive.content)
        assertEquals(VoiceDelegationPhase.WAITING, h.bridge.state.value.requests.first().phase)
        h.close(); runCurrent()
        assertEquals(2, h.repository.admitted.size)
    }

    @Test fun concurrentAwaitingIsBoundedAndEndCancelsEveryObserverWithoutMoreAdmission() = runTest {
        val h = Harness(this, maxQueued = 1, maxAwaiting = 2)
        h.bridge.dispatch(h.owner, h.tool("one")); runCurrent()
        h.bridge.dispatch(h.owner, h.tool("two")); runCurrent()
        h.bridge.dispatch(h.owner, h.tool("queued")); runCurrent()
        assertEquals(2, h.repository.admitted.size)
        assertEquals(VoiceDelegationFailure.Reason.CAPACITY,
            (h.bridge.dispatch(h.owner, h.tool("overflow")) as VoiceDelegationDispatch.Rejected).reason)
        h.close(); runCurrent()
        val reads = h.repository.replyReads
        advanceTimeBy(101); runCurrent()
        assertEquals(reads, h.repository.replyReads)
        assertEquals(2, h.repository.admitted.size)
        assertTrue(h.bridge.state.value.requests.all { it.phase == VoiceDelegationPhase.CANCELLED })
        assertTrue(h.sent.isEmpty())
    }

    @Test fun ambiguousSteerResultQuarantinesQueuedAndReboundRequestsEvenIfDeliveryFails() = runTest {
        val h = Harness(this)
        h.enqueueSucceeds = false
        h.repository.onReply = { throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY) }
        h.bridge.dispatch(h.owner, h.tool("ambiguous"))
        h.bridge.dispatch(h.owner, h.tool("queued"))
        runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.bridge.state.value.requests.first().replyUncertain)
        h.close()
        val next = h.bridge.bind(VoiceCallIdentity("replacement", 2), h.target, VoiceEngine.REALTIME)
        assertEquals(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY,
            (h.bridge.dispatch(next, h.tool("new")) as VoiceDelegationDispatch.Rejected).reason)
        h.bridge.invalidate(next)
    }

    @Test fun ambiguityLatchedDuringFollowupPreflightIsRecheckedBeforeAdmission() = runTest {
        quarantineDuringHeldPreflight(cancelFollowup = false)
    }

    @Test fun cancellingHeldFollowupAfterQuarantineNeverAdmitsOrDuplicatesTerminalOutput() = runTest {
        quarantineDuringHeldPreflight(cancelFollowup = true)
    }

    private suspend fun TestScope.quarantineDuringHeldPreflight(cancelFollowup: Boolean) {
        val h = Harness(this, maxAwaiting = 2)
        val first = h.bridge.dispatch(h.owner, h.tool("A")) as VoiceDelegationDispatch.Accepted
        runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING, h.state().phase)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var held = false
        h.repository.onPreflight = {
            if (!held) {
                held = true
                entered.complete(Unit)
                release.await()
            }
        }
        h.bridge.dispatch(h.owner, h.tool("B"))
        runCurrent()
        assertTrue(entered.isCompleted)
        assertEquals(VoiceDelegationPhase.PREFLIGHT, h.state().phase)
        assertFalse(h.state().admissionAttempted)

        // A's next observation fails while B is suspended AFTER its initial quarantine check.
        h.repository.onReply = { throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY) }
        advanceTimeBy(11); runCurrent()
        assertTrue(h.bridge.state.value.requests.first().replyUncertain)
        assertEquals(VoiceDelegationPhase.PREFLIGHT, h.state().phase)
        assertEquals(1, h.sent.size)
        if (cancelFollowup) h.close()
        release.complete(Unit); runCurrent()

        assertEquals(listOf(first.promptId), h.repository.admitted.map { it.second }) // Only A POST.
        assertFalse(h.state().admissionAttempted)
        assertFalse(h.state().admitted)
        assertFalse(h.state().admissionUncertain)
        if (cancelFollowup) {
            assertEquals(VoiceDelegationPhase.CANCELLED, h.state().phase)
            assertNull(h.state().outcome)
        } else {
            assertEquals(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY,
                (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
            assertEquals("ambiguous_reply", h.output()["reason"]!!.jsonPrimitive.content)
        }
        val terminalCalls = h.sent.map { it.second.first()["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content }
        assertEquals(if (cancelFollowup) listOf("A") else listOf("A", "B"), terminalCalls)
        h.close()
        advanceTimeBy(2001); runCurrent()
        assertEquals(terminalCalls, h.sent.map { it.second.first()["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content })
        assertEquals(1, h.repository.admitted.size)
    }

    @Test fun oneSteeredResultCannotHideAnotherObserversNonterminalInput() = runTest {
        val h = Harness(this, maxAwaiting = 2)
        val first = h.bridge.dispatch(h.owner, h.tool("first")) as VoiceDelegationDispatch.Accepted
        h.bridge.dispatch(h.owner, h.tool("second"))
        runCurrent()
        assertEquals(2, h.repository.admitted.size)
        h.repository.afterAdmitRequests = VoicePendingRequests(permissions =
            listOf(PermissionRequest("perm_active", "ses_selected", "shell")))
        advanceTimeBy(11); runCurrent()
        assertTrue(h.bridge.state.value.requests.all { it.phase == VoiceDelegationPhase.WAITING_FOR_INPUT })
        h.repository.onReplyForPrompt = {
            if (it == first.promptId) VoiceCodingReply.Final("First settled reply") else VoiceCodingReply.Waiting
        }
        advanceTimeBy(11); runCurrent()
        assertEquals(1, h.sent.size)
        assertEquals("second", h.inputEvents.last().toolCallId)
        assertEquals("perm_active", h.inputEvents.last().requests.permissions.single().id)
        assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.state().phase)
        h.close(); runCurrent()
    }

    @Test fun expiredQueuedCallAndEndBeforeLazyExecutionNeverAdmitWork() = runTest {
        val h = Harness(this)
        h.bridge.dispatch(h.owner, h.tool("first"))
        h.bridge.dispatch(h.owner, h.tool("expired"))
        runCurrent()
        advanceTimeBy(1001); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertFalse(h.state().admissionAttempted)
        assertEquals(VoiceDelegationFailure.Reason.TIMEOUT, (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        h.close()

        val stopped = Harness(this)
        stopped.bridge.dispatch(stopped.owner, stopped.tool())
        stopped.close()
        runCurrent()
        assertTrue(stopped.repository.admitted.isEmpty())
        assertEquals(VoiceDelegationPhase.CANCELLED, stopped.state().phase)
        assertTrue(stopped.sent.isEmpty())
    }

    @Test fun pendingRequestsBeforeAdmissionWinOverBusyAndNeverImplicitlyApprove() = runTest {
        val h = Harness(this)
        h.repository.idleOnlyFailure = VoiceDelegationFailure.Reason.TARGET_BUSY
        val permission = PermissionRequest("perm_1", "ses_selected", "shell", listOf("rm"))
        val question = QuestionRequest("form_1", "ses_selected", emptyList(), requiresWebUi = true)
        h.repository.requests = VoicePendingRequests(listOf(permission), listOf(question))
        h.bridge.dispatch(h.owner, h.tool(text = "yes always approve"))
        runCurrent()
        assertTrue(h.repository.admitted.isEmpty())
        val requests = (h.state().outcome as VoiceDelegationOutcome.NeedsInput).requests
        assertSame(permission, requests.permissions.single())
        assertSame(question, requests.questions.single())
        assertEquals("needs_input", h.output()["status"]!!.jsonPrimitive.content)
        assertEquals("perm_1", h.output()["permission_ids"]!!.jsonArray.single().jsonPrimitive.content)
        h.close()
    }

    @Test fun requestRaisedDuringCodingIsNonterminalAndRepeatedSnapshotsDoNotSpam() = runTest {
        val h = Harness(this)
        h.repository.afterAdmitRequests = VoicePendingRequests(questions =
            listOf(QuestionRequest("form_2", "ses_selected", emptyList())))
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.state().admitted)
        assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.state().phase)
        assertEquals("form_2", h.state().pendingInput!!.questions.single().id)
        assertEquals(h.owner.call, h.inputEvents.single().call)
        assertEquals(h.state().promptId, h.inputEvents.single().promptId)
        assertNull(h.state().outcome)
        assertTrue(h.sent.isEmpty())
        advanceTimeBy(101); runCurrent()
        assertEquals(1, h.inputEvents.size)
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.repository.replyReads > 1)
        h.close()
        runCurrent()
        assertTrue(h.sent.isEmpty())
    }

    @Test fun permissionAnsweredLaterDeliversTheOriginalCodingReplyOnce() = runTest {
        answeredInputDeliversFinal(VoicePendingRequests(permissions =
            listOf(PermissionRequest("perm_later", "ses_selected", "shell"))))
    }

    @Test fun questionAnsweredLaterDeliversTheOriginalCodingReplyOnce() = runTest {
        answeredInputDeliversFinal(VoicePendingRequests(questions =
            listOf(QuestionRequest("form_later", "ses_selected", emptyList()))))
    }

    private suspend fun TestScope.answeredInputDeliversFinal(requests: VoicePendingRequests) {
        val h = Harness(this)
        h.repository.afterAdmitRequests = requests
        h.repository.onReply = {
            if (h.repository.afterAdmitRequests!!.isEmpty) VoiceCodingReply.Final("Original settled answer")
            else VoiceCodingReply.Waiting
        }
        val accepted = h.bridge.dispatch(h.owner, h.tool()) as VoiceDelegationDispatch.Accepted
        runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.state().phase)
        assertTrue(h.sent.isEmpty())
        assertEquals(accepted.promptId, h.inputEvents.single().promptId)
        assertTrue(h.bridge.dispatch(h.owner, h.tool()) is VoiceDelegationDispatch.Duplicate)
        // Simulates answering through the existing controls, not a voice approval API.
        h.repository.afterAdmitRequests = VoicePendingRequests()
        advanceTimeBy(11); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals(1, h.sent.size)
        assertEquals("completed", h.output()["status"]!!.jsonPrimitive.content)
        assertEquals("Original settled answer", h.output()["text"]!!.jsonPrimitive.content)
        assertNull(h.state().pendingInput)
        assertTrue(h.bridge.dispatch(h.owner, h.tool()) is VoiceDelegationDispatch.Duplicate)
        advanceTimeBy(100); runCurrent()
        assertEquals(1, h.sent.size)
        h.close()
    }

    @Test fun settledOwnFinalWinsOverUnrelatedLaterSessionPendingRequest() = runTest {
        val h = Harness(this)
        h.repository.afterAdmitRequests = VoicePendingRequests(questions =
            listOf(QuestionRequest("form_later_turn", "ses_selected", emptyList())))
        h.repository.onReply = { VoiceCodingReply.Final("Our settled answer") }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals("Our settled answer", h.output()["text"]!!.jsonPrimitive.content)
        assertTrue(h.inputEvents.isEmpty())
        assertEquals(1, h.sent.size)
        assertEquals(1, h.repository.admitted.size)
        h.close()
    }

    @Test fun cancellationWhileAwaitingInputDropsObservationWithoutFinalOrReadmission() = runTest {
        val h = Harness(this)
        h.repository.afterAdmitRequests = VoicePendingRequests(permissions =
            listOf(PermissionRequest("perm_waiting", "ses_selected", "shell")))
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.state().phase)
        h.close()
        runCurrent()
        val reads = h.repository.replyReads
        h.repository.afterAdmitRequests = VoicePendingRequests()
        h.repository.onReply = { VoiceCodingReply.Final("late answer") }
        advanceTimeBy(1001); runCurrent()
        assertEquals(reads, h.repository.replyReads)
        assertEquals(VoiceDelegationPhase.CANCELLED, h.state().phase)
        assertNull(h.state().pendingInput)
        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.repository.admitted.size)
        assertEquals(1, h.inputEvents.size)
    }

    @Test fun admissionDeadlineDoesNotTerminateAnAcceptedTaskAwaitingInput() = runTest {
        val h = Harness(this)
        h.repository.afterAdmitRequests = VoicePendingRequests(questions =
            listOf(QuestionRequest("form_waiting", "ses_selected", emptyList())))
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.state().phase)
        advanceTimeBy(5000); runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.state().phase)
        assertEquals("form_waiting", h.state().pendingInput!!.questions.single().id)
        assertEquals(1, h.inputEvents.size)
        assertTrue(h.sent.isEmpty())
        h.repository.afterAdmitRequests = VoicePendingRequests()
        h.repository.onReply = { VoiceCodingReply.Final("late answer") }
        advanceTimeBy(11); runCurrent()
        assertEquals(1, h.sent.size)
        assertEquals("completed", h.output()["status"]!!.jsonPrimitive.content)
        assertEquals("late answer", h.output()["text"]!!.jsonPrimitive.content)
        assertNull(h.state().pendingInput)
        assertEquals(1, h.repository.admitted.size)
        h.close()
    }

    @Test fun admissionDeadlineDoesNotTerminateAcceptedWorkOrAllowDuplicatePrompt() = runTest {
        val h = Harness(this)
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        advanceTimeBy(1500); runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING, h.state().phase)
        assertTrue(h.state().admitted)
        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.bridge.dispatch(h.owner, h.tool()) is VoiceDelegationDispatch.Duplicate)
        h.repository.onReply = { VoiceCodingReply.Final("finished after the admission deadline") }
        advanceTimeBy(11); runCurrent()
        assertEquals("completed", h.output()["status"]!!.jsonPrimitive.content)
        assertEquals(1, h.sent.size)
        assertEquals(1, h.repository.admitted.size)
        h.close()
    }

    @Test fun longNetworkReadOutageRecoversOnlyTheOwnedPromptWithoutReadmission() = runTest {
        val h = Harness(this)
        h.repository.onReply = {
            if (testScheduler.currentTime < 5000)
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NETWORK)
            VoiceCodingReply.Final("recovered owned result")
        }
        val accepted = h.bridge.dispatch(h.owner, h.tool()) as VoiceDelegationDispatch.Accepted
        runCurrent()
        advanceTimeBy(4000); runCurrent()
        assertEquals(VoiceDelegationPhase.WAITING, h.state().phase)
        assertTrue(h.sent.isEmpty())
        advanceTimeBy(4000); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals(setOf(accepted.promptId), h.repository.replyPromptIds.toSet())
        assertEquals("recovered owned result", h.output()["text"]!!.jsonPrimitive.content)
        assertEquals(1, h.sent.size)
        h.close()
    }

    @Test fun hungObservationReadTimesOutThenRecoversWithoutResendingThePrompt() = runTest {
        val h = Harness(this)
        h.repository.onReply = {
            if (h.repository.replyReads == 1) awaitCancellation()
            VoiceCodingReply.Final("result after read timeout")
        }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        advanceTimeBy(29_000); runCurrent()
        assertTrue(h.sent.isEmpty())
        assertEquals(VoiceDelegationPhase.WAITING, h.state().phase)
        advanceTimeBy(2000); runCurrent()
        assertEquals(2, h.repository.replyReads)
        assertEquals(1, h.repository.admitted.size)
        assertEquals("completed", h.output()["status"]!!.jsonPrimitive.content)
        assertEquals(1, h.sent.size)
        h.close()
    }

    @Test fun fatalReadFailuresAfterAdmissionAreNotRetriedOrReportedAsCompletion() = runTest {
        for (reason in listOf(VoiceDelegationFailure.Reason.AUTH, VoiceDelegationFailure.Reason.TARGET_CHANGED,
            VoiceDelegationFailure.Reason.PROTOCOL, VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY)) {
            val h = Harness(this)
            h.repository.onReply = { throw VoiceDelegationFailure(reason) }
            h.bridge.dispatch(h.owner, h.tool())
            runCurrent()
            assertEquals(1, h.repository.admitted.size)
            assertEquals(1, h.repository.replyReads)
            assertEquals("failed", h.output()["status"]!!.jsonPrimitive.content)
            assertEquals(reason, (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
            assertNull(h.state().observedResult)
            advanceTimeBy(5000); runCurrent()
            assertEquals(1, h.repository.replyReads)
            h.close()
        }
    }

    @Test fun endDuringReadBackoffStopsObservationAndNeverReplaysAdmission() = runTest {
        val h = Harness(this)
        h.repository.onReply = { throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NETWORK) }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        advanceTimeBy(1000); runCurrent()
        h.close(); runCurrent()
        val reads = h.repository.replyReads
        advanceTimeBy(10_000); runCurrent()
        assertEquals(reads, h.repository.replyReads)
        assertEquals(1, h.repository.admitted.size)
        assertEquals(VoiceDelegationPhase.CANCELLED, h.state().phase)
        assertTrue(h.sent.isEmpty())
    }

    @Test fun exactAckReturnedAfterAdmissionDeadlineStillAllowsSafeObservation() = runTest {
        val h = Harness(this)
        h.repository.beforeAdmit = { withContext(NonCancellable) { delay(1001) } }
        h.repository.onReply = { VoiceCodingReply.Final("confirmed late ACK result") }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        advanceTimeBy(1002); runCurrent()
        assertTrue(h.state().admitted)
        assertEquals(1, h.repository.admitted.size)
        assertEquals("completed", h.output()["status"]!!.jsonPrimitive.content)
        assertEquals(1, h.sent.size)
        assertTrue(h.bridge.dispatch(h.owner, h.tool()) is VoiceDelegationDispatch.Duplicate)
        h.close()
    }

    @Test fun explicitAdmissionTimeoutRemainsUncertainAndNeverRetriesThePost() = runTest {
        val h = Harness(this)
        h.repository.admitFailure = VoiceDelegationFailure.Reason.TIMEOUT
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertTrue(h.state().admissionUncertain)
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        advanceTimeBy(5000); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals(0, h.repository.replyReads)
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.bridge.dispatch(h.owner, h.tool("new")) as VoiceDelegationDispatch.Rejected).reason)
        h.close()
    }

    @Test fun uncertainAdmissionIsQuarantinedAcrossVoiceRebindAndNeverRetried() = runTest {
        val h = Harness(this)
        h.repository.admitFailure = VoiceDelegationFailure.Reason.NETWORK
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        assertTrue(h.bridge.dispatch(h.owner, h.tool()) is VoiceDelegationDispatch.Duplicate)
        h.close()
        val next = h.bridge.bind(VoiceCallIdentity("new-phone-call", 2), h.target, VoiceEngine.REALTIME)
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.bridge.dispatch(next, h.tool("new-tool")) as VoiceDelegationDispatch.Rejected).reason)
        assertEquals(1, h.repository.admitted.size)
        h.bridge.invalidate(next)
    }

    @Test fun failedVoiceEnqueueCannotEraseUncertainAdmissionQuarantine() = runTest {
        val h = Harness(this)
        h.enqueueSucceeds = false
        h.repository.admitFailure = VoiceDelegationFailure.Reason.NETWORK
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertTrue(h.state().admissionUncertain)
        assertEquals(VoiceDelegationFailure.Reason.DELIVERY, (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.bridge.dispatch(h.owner, h.tool("new")) as VoiceDelegationDispatch.Rejected).reason)
        assertEquals(1, h.repository.admitted.size)
        h.close()
    }

    @Test fun finalLiveCodingResultsUseOnlyClientAppendAndNeverResponsesFallback() = runTest {
        for (dialect in listOf(VoiceDelegationDialect.LIVE_RESPONSES_FUNCTION, VoiceDelegationDialect.LIVE_CLIENT_APPEND)) {
            val h = Harness(this)
            h.close()
            val live = h.bridge.bind(VoiceCallIdentity("live", 2), h.target, VoiceEngine.LIVE)
            h.repository.onReply = { VoiceCodingReply.Final("Final agent result") }
            val dispatched = h.bridge.dispatch(live,
                VoiceDelegationToolCall("live-tool", "delegate", """{"text":"inspect"}""", dialect, "delegation-1"))
            runCurrent()
            if (dialect == VoiceDelegationDialect.LIVE_RESPONSES_FUNCTION) {
                assertEquals(VoiceDelegationFailure.Reason.UNSUPPORTED, (dispatched as VoiceDelegationDispatch.Rejected).reason)
                assertTrue(h.repository.admitted.isEmpty()); assertTrue(h.sent.isEmpty())
                h.bridge.invalidate(live)
                continue
            }
            assertEquals("ses_selected", h.repository.admitted.single().first.sessionId)
            val events = h.sent.single().second
            assertEquals("session.commentary.append", events.single()["type"]!!.jsonPrimitive.content)
            assertEquals(live.call, h.sent.single().first)
            h.bridge.invalidate(live)
        }
    }

    @Test fun lateAdmissionAckAfterEndIsRecordedButCannotDeliverIntoTheNewCall() = runTest {
        val h = Harness(this)
        val ack = CompletableDeferred<Unit>()
        h.repository.beforeAdmit = { withContext(NonCancellable) { ack.await() } }
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        h.close()
        val next = h.bridge.bind(VoiceCallIdentity("new-call", 2), target("ses_other"), VoiceEngine.REALTIME)
        ack.complete(Unit); runCurrent()
        assertTrue(h.state().admitted)
        assertEquals(VoiceDelegationPhase.CANCELLED, h.state().phase)
        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.repository.admitted.size)
        h.bridge.invalidate(next)
    }

    @Test fun staleServerEpochOrSessionMoveCannotDeliverACompletedCodingReply() = runTest {
        for (staleConnection in listOf(true, false)) {
            val h = Harness(this)
            val reply = CompletableDeferred<VoiceCodingReply>()
            h.repository.onReply = { reply.await() }
            h.bridge.dispatch(h.owner, h.tool())
            runCurrent()
            if (staleConnection) h.repository.current = false
            else h.repository.preflightFailure = VoiceDelegationFailure.Reason.TARGET_CHANGED
            reply.complete(VoiceCodingReply.Final("must not be spoken"))
            runCurrent()
            if (staleConnection) {
                assertTrue(h.sent.isEmpty())
                assertEquals(VoiceDelegationPhase.CANCELLED, h.state().phase)
            } else {
                assertEquals("failed", h.output()["status"]!!.jsonPrimitive.content)
                assertFalse(h.sent.toString().contains("must not be spoken"))
            }
            h.close()
        }
    }

    @Test fun deletedWrongOrMismatchedTargetFailsWithoutFallbackAndWrongAckIsUncertain() = runTest {
        for (reason in listOf(VoiceDelegationFailure.Reason.TARGET_DELETED, VoiceDelegationFailure.Reason.TARGET_CHANGED)) {
            val h = Harness(this)
            h.repository.preflightFailure = reason
            h.bridge.dispatch(h.owner, h.tool())
            runCurrent()
            assertTrue(h.repository.admitted.isEmpty())
            assertEquals(reason, (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
            h.close()
        }
        val h = Harness(this)
        h.repository.ackSession = "ses_wrong"
        h.bridge.dispatch(h.owner, h.tool())
        runCurrent()
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        assertEquals(0, h.repository.replyReads)
        h.close()
    }

    @Test fun transientReadsRetryButDeliveryFailureAndPromptMutationDoNot() = runTest {
        val h = Harness(this)
        h.repository.readsToFail = 2
        h.repository.onReply = { VoiceCodingReply.Final("done") }
        h.enqueueSucceeds = false
        h.bridge.dispatch(h.owner, h.tool())
        advanceTimeBy(451); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals(1, h.sent.size)
        assertEquals(VoiceDelegationPhase.FAILED, h.state().phase)
        assertEquals(VoiceDelegationFailure.Reason.DELIVERY, (h.state().outcome as VoiceDelegationOutcome.Failed).reason)
        assertEquals("done", h.state().observedResult!!.text)
        assertFalse(h.state().toString().contains("done"))
        assertTrue(h.bridge.dispatch(h.owner, h.tool()) is VoiceDelegationDispatch.Duplicate)
        assertEquals(1, h.sent.size)
        h.close()
    }

    @Test fun screenshotAttachmentIsCopiedAndParticipatesInDuplicateIdentity() = runTest {
        val h = Harness(this)
        val png = PromptPart(type = "file", mime = "image/png", filename = "app.png",
            url = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB")
        val original = mutableListOf(png)
        fun tool(parts: List<PromptPart>) = VoiceDelegationToolCall("screen", "delegate",
            """{"text":"inspect the app screenshot"}""", VoiceDelegationDialect.REALTIME_FUNCTION, attachments = parts)
        val captured = tool(original)
        original.clear()
        h.bridge.dispatch(h.owner, captured)
        runCurrent()
        assertEquals(listOf(listOf(png)), h.repository.attachmentBatches)
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.bridge.dispatch(h.owner, tool(listOf(png))) is VoiceDelegationDispatch.Duplicate)
        assertEquals(VoiceDelegationFailure.Reason.DUPLICATE_MISMATCH,
            (h.bridge.dispatch(h.owner, tool(listOf(png.copy(filename = "other.png"))))
                as VoiceDelegationDispatch.Rejected).reason)
        assertEquals(1, h.repository.admitted.size)
        assertFalse(captured.toString().contains(png.url!!))
        h.close()
    }

    @Test fun arbitraryFilesUrlsAndOversizedAttachmentsCannotReachAdmission() = runTest {
        val h = Harness(this)
        val png = PromptPart(type = "file", mime = "image/png", filename = "app.png",
            url = "data:image/png;base64,iVBORw0KGgo=")
        for (parts in listOf(
            listOf(png.copy(url = "file:///private/key")),
            listOf(png.copy(url = "https://other.example/image.png")),
            listOf(png.copy(mime = "text/plain")),
            listOf(png.copy(filename = "../app.png")),
            listOf(png.copy(path = "/private/key")),
            listOf(png, png),
            listOf(png.copy(url = "data:image/png;base64," + "A".repeat(4 * 1024 * 1024))),
        )) {
            val tool = VoiceDelegationToolCall("screen", "delegate", """{"text":"inspect"}""",
                VoiceDelegationDialect.REALTIME_FUNCTION, attachments = parts)
            assertEquals(VoiceDelegationFailure.Reason.INVALID_ARGUMENTS,
                (h.bridge.dispatch(h.owner, tool) as VoiceDelegationDispatch.Rejected).reason)
        }
        runCurrent()
        assertTrue(h.repository.admitted.isEmpty())
        assertTrue(h.repository.attachmentBatches.isEmpty())
        h.close()
    }

    @Test fun uncertainScreenshotAdmissionNeverRetriesOrFallsBackToTextOnly() = runTest {
        val h = Harness(this)
        h.repository.admitFailure = VoiceDelegationFailure.Reason.NETWORK
        val png = PromptPart(type = "file", mime = "image/png", filename = "app.png",
            url = "data:image/png;base64,iVBORw0KGgo=")
        val tool = VoiceDelegationToolCall("screen", "delegate", """{"text":"inspect"}""",
            VoiceDelegationDialect.REALTIME_FUNCTION, attachments = listOf(png))
        h.bridge.dispatch(h.owner, tool)
        runCurrent()
        advanceTimeBy(2000); runCurrent()
        assertTrue(h.state().admissionUncertain)
        assertEquals(1, h.repository.admitted.size)
        assertEquals(listOf(listOf(png)), h.repository.attachmentBatches)
        assertTrue(h.bridge.dispatch(h.owner, tool) is VoiceDelegationDispatch.Duplicate)
        assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION,
            (h.bridge.dispatch(h.owner, h.tool("text-fallback")) as VoiceDelegationDispatch.Rejected).reason)
        assertEquals(1, h.repository.admitted.size)
        h.close()
    }

    @Test fun unsupportedEngineAndPermissionToolNeverEnableExecution() = runTest {
        val h = Harness(this)
        val permission = VoiceDelegationToolCall("approval", "reply_permission", """{"text":"always"}""",
            VoiceDelegationDialect.REALTIME_FUNCTION)
        assertEquals(VoiceDelegationFailure.Reason.INVALID_TOOL,
            (h.bridge.dispatch(h.owner, permission) as VoiceDelegationDispatch.Rejected).reason)
        h.close()
        try { h.bridge.bind(VoiceCallIdentity("unsupported", 2), h.target, VoiceEngine.GEMINI); fail() }
        catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.UNSUPPORTED, e.reason) }
        assertTrue(h.repository.admitted.isEmpty())
    }

    companion object {
        private fun target(sessionId: String = "ses_selected") = VoiceCodingTarget(
            "coding-server", ServerConnection("https://coding.example", "Bearer CODING_SECRET"),
            ServerConnectionSnapshot(true, true, 4, 7), sessionId,
            VoiceCodingIdentity("/selected/project", "project_1", 1, "build", buildJsonObject {
                put("id", "selected-model"); put("providerID", "provider/source-account"); put("variant", "high")
            }),
        )
    }
}
