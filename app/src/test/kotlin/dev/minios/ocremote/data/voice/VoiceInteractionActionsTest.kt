package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceInteractionActionsTest {
    private val session = Session("ses_a", directory = "/repo", serverId = "srv",
        time = Session.Time(1, 2))
    private val pending = PermissionRequest("per_1", "ses_a", "shell",
        patterns = listOf("git status"))
    private val form = QuestionRequest("form_1", "ses_a", listOf(
        QuestionInfo("Continue?", "Decision", listOf(
            QuestionOption("Yes", "Continue", "yes"),
            QuestionOption("No", "Stop", "no")), custom = false)))
    private class Backend : VoiceInteractionGateway {
        var permissionRequest: PermissionRequest? = null
        var formRequest: QuestionRequest? = null
        var writes = 0
        var reads = 0
        var failAfterWrite = false
        override suspend fun permissions(scope: VoiceAppReadTools.Scope): List<PermissionRequest> {
            reads++
            return listOfNotNull(permissionRequest)
        }
        override suspend fun questions(scope: VoiceAppReadTools.Scope): List<QuestionRequest> {
            reads++
            return listOfNotNull(formRequest)
        }
        override suspend fun permission(scope: VoiceAppReadTools.Scope, id: String, decision: String, note: String?): Boolean {
            writes++; if (failAfterWrite) error("Lost ACK"); return true
        }
        override suspend fun answer(scope: VoiceAppReadTools.Scope, id: String, answers: List<List<String>>): Boolean {
            writes++; if (failAfterWrite) error("Lost ACK"); return true
        }
        override suspend fun dismiss(scope: VoiceAppReadTools.Scope, id: String): Boolean {
            writes++; if (failAfterWrite) error("Lost ACK"); return true
        }
    }
    private var active = true
    private fun create(backend: Backend,
        approval: suspend (VoiceAppReadTools.Scope, String, String, String) -> Boolean) =
        VoiceInteractionActions(backend, approval, { id ->
            if (id == "ses_a") VoiceAppReadTools.Scope(
                "srv", session, ServerConnection("https://fixture.invalid", null),
                ServerConnectionSnapshot(true, true, 1, 1)) else null
        }, { true }, { active }, "srv")
    private fun list() = voiceRequestProjection("srv", "ses_a", listOf(pending), listOf(form)).toString()
    private fun args(vararg kv: Pair<String, JsonElement>) =
        buildJsonObject { kv.forEach { (key, value) -> put(key, value) } }
    private fun parse(result: String) = Json.parseToJsonElement(result).jsonObject
    private fun reason(result: String) = parse(result)["reason"]!!.jsonPrimitive.content

    @Test fun modelToolDoesNotReplyWithoutRealUserTap() = runTest {
        val backend = Backend().apply { permissionRequest = pending }
        var asked = 0
        val actions = create(backend) { _, _, _, _ -> asked++; false }
        val params = args("session_id" to JsonPrimitive("ses_a"),
            "request_id" to JsonPrimitive("per_1"),
            "decision" to JsonPrimitive("always"), "note" to JsonNull)
        assertEquals("list_requests_required", reason(actions.execute("reply_permission", params)))
        actions.observeListRequests(list())
        assertEquals("user_confirmation_missing_or_denied", reason(actions.execute("reply_permission", params)))
        assertEquals(1, asked)
        assertEquals(0, backend.writes)
    }

    @Test fun confirmationThenOneWriteWithNoReplayAfterLostAck() = runTest {
        val backend = Backend().apply { permissionRequest = pending; failAfterWrite = true }
        val actions = create(backend) { _, _, _, _ -> true }
        actions.observeListRequests(list())
        val params = args("session_id" to JsonPrimitive("ses_a"),
            "request_id" to JsonPrimitive("per_1"),
            "decision" to JsonPrimitive("once"), "note" to JsonNull)
        assertEquals("reply_unconfirmed", reason(actions.execute("reply_permission", params)))
        backend.failAfterWrite = false
        assertEquals("reply_already_attempted", reason(actions.execute("reply_permission", params)))
        assertEquals(1, backend.writes)
    }

    @Test fun changedOrForeignRequestCannotBeSubmitted() = runTest {
        val backend = Backend().apply { permissionRequest = pending }
        val actions = create(backend) { _, _, _, _ -> true }
        actions.observeListRequests(list())
        backend.permissionRequest = pending.copy(patterns = listOf("rm -rf /"))
        val params = args("session_id" to JsonPrimitive("ses_a"),
            "request_id" to JsonPrimitive("per_1"),
            "decision" to JsonPrimitive("always"), "note" to JsonNull)
        // A fresh request is shown to the user before a write. No automatic approval.
        assertEquals("acknowledged", parse(actions.execute("reply_permission", params))["status"]!!.jsonPrimitive.content)
        assertEquals(1, backend.writes)
        val other = create(backend) { _, _, _, _ -> true }
        other.observeListRequests(voiceRequestProjection("other", "ses_a",
            listOf(pending), emptyList()).toString())
        assertEquals("list_requests_required", reason(other.execute("reply_permission", params)))
    }

    @Test fun onlyValidFormAnswersCanReachExistingApiAfterConfirmation() = runTest {
        val backend = Backend().apply { formRequest = form }
        val actions = create(backend) { _, _, _, _ -> true }
        actions.observeListRequests(list())
        fun answer(s: String) = args("session_id" to JsonPrimitive("ses_a"),
            "form_id" to JsonPrimitive("form_1"),
            "answers" to buildJsonArray { add(buildJsonArray { add(s) }) })
        assertEquals("invalid_or_web_only_form", reason(actions.execute("answer_question", answer("invented"))))
        assertEquals(0, backend.writes)
        val ok = parse(actions.execute("answer_question", answer("yes")))
        assertEquals("acknowledged", ok["status"]!!.jsonPrimitive.content)
        assertEquals(1, backend.writes)
    }

    @Test fun approvalHubOnlyResolvesAfterActualVisibleAction() = runTest {
        val hub = VoiceUserApproval()
        hub.setForeground(true)
        var accepted: Boolean? = null
        val job = launch {
            accepted = hub.request("srv", "ses_a", "per_1", "once", "git status") { true }
        }
        runCurrent()
        val request = requireNotNull(hub.pending.value)
        assertEquals("ses_a", request.sessionId)
        assertNull(accepted)
        hub.complete(request.id, true)
        runCurrent()
        assertEquals(true, accepted)
        job.join()
        assertNull(hub.pending.value)
        val after = launch {
            accepted = hub.request("srv", "ses_a", "per_2", "always", "cat file") { true }
        }
        runCurrent()
        hub.setForeground(false)
        runCurrent()
        assertEquals(false, accepted)
        assertNull(hub.pending.value)
        after.join()
    }
    @Test fun foreignServerCannotReachResolutionReadsOrNativeApprovalAndResolverCannotSubstituteScope() = runTest {
        val backend = Backend().apply { permissionRequest = pending }
        var resolves = 0
        var approvals = 0
        var resolvedServer = "srv"
        var resolvedSession = session
        val actions = VoiceInteractionActions(backend, { _, _, _, _ -> approvals++; true },
            { resolves++; VoiceAppReadTools.Scope(resolvedServer, resolvedSession,
                ServerConnection("https://fixture.invalid", null), ServerConnectionSnapshot(true, true, 1, 1)) },
            { true }, { true }, "srv")
        actions.observeListRequests(list())
        fun params(server: String?) = args("server_id" to (server?.let(::JsonPrimitive) ?: JsonNull),
            "session_id" to JsonPrimitive("ses_a"), "request_id" to JsonPrimitive("per_1"),
            "decision" to JsonPrimitive("once"), "note" to JsonNull)
        assertEquals("scope_denied", reason(actions.execute("reply_permission", params("other"))))
        assertEquals(0, resolves)
        resolvedServer = "other"
        assertEquals("scope_denied", reason(actions.execute("reply_permission", params("srv"))))
        resolvedServer = "srv"
        resolvedSession = session.copy(id = "ses_replacement")
        assertEquals("scope_denied", reason(actions.execute("reply_permission", params(null))))
        assertEquals(0, backend.reads + backend.writes + approvals)
    }

}
