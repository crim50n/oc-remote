package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.UUID

/** Existing app APIs own creation/catalog/model changes; never submit a coding prompt. */
internal interface VoiceSessionActionsGateway {
    suspend fun create(scope: VoiceAppReadTools.Scope, title: String): dev.minios.ocremote.domain.model.Session
    suspend fun models(scope: VoiceAppReadTools.Scope): ProviderCatalogResponse
    suspend fun protocol(scope: VoiceAppReadTools.Scope): ServerProtocol
    suspend fun model(scope: VoiceAppReadTools.Scope, provider: String, id: String, variant: String?)
    suspend fun session(scope: VoiceAppReadTools.Scope): dev.minios.ocremote.domain.model.Session
    suspend fun abort(scope: VoiceAppReadTools.Scope): Boolean
}
internal class OpenCodeVoiceSessionActionsGateway(private val api: OpenCodeApi) : VoiceSessionActionsGateway {
    override suspend fun create(scope: VoiceAppReadTools.Scope, title: String) =
        api.createSession(scope.connection, title = title, directory = scope.session.directory)
    override suspend fun models(scope: VoiceAppReadTools.Scope) =
        api.listProviderCatalog(scope.connection, directory = scope.session.directory)
    override suspend fun protocol(scope: VoiceAppReadTools.Scope) = api.serverProtocol(scope.connection)
    override suspend fun model(scope: VoiceAppReadTools.Scope, provider: String, id: String, variant: String?) =
        api.switchSessionModelV2(scope.connection, scope.session.id, ModelSelection(provider, id), variant)
    override suspend fun session(scope: VoiceAppReadTools.Scope) =
        api.getSession(scope.connection, scope.session.id, scope.session.directory)
    override suspend fun abort(scope: VoiceAppReadTools.Scope): Boolean =
        api.abortSession(scope.connection, scope.session.id, scope.session.directory)
}

/**
 * Call-local draft and at-most-once mutation ledger. A fresh draft is needed for every new
 * creation. A lost response cannot cause the model to submit the same draft again.
 */
