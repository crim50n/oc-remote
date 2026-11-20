package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Route selection is mutable; admitted prompt ownership and the uncertainty ledger are not. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceMutableRouteTest {
    private val connection = ServerConnection("https://fixture.invalid", null)
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private fun model(id: String) = buildJsonObject { put("id", id); put("providerID", "provider") }
    private fun target(identity: VoiceCodingIdentity = VoiceCodingIdentity("/repo", "project", 1, "agent-a", model("model-a")),
        server: String = "server", session: String = "ses_original", conn: ServerConnection = connection,
        rev: ServerConnectionSnapshot = revision) = VoiceCodingTarget(server, conn, rev, session, identity)
    private fun parse(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun id(receipt: JsonObject) = receipt.getValue("task_id").jsonPrimitive.content
    private fun prompt(receipt: JsonObject) = receipt.getValue("prompt_id").jsonPrimitive.content

    private class Repo(var live: VoiceCodingTarget) : VoiceDelegationRepository {
        data class Attempt(val target: VoiceCodingTarget, val prompt: String, val text: String)
        val attempts = mutableListOf<Attempt>()
        val observations = mutableListOf<VoiceCodingTarget>()
        val final = mutableMapOf<String, String>()
        var uncertain = false
        var strictMismatch = 0
        override fun isCurrent(target: VoiceCodingTarget) = true
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) {
            if (target.identity != live.identity) {
                strictMismatch++
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
            }
        }
        override suspend fun preflightObservation(target: VoiceCodingTarget) {
            observations += target
            if (target.sessionId != live.sessionId || target.directory != live.directory ||
                target.identity.created != live.identity.created || target.identity.projectId != live.identity.projectId)
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
        }
        override suspend fun pending(target: VoiceCodingTarget) = VoicePendingRequests()
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            attempts += Attempt(target, promptId, text)
            if (uncertain) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NETWORK)
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String) =
            final[promptId]?.let { VoiceCodingReply.Final(it) } ?: VoiceCodingReply.Waiting
    }

    @Test fun newSendUsesFreshModelAndAgentWhileOldPromptKeepsItsOwnObserverInOneTargetSlot() = runTest {
        val a = target()
        val b = target(a.identity.copy(agent = "agent-b", model = model("model-b")))
        val repo = Repo(a)
        var resolutions = 0
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("routes", 1), repo,
            { _, _ -> resolutions++; repo.live }, { true }, maxTargets = 1)
        try {
            val first = parse(tasks.send("server", "ses_original", "first"))
            runCurrent()
            assertEquals(1, repo.attempts.size)
            repo.live = b
            val second = parse(tasks.send("server", "ses_original", "second"))
            assertEquals(JsonPrimitive("queued"), second["status"])
            runCurrent()
            assertEquals(2, resolutions)
            assertEquals(2, repo.attempts.size)
            assertSame(a, repo.attempts[0].target)
            assertSame(b, repo.attempts[1].target)
            assertNotEquals(prompt(first), prompt(second))
            repo.final[prompt(first)] = "Original model task completed"
            advanceTimeBy(800); runCurrent()
            val finishedA = parse(tasks.waitFor(id(first), "server", "ses_original", 0))
            assertEquals(JsonPrimitive("completed"), finishedA["status"])
            assertEquals(JsonPrimitive("Original model task completed"), finishedA["text"])
            assertEquals(JsonPrimitive("running"), parse(tasks.waitFor(id(second), "server", "ses_original", 0))["status"])
            assertTrue(repo.observations.any { it === a })
            assertEquals(0, repo.strictMismatch)
            repo.final[prompt(second)] = "New model task completed"
            advanceTimeBy(800); runCurrent()
            assertEquals(JsonPrimitive("completed"), parse(tasks.waitFor(id(second), "server", "ses_original", 0))["status"])
            assertEquals(2, repo.attempts.size)
        } finally { tasks.close() }
    }

    @Test fun uncertainOldAdmissionStillQuarantinesFreshRouteForSameSession() = runTest {
        val a = target()
        val repo = Repo(a).apply { uncertain = true }
        var resolutions = 0
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("quarantine", 1), repo,
            { _, _ -> resolutions++; repo.live }, { true }, maxTargets = 1)
        try {
            val first = parse(tasks.send("server", "ses_original", "first"))
            runCurrent()
            assertEquals(JsonPrimitive("uncertain"), parse(tasks.waitFor(id(first), "server", "ses_original", 0))["status"])
            repo.live = target(a.identity.copy(agent = "agent-b", model = model("model-b")))
            repo.uncertain = false
            val next = parse(tasks.send("server", "ses_original", "do not automatically resend"))
            assertEquals(2, resolutions)
            assertEquals(JsonPrimitive("failed"), next["status"])
            assertEquals(JsonPrimitive("uncertain_admission"), next["reason"])
            assertEquals(1, repo.attempts.size)
        } finally { tasks.close() }
    }

    @Test fun changedStaticIdentityConnectionOrAddressCannotBecomeANewWriterUnderExistingCall() = runTest {
        val original = target()
        val replacements = listOf(
            target(original.identity.copy(directory = "/moved")),
            target(original.identity.copy(projectId = "other-project")),
            target(original.identity.copy(created = 99)),
            target(server = "other-server"),
            target(session = "ses_other"),
            target(conn = ServerConnection("https://other.invalid", null)),
            target(rev = revision.copy(configurationRevision = 2)),
        )
        for ((index, replacement) in replacements.withIndex()) {
            val repo = Repo(original)
            val tasks = VoiceScopedTasks(this, VoiceCallIdentity("identity-" + index, 1), repo,
                { _, _ -> repo.live }, { true })
            try {
                val first = parse(tasks.send("server", "ses_original", "first"))
                runCurrent()
                assertEquals(1, repo.attempts.size)
                repo.live = replacement
                val rejected = parse(tasks.send("server", "ses_original", "replacement"))
                assertEquals(JsonPrimitive("failed"), rejected["status"])
                assertEquals(JsonPrimitive("target_changed"), rejected["reason"])
                assertEquals(1, repo.attempts.size)
                assertEquals(JsonPrimitive(true), parse(tasks.waitFor(id(first), "server", "ses_original", 0))["admission_confirmed"])
            } finally { tasks.close() }
        }
    }

    @Test fun duplicateToolCannotReuseItsOldIdForChangedRouteButFreshIdCanUseTheNewSnapshot() = runTest {
        val a = target()
        val b = target(a.identity.copy(agent = "agent-b", model = model("model-b")))
        val repo = Repo(a)
        val bridge = VoiceDelegationBridge(this, repo, VoiceDelegationProtocol(Json), { _, _ -> true }, {})
        val binding = bridge.bind(VoiceCallIdentity("duplicate-route", 1), a, VoiceEngine.LIVE)
        fun tool(id: String) = VoiceDelegationToolCall(id, "delegate", """{"text":"inspect"}""",
            VoiceDelegationDialect.LIVE_CLIENT_APPEND, delegationId = id)
        try {
            val first = bridge.dispatch(binding, tool("first"), a)
            assertTrue(first is VoiceDelegationDispatch.Accepted)
            runCurrent()
            repo.live = b
            assertTrue(bridge.dispatch(binding, tool("first"), a) is VoiceDelegationDispatch.Duplicate)
            val changed = bridge.dispatch(binding, tool("first"), b) as VoiceDelegationDispatch.Rejected
            assertEquals(VoiceDelegationFailure.Reason.DUPLICATE_MISMATCH, changed.reason)
            assertTrue(bridge.dispatch(binding, tool("second"), b) is VoiceDelegationDispatch.Accepted)
            runCurrent()
            assertEquals(2, repo.attempts.size)
        } finally { bridge.invalidate(binding) }
    }
}
