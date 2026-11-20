package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceScopedTasksTest {
    private class Repo : VoiceDelegationRepository {
        var failure: VoiceDelegationFailure.Reason? = null
        var afterAdmitPending = VoicePendingRequests()
        val attempted = mutableListOf<Triple<String, String, String>>()
        val deliveries = mutableListOf<String>()
        val attachments = mutableListOf<Pair<String, List<PromptPart>>>()
        val completed = mutableSetOf<String>()
        override fun isCurrent(target: VoiceCodingTarget) = true
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = Unit
        override suspend fun pending(target: VoiceCodingTarget) =
            if (attempted.isEmpty()) VoicePendingRequests() else afterAdmitPending
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            attempted += Triple(target.sessionId, promptId, text)
            failure?.let { throw VoiceDelegationFailure(it) }
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String, delivery: String): VoicePromptAdmission {
            deliveries += delivery
            return admit(target, promptId, text)
        }
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String,
            delivery: String, parts: List<PromptPart>): VoicePromptAdmission {
            attachments += target.sessionId to parts.toList()
            return admit(target, promptId, text, delivery)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String) =
            if (promptId in completed) VoiceCodingReply.Final("done:" + target.sessionId + ":" + promptId)
            else VoiceCodingReply.Waiting
    }
    private fun target(session: String) = VoiceCodingTarget(
        "server1", ServerConnection("https://coding.example", "Bearer secret"),
        ServerConnectionSnapshot(true, true, 4L, 7L), session,
        VoiceCodingIdentity("/project", "project1", 1L, "build", null),
    )

    @Test fun queuedAndSteeredMessagesUseIndependentExplicitDeliveryAndReceipts() = runTest {
        val repo = Repo()
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("delivery-call", 1), repo,
            { _, session -> target(session) }, { true })
        try {
            val queued = Json.parseToJsonElement(tasks.send("server1", "ses_a", "wait please", "queue")).jsonObject
            val steered = Json.parseToJsonElement(tasks.send("server1", "ses_b", "next step", "steer")).jsonObject
            assertEquals("queue", queued.getValue("requested_delivery").jsonPrimitive.content)
            assertEquals("steer", steered.getValue("requested_delivery").jsonPrimitive.content)
            assertTrue(Json.parseToJsonElement(tasks.send("server1", "ses_b", "no", "instant"))
                .jsonObject.getValue("reason").jsonPrimitive.content.contains("invalid_delivery"))
            runCurrent()
            assertEquals(listOf("queue", "steer"), repo.deliveries)
            assertEquals(2, repo.attempted.size)
            assertNotEquals(queued.getValue("prompt_id"), steered.getValue("prompt_id"))
            assertEquals("unknown_task", Json.parseToJsonElement(tasks.waitFor(
                queued.getValue("task_id").jsonPrimitive.content, "server1", "ses_b", 0))
                .jsonObject.getValue("reason").jsonPrimitive.content)
        } finally {
            tasks.close()
        }
    }

    @Test fun screenshotUsesTheNamedSessionExistingLedgerAndBoundedTaskReceipt() = runTest {
        val repo = Repo()
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("screenshot-call", 1), repo,
            { _, session -> target(session) }, { true })
        val image = PromptPart(type = "file", mime = "image/png", filename = "app.png",
            url = "data:image/png;base64,iVBORw0KGgo=")
        try {
            val receiptText = tasks.send("server1", "ses_feedback", "inspect this screen", "queue", listOf(image))
            val receipt = Json.parseToJsonElement(receiptText).jsonObject
            assertEquals("queued", receipt.getValue("status").jsonPrimitive.content)
            assertFalse(receiptText.contains(image.url!!))
            runCurrent()
            assertEquals(listOf("ses_feedback" to listOf(image)), repo.attachments)
            assertEquals(listOf("queue"), repo.deliveries)
            assertEquals(1, repo.attempted.size)
            val prompt = receipt.getValue("prompt_id").jsonPrimitive.content
            repo.completed += prompt
            advanceTimeBy(1000); runCurrent()
            val result = Json.parseToJsonElement(tasks.waitFor(receipt.getValue("task_id").jsonPrimitive.content,
                "server1", "ses_feedback", 0)).jsonObject
            assertEquals("completed", result.getValue("status").jsonPrimitive.content)
            assertEquals(prompt, result.getValue("prompt_id").jsonPrimitive.content)
            assertEquals(1, repo.attempted.size)
        } finally { tasks.close() }
    }

    @Test fun screenshotBudgetIsCallWideAndCompletedResultsDoNotReleaseRetainedPayloads() = runTest {
        val repo = Repo()
        val image = PromptPart(type = "file", mime = "image/png", filename = "app.png",
            url = "data:image/png;base64,iVBORw0KGgo=")
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("bounded-screenshots", 1), repo,
            { _, session -> target(session) }, { true }, maxAttachmentChars = image.url!!.length * 2)
        try {
            val first = Json.parseToJsonElement(tasks.send("server1", "ses_a", "first", "steer", listOf(image))).jsonObject
            runCurrent()
            repo.completed += first.getValue("prompt_id").jsonPrimitive.content
            advanceTimeBy(1000); runCurrent()
            assertEquals("completed", Json.parseToJsonElement(tasks.waitFor(
                first.getValue("task_id").jsonPrimitive.content, "server1", "ses_a", 0)).jsonObject
                .getValue("status").jsonPrimitive.content)
            val second = Json.parseToJsonElement(tasks.send("server1", "ses_b", "second", "steer", listOf(image))).jsonObject
            assertEquals("queued", second.getValue("status").jsonPrimitive.content)
            val rejected = Json.parseToJsonElement(tasks.send("server1", "ses_c", "third", "steer", listOf(image))).jsonObject
            assertEquals("attachment_capacity", rejected.getValue("reason").jsonPrimitive.content)
            val textOnly = Json.parseToJsonElement(tasks.send("server1", "ses_c", "text is still allowed")).jsonObject
            assertEquals("queued", textOnly.getValue("status").jsonPrimitive.content)
            runCurrent()
            assertEquals(listOf("ses_a", "ses_b", "ses_c"), repo.attempted.map { it.first })
            assertEquals(listOf(listOf(image), listOf(image), emptyList<PromptPart>()), repo.attachments.map { it.second })
        } finally { tasks.close() }
    }

    @Test fun invalidScreenshotCannotResolveATargetOrEnqueueWork() = runTest {
        val repo = Repo()
        var resolutions = 0
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("invalid-screenshot", 1), repo,
            { _, session -> resolutions++; target(session) }, { true })
        try {
            val receipt = Json.parseToJsonElement(tasks.send("server1", "ses_feedback", "inspect", "steer",
                listOf(PromptPart("file", url = "file:///private/credentials", mime = "image/png", filename = "app.png")))).jsonObject
            assertEquals("invalid_arguments", receipt.getValue("reason").jsonPrimitive.content)
            assertEquals(0, resolutions)
            assertTrue(repo.attempted.isEmpty())
        } finally { tasks.close() }
    }

    @Test fun differentSessionsRetainTargetsAcrossOutOfOrderReplies() = runTest {
        val repo = Repo()
        val manager = VoiceScopedTasks(this, VoiceCallIdentity("call-one", 1L), repo,
            { _, session -> target(session) }, { true })
        try {
            val b = Json.parseToJsonElement(manager.send("server1", "ses_b", "task B")).jsonObject
            val a = Json.parseToJsonElement(manager.send("server1", "ses_a", "task A")).jsonObject
            assertEquals("queued", b.getValue("status").jsonPrimitive.content)
            assertEquals("queued", a.getValue("status").jsonPrimitive.content)
            runCurrent()
            assertEquals(setOf("ses_a", "ses_b"), repo.attempted.map { it.first }.toSet())
            val aid = a.getValue("task_id").jsonPrimitive.content
            val bid = b.getValue("task_id").jsonPrimitive.content
            val aprompt = a.getValue("prompt_id").jsonPrimitive.content
            val bprompt = b.getValue("prompt_id").jsonPrimitive.content
            repo.completed += bprompt
            advanceTimeBy(1_000)
            runCurrent()
            val doneB = Json.parseToJsonElement(manager.waitFor(bid, "server1", "ses_b", 0)).jsonObject
            assertEquals("completed", doneB.getValue("status").jsonPrimitive.content)
            assertTrue(doneB.getValue("text").jsonPrimitive.content.contains("ses_b"))
            val pendingA = Json.parseToJsonElement(manager.waitFor(aid, "server1", "ses_a", 0)).jsonObject
            assertEquals("running", pendingA.getValue("status").jsonPrimitive.content)
            repo.completed += aprompt
            advanceTimeBy(1_000)
            runCurrent()
            val doneA = Json.parseToJsonElement(manager.waitFor(aid, "server1", "ses_a", 0)).jsonObject
            assertEquals("completed", doneA.getValue("status").jsonPrimitive.content)
            assertTrue(doneA.getValue("text").jsonPrimitive.content.contains("ses_a"))
            val wrong = Json.parseToJsonElement(manager.waitFor(aid, "server1", "ses_b", 0)).jsonObject
            assertEquals("unknown_task", wrong.getValue("reason").jsonPrimitive.content)
        } finally {
            manager.close()
        }
    }

    @Test fun uncertainWriteQuarantinesSameSessionWithoutRetryingButNotOtherTarget() = runTest {
        val repo = Repo().apply { failure = VoiceDelegationFailure.Reason.NETWORK }
        val manager = VoiceScopedTasks(this, VoiceCallIdentity("call-two", 1L), repo,
            { _, session -> target(session) }, { true })
        try {
            val first = Json.parseToJsonElement(manager.send("server1", "ses_a", "original")).jsonObject
            runCurrent()
            assertEquals(1, repo.attempted.size)
            val status = Json.parseToJsonElement(manager.waitFor(first.getValue("task_id").jsonPrimitive.content,
                "server1", "ses_a", 0)).jsonObject
            assertEquals("uncertain", status.getValue("status").jsonPrimitive.content)
            repo.failure = null
            val repeated = Json.parseToJsonElement(manager.send("server1", "ses_a", "retry")).jsonObject
            assertEquals("uncertain_admission", repeated.getValue("reason").jsonPrimitive.content)
            assertEquals(1, repo.attempted.size)
            manager.send("server1", "ses_b", "unrelated")
            runCurrent()
            assertEquals(2, repo.attempted.size)
            assertEquals("ses_b", repo.attempted.last().first)
        } finally {
            manager.close()
        }
    }

    @Test fun backgroundNoticesAreCorrelatedWhenSecondSessionFinishesFirst() = runTest {
        val repo = Repo()
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("notify-call", 1L), repo,
            { _, session -> target(session) }, { true })
        try {
            val a = Json.parseToJsonElement(tasks.send("server1", "ses_a", "check A")).jsonObject
            val b = Json.parseToJsonElement(tasks.send("server1", "ses_b", "check B")).jsonObject
            runCurrent()
            repo.completed += b.getValue("prompt_id").jsonPrimitive.content
            advanceTimeBy(1_000)
            runCurrent()
            val noticeB = tasks.notices.first()
            assertEquals(b.getValue("task_id").jsonPrimitive.content, noticeB.taskId)
            assertEquals("ses_b", noticeB.sessionId)
            assertEquals("completed", noticeB.status)
            assertTrue(noticeB.excerpt.orEmpty().contains("ses_b"))
            repo.completed += a.getValue("prompt_id").jsonPrimitive.content
            advanceTimeBy(1_000)
            runCurrent()
            val noticeA = tasks.notices.first()
            assertEquals(a.getValue("task_id").jsonPrimitive.content, noticeA.taskId)
            assertEquals("ses_a", noticeA.sessionId)
            assertEquals("completed", noticeA.status)
            assertTrue(noticeA.excerpt.orEmpty().contains("ses_a"))
            assertNull(withTimeoutOrNull(1) { tasks.notices.first() })
            assertEquals(2, repo.attempted.size)
        } finally { tasks.close() }
    }

    @Test fun uncertainAdmissionProducesExactlyOneBoundedNoticeAndNeverRetries() = runTest {
        val repo = Repo().apply { failure = VoiceDelegationFailure.Reason.NETWORK }
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("uncertain-call", 1L), repo,
            { _, session -> target(session) }, { true })
        try {
            val task = Json.parseToJsonElement(tasks.send("server1", "ses_a", "change files")).jsonObject
            runCurrent()
            val notice = tasks.notices.first()
            assertEquals(task.getValue("task_id").jsonPrimitive.content, notice.taskId)
            assertEquals("uncertain", notice.status)
            assertNull(notice.excerpt)
            assertEquals(1, repo.attempted.size)
            assertNull(withTimeoutOrNull(1) { tasks.notices.first() })
        } finally { tasks.close() }
    }

    @Test fun permissionRequestAlertsOnceBeforeLaterVerifiedCompletion() = runTest {
        val repo = Repo()
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("pending-call", 1L), repo,
            { _, session -> target(session) }, { true })
        try {
            val task = Json.parseToJsonElement(tasks.send("server1", "ses_permission", "run task")).jsonObject
            runCurrent()
            assertEquals(1, repo.attempted.size)
            repo.afterAdmitPending = VoicePendingRequests(permissions =
                listOf(PermissionRequest("perm1", "ses_permission", "shell")))
            advanceTimeBy(1_000)
            runCurrent()
            val notice = tasks.notices.first()
            assertEquals("needs_input", notice.status)
            assertEquals(task.getValue("task_id").jsonPrimitive.content, notice.taskId)
            assertEquals("ses_permission", notice.sessionId)
            assertNull(notice.excerpt)
            val waiting = Json.parseToJsonElement(tasks.waitFor(notice.taskId,
                "server1", "ses_permission", 0)).jsonObject
            assertEquals("needs_input", waiting.getValue("status").jsonPrimitive.content)
            repo.afterAdmitPending = VoicePendingRequests()
            repo.completed += task.getValue("prompt_id").jsonPrimitive.content
            advanceTimeBy(1_000)
            runCurrent()
            val finished = tasks.notices.first()
            assertEquals("completed", finished.status)
            assertEquals(notice.taskId, finished.taskId)
            assertEquals(1, repo.attempted.size)
            assertNull(withTimeoutOrNull(1) { tasks.notices.first() })
        } finally { tasks.close() }
    }

    @Test fun targetResolutionFailureCannotAdmitPrompt() = runTest {
        val repo = Repo()
        val manager = VoiceScopedTasks(this, VoiceCallIdentity("call-three", 1L), repo,
            { _, _ -> throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED) }, { true })
        try {
            try {
                manager.send("server1", "ses_unknown", "edit")
                fail("No target")
            } catch (failure: VoiceDelegationFailure) {
                assertEquals(VoiceDelegationFailure.Reason.TARGET_CHANGED, failure.reason)
            }
            assertTrue(repo.attempted.isEmpty())
        } finally {
            manager.close()
        }
    }

    @Test fun endCancelsObservationButNeverAbortsCoding() = runTest {
        val repo = Repo()
        var active = true
        val manager = VoiceScopedTasks(this, VoiceCallIdentity("call-four", 1L), repo,
            { _, session -> target(session) }, { active })
        val result = Json.parseToJsonElement(manager.send("server1", "ses_b", "test")).jsonObject
        runCurrent()
        assertEquals(1, repo.attempted.size)
        active = false
        manager.close()
        val status = Json.parseToJsonElement(manager.waitFor(
            result.getValue("task_id").jsonPrimitive.content, "server1", "ses_b", 0)).jsonObject
        assertEquals("call_closed", status.getValue("reason").jsonPrimitive.content)
        assertEquals(1, repo.attempted.size)
    }
}
