package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.repository.PermissionReplyGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal interface VoiceInteractionGateway {
    suspend fun permissions(scope: VoiceAppReadTools.Scope): List<PermissionRequest>
    suspend fun questions(scope: VoiceAppReadTools.Scope): List<QuestionRequest>
    suspend fun permission(scope: VoiceAppReadTools.Scope, id: String, decision: String, note: String?): Boolean
    suspend fun answer(scope: VoiceAppReadTools.Scope, id: String, answers: List<List<String>>): Boolean
    suspend fun dismiss(scope: VoiceAppReadTools.Scope, id: String): Boolean
}
internal class OpenCodeVoiceInteractionGateway(private val api: OpenCodeApi) : VoiceInteractionGateway {
    override suspend fun permissions(scope: VoiceAppReadTools.Scope) =
        api.listPendingPermissions(scope.connection, scope.session.directory)
    override suspend fun questions(scope: VoiceAppReadTools.Scope) =
        api.listPendingQuestions(scope.connection, scope.session.directory)
    override suspend fun permission(scope: VoiceAppReadTools.Scope, id: String,
        decision: String, note: String?) =
        api.replyToPermission(scope.connection, id, decision, note, scope.session.directory)
    override suspend fun answer(scope: VoiceAppReadTools.Scope, id: String, answers: List<List<String>>) =
        api.replyToQuestion(scope.connection, id, answers, scope.session.directory)
    override suspend fun dismiss(scope: VoiceAppReadTools.Scope, id: String) =
        api.rejectQuestion(scope.connection, id, scope.session.directory)
}

/**
 * Per-call grant for one pending request, obtained by list_requests first, followed by fresh
 * server validation, a visible user tap in the app, another validation, and ONE write at most.
 * A voice-model tool alone is never authorization to allow a command or answer a question.
 */