internal class VoiceSessionActions(
    private val api: VoiceSessionActionsGateway,
    private val resolve: suspend (String) -> VoiceAppReadTools.Scope?,
    private val current: suspend (VoiceAppReadTools.Scope) -> Boolean,
    private val original: String,
    private val alive: () -> Boolean,
    private val running: (VoiceAppReadTools.Scope) -> Boolean = { false },
    private val confirmInterrupt: suspend (VoiceAppReadTools.Scope) -> Boolean = { false },
) {
    private data class Draft(val id: String, val anchor: VoiceAppReadTools.Scope, val title: String, var attempted: Boolean = false)
    private val lock = Mutex()
    private val drafts = linkedMapOf<String, Draft>()
    private val modelAttempts = mutableSetOf<String>()
    private val interruptAttempts = mutableSetOf<String>()
    @Volatile private var closed = false
    fun close() { closed = true }

    suspend fun execute(name: String, args: JsonObject): String {
        VoiceAssistantProtocol.validate(name, args)
        if (closed || !alive()) return failure("call_closed")
        return lock.withLock {
            if (closed || !alive()) return@withLock failure("call_closed")
            try {
                withTimeoutOrNull(if (name == "interrupt_session") 35_000L else 20_000L) {
                    when (name) {
                        "new_session_draft" -> draft(args)
                        "create_session" -> create(args)
                        "list_models" -> models(args)
                        "switch_model" -> switch(args)
                        "interrupt_session" -> interrupt(args)
                        else -> failure("unsupported_tool")
                    }
                } ?: failure("operation_timeout")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                failure(if (name in setOf("create_session", "switch_model", "interrupt_session"))
                    "mutation_unconfirmed" else "read_unavailable")
            }
        }
    }
    private suspend fun draft(args: JsonObject): String {
        if (drafts.size >= 16) return failure("draft_capacity")
        val scope = resolve(original) ?: return failure("unknown_or_disconnected_session")
        if (!current(scope)) return failure("stale_scope")
        val title = args.getValue("title").jsonPrimitive.content.trim()
        val id = "draft_" + UUID.randomUUID().toString().replace("-", "")
        drafts[id] = Draft(id, scope, title)
        return buildJsonObject {
            put("status", "draft_ready"); put("draft_id", id); put("title", title)
            put("server_id", scope.serverId); put("directory", scope.session.directory.take(512))
            put("instruction", "No session was created. Use create_session once with this exact draft_id only when the user requested creation.")
        }.toString()
    }
    private suspend fun create(args: JsonObject): String {
        val id = args.getValue("draft_id").jsonPrimitive.content
        val draft = drafts[id] ?: return failure("unknown_draft")
        if (draft.attempted) return failure("creation_already_attempted")
        if (!current(draft.anchor)) return failure("stale_scope")
        // Mark BEFORE the request: network exceptions, cancellation and lost ACK never clear it.
        draft.attempted = true
        val made = api.create(draft.anchor, draft.title)
        if (!alive() || closed || !current(draft.anchor))
            return failure("scope_changed_after_creation")
        return if (made.id.startsWith("ses_") && made.parentId == null &&
            made.directory == draft.anchor.session.directory) buildJsonObject {
            put("status", "created"); put("server_id", draft.anchor.serverId)
            put("session_id", made.id)
            put("title", made.title?.take(160)?.let(::JsonPrimitive) ?: JsonNull)
            put("instruction", "Session creation completed; no prompt was submitted or model changed.")
        }.toString() else failure("creation_unconfirmed")
    }
    private suspend fun models(args: JsonObject): String {
        val sessionId = args["session_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content ?: original
        val scope = resolve(sessionId) ?: return failure("unknown_or_disconnected_session")
        if (!current(scope)) return failure("stale_scope")
        val catalog = api.models(scope)
        if (!alive() || closed || !current(scope)) return failure("stale_scope")
        val connected = catalog.connected.toSet()
        val all = catalog.all.filter { it.id in connected }.flatMap { provider ->
            provider.models.values.map { model -> Triple(provider.id, model.id, model) }
        }
        return buildJsonObject {
            put("status", "ok"); put("server_id", scope.serverId); put("session_id", scope.session.id)
            put("truncated", all.size > 40)
            putJsonArray("models") {
                all.take(40).forEach { (provider, id, model) ->
                    add(buildJsonObject {
                        put("provider_id", provider); put("model_id", id)
                        put("name", model.name.take(120)); put("status", model.status.take(30))
                        putJsonArray("variants") {
                            model.variants.orEmpty().keys.take(10).forEach { add(it.take(70)) }
                        }
                    })
                }
            }
        }.toString()
    }
    private suspend fun switch(args: JsonObject): String {
        val sessionId = args.getValue("session_id").jsonPrimitive.content
        val scope = resolve(sessionId) ?: return failure("unknown_or_disconnected_session")
        val key = scope.serverId + ":" + sessionId
        if (key in modelAttempts) return failure("model_change_already_attempted")
        if (!current(scope)) return failure("stale_scope")
        if (api.protocol(scope) != ServerProtocol.V2) return failure("requires_v2")
        val provider = args.getValue("provider_id").jsonPrimitive.content
        val modelId = args.getValue("model_id").jsonPrimitive.content
        val variant = args["variant"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        val catalog = api.models(scope)
        val entry = catalog.all.singleOrNull { it.id == provider && it.id in catalog.connected }
            ?.models?.values?.singleOrNull { it.id == modelId }
            ?: return failure("unknown_or_disconnected_model")
        if (entry.status != "active" || variant != null && variant !in entry.variants.orEmpty())
            return failure("unavailable_model_or_variant")
        if (!current(scope) || !alive() || closed) return failure("stale_scope")
        // Even if the post fails, do not permit another model mutation to the same session
        // through this call; the server may have already applied it.
        modelAttempts += key
        api.model(scope, provider, modelId, variant)
        if (!alive() || closed || !current(scope)) return failure("scope_changed_after_mutation")
        val observed = api.session(scope)
        if (!current(scope)) return failure("scope_changed_after_mutation")
        return if (observed.id == sessionId && observed.model?.providerId == provider &&
            observed.model?.id == modelId && observed.model?.variant == variant) buildJsonObject {
            put("status", "ok"); put("server_id", scope.serverId); put("session_id", sessionId)
            put("provider_id", provider); put("model_id", modelId)
            put("variant", variant?.let(::JsonPrimitive) ?: JsonNull)
        }.toString() else failure("model_change_unconfirmed")
    }
    /**
     * A running task can only be interrupted after verifying the exact same connected root
     * session and a native, visible approval. Mark the attempt before issuing the existing
     * abortSession request: lost acknowledgements must never cause an automatic second abort.
     */
    private suspend fun interrupt(args: JsonObject): String {
        val serverId = args.getValue("server_id").jsonPrimitive.content
        val sessionId = args.getValue("session_id").jsonPrimitive.content
        val scope = resolve(sessionId) ?: return failure("unknown_or_disconnected_session")
        if (scope.serverId != serverId) return failure("wrong_server")
        val key = scope.serverId + ":" + scope.session.id
        if (key in interruptAttempts) return failure("interrupt_already_attempted")
        if (!current(scope)) return failure("stale_scope")
        val observed = api.session(scope)
        if (observed.id != sessionId || observed.directory != scope.session.directory ||
            observed.projectId != scope.session.projectId ||
            observed.time.created != scope.session.time.created || observed.isArchived ||
            observed.parentId != null) return failure("session_identity_changed")
        if (!running(scope)) return failure("session_not_running")
        if (!confirmInterrupt(scope)) return failure("confirmation_denied")
        if (closed || !alive() || !current(scope)) return failure("stale_scope")
        if (!running(scope)) return failure("session_not_running")
        interruptAttempts += key
        val accepted = api.abort(scope)
        if (!closed && alive() && current(scope) && accepted) return buildJsonObject {
            put("status", "interrupt_requested")
            put("server_id", scope.serverId)
            put("session_id", sessionId)
            put("instruction", "Abort request was sent. Verify the session status before claiming it stopped.")
        }.toString()
        return failure("interrupt_unconfirmed")
    }

    private fun failure(reason: String) = buildJsonObject {
        put("status", "failed"); put("reason", reason)
        put("instruction", "Never automatically repeat a mutation with an uncertain result.")
    }.toString()
}
