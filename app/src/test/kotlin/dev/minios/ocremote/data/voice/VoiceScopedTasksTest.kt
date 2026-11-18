package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceScopedTasksTest {
    private class Repo : VoiceDelegationRepository {
        var failure: VoiceDelegationFailure.Reason? = null
        val attempted = mutableListOf<Triple<String, String, String>>()
        val completed = mutableSetOf<String>()
        override fun isCurrent(target: VoiceCodingTarget) = true
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = Unit
        override suspend fun pending(target: VoiceCodingTarget) = VoicePendingRequests()
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            attempted += Triple(target.sessionId, promptId, text)
            failure?.let { throw VoiceDelegationFailure(it) }
            return VoicePromptAdmission(target.sessionId, promptId)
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