internal class VoiceInteractionActions(
    private val gateway: VoiceInteractionGateway,
    private val approval: suspend (VoiceAppReadTools.Scope, String, String, String) -> Boolean,
    private val resolve: suspend (String) -> VoiceAppReadTools.Scope?,
    private val current: suspend (VoiceAppReadTools.Scope) -> Boolean,
    private val alive: () -> Boolean,
    private val server: String,
) {
    private val lock = Mutex()
    private val observed = linkedSetOf<Triple<String, String, String>>()
    private val attempted = linkedSetOf<Triple<String, String, String>>()
    @Volatile private var closed = false
    fun close() { closed = true }

    fun observeListRequests(response: String) {
        if (closed || !alive()) return
        val data = runCatching { Json.parseToJsonElement(response).jsonObject }.getOrNull() ?: return
        if (data["status"] != JsonPrimitive("ok") || data["server_id"] != JsonPrimitive(server))
            return
        val session = data["session_id"]?.jsonPrimitive?.content ?: return
        if (!session.startsWith("ses_")) return
        for ((field, kind, id) in listOf(
            Triple("permissions", "permission", "request_id"),
            Triple("questions", "question", "form_id"))) {
            val entries = data[field] as? JsonArray ?: continue
            for (row in entries.take(32)) {
                val request = (row as? JsonObject)?.get(id)?.jsonPrimitive?.content ?: continue
                if (request.length in 1..256) observed += Triple(session, request, kind)
            }
        }
    }

    suspend fun execute(name: String, args: JsonObject): String {
        VoiceAssistantProtocol.validate(name, args)
        if (closed || !alive()) return failure("call_closed")
        val requestedServer = args["server_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        if (requestedServer != null && requestedServer != server) return failure("scope_denied")
        return lock.withLock {
            if (closed || !alive()) return@withLock failure("call_closed")
            val sessionId = args["session_id"]?.jsonPrimitive?.content ?: return@withLock failure("missing_session")
            val requestId = (args["request_id"] ?: args["form_id"])?.jsonPrimitive?.content
                ?: return@withLock failure("missing_request")
            val kind = if (name == "reply_permission") "permission" else "question"
            val key = Triple(sessionId, requestId, kind)
            if (key !in observed) return@withLock failure("list_requests_required")
            if (key in attempted) return@withLock failure("reply_already_attempted")
            val scope = resolve(sessionId) ?: return@withLock failure("unknown_or_disconnected_session")
            if (scope.serverId != server || scope.session.id != sessionId) return@withLock failure("scope_denied")
            try {
                withTimeoutOrNull(30_000L) { dispatch(name, args, scope, key) }
                    ?: failure("approval_or_action_timeout")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure("reply_unconfirmed") }
        }
    }
    private suspend fun dispatch(name: String, args: JsonObject, scope: VoiceAppReadTools.Scope,
        key: Triple<String, String, String>): String {
        if (!current(scope)) return failure("stale_scope")
        val id = key.second
        val pendingPermission = if (name == "reply_permission")
            gateway.permissions(scope).singleOrNull { it.sessionId == scope.session.id && it.id == id }
        else null
        val pendingQuestion = if (name != "reply_permission")
            gateway.questions(scope).singleOrNull { it.sessionId == scope.session.id && it.id == id }
        else null
        if (pendingPermission == null && pendingQuestion == null) return failure("request_no_longer_pending")
        val decision = if (name == "reply_permission") args.getValue("decision").jsonPrimitive.content else name
        val answers = if (name == "answer_question") {
            val a = args.getValue("answers").jsonArray.map { line ->
                line.jsonArray.map { it.jsonPrimitive.content }
            }
            if (pendingQuestion == null || pendingQuestion.requiresWebUi ||
                a.size != pendingQuestion.questions.size ||
                a.zip(pendingQuestion.questions).any { (selection, question) ->
                    selection.size > 12 || (selection.size != 1 && !question.multiple) ||
                        selection.any { choice ->
                            choice.length > 250 || choice.any(Char::isISOControl) ||
                                !question.custom && question.options.none { option ->
                                    choice == (option.value ?: option.label)
                                }
                        }
                }) return failure("invalid_or_web_only_form")
            a
        } else emptyList()
        val details = when (name) {
            "reply_permission" -> {
                val permission = pendingPermission!!
                "Permission: " + permission.permission.take(140) + ". Patterns: " +
                    permission.patterns.take(5).joinToString(", ").take(460) + ". " +
                    (if (decision == "always") "This decision can authorize future matching operations." else "")
            }
            "answer_question" -> "Answer " + answers.size + " question(s): " +
                pendingQuestion!!.questions.joinToString("; ") { it.question.take(100) }.take(500)
            else -> "Dismiss " + pendingQuestion!!.questions.size + " pending question(s)"
        }
        if (!current(scope) || closed || !alive()) return failure("stale_scope")
        val approved = approval(scope, id, decision, details)
        if (!approved) return failure("user_confirmation_missing_or_denied")
        if (!current(scope) || closed || !alive()) return failure("stale_scope")
        // Re-fetch after the human click; a stale request might have changed while UI was open.
        val fresh = if (name == "reply_permission")
            gateway.permissions(scope).singleOrNull { it.sessionId == scope.session.id && it.id == id }
        else gateway.questions(scope).singleOrNull { it.sessionId == scope.session.id && it.id == id }
        if (fresh == null || fresh != (pendingPermission ?: pendingQuestion))
            return failure("request_changed")
        if (!current(scope)) return failure("stale_scope")

        attempted += key // before write: ambiguous ACK or cancellation never permits replay
        val success = if (name == "reply_permission") {
            PermissionReplyGate.runIfAvailable(scope.serverId, scope.connection, scope.session.id, id) {
                gateway.permission(scope, id, decision,
                    args["note"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content)
            } ?: return failure("reply_already_in_progress")
        } else if (name == "answer_question") gateway.answer(scope, id, answers)
        else gateway.dismiss(scope, id)
        if (!success || !current(scope) || !alive() || closed) return failure("reply_unconfirmed")
        return buildJsonObject {
            put("status", "acknowledged")
            put("server_id", scope.serverId); put("session_id", scope.session.id)
            put("request_id", id); put("action", decision)
            put("instruction", "The app has submitted the authorized response exactly once.")
        }.toString()
    }
    private fun failure(reason: String) = buildJsonObject {
        put("status", "failed"); put("reason", reason)
        put("instruction", "This request was not confirmed as accepted; never retry a sent response automatically.")
    }.toString()
}
