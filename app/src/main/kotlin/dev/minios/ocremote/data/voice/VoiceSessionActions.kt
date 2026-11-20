package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** A verified project location, independent of an already existing coding session. */
internal data class VoiceSessionDraftLocation(
    val serverId: String,
    val connection: ServerConnection,
    val revision: ServerConnectionSnapshot,
    val directory: String,
    val projectId: String? = null,
    val workspaceId: String? = null,
) {
    override fun toString() = "VoiceSessionDraftLocation(redacted)"
}

/** Existing app APIs own creation/catalog/model changes; never submit a coding prompt. */
internal interface VoiceSessionActionsGateway {
    suspend fun create(location: VoiceSessionDraftLocation, title: String): Session
    suspend fun models(scope: VoiceAppReadTools.Scope): ProviderCatalogResponse
    suspend fun models(location: VoiceSessionDraftLocation): ProviderCatalogResponse =
        throw UnsupportedOperationException("Project catalog unavailable")
    suspend fun protocol(scope: VoiceAppReadTools.Scope): ServerProtocol
    suspend fun model(scope: VoiceAppReadTools.Scope, provider: String, id: String, variant: String?)
    suspend fun session(scope: VoiceAppReadTools.Scope): Session
    suspend fun abort(scope: VoiceAppReadTools.Scope): Boolean
}

internal class OpenCodeVoiceSessionActionsGateway(private val api: OpenCodeApi) : VoiceSessionActionsGateway {
    override suspend fun create(location: VoiceSessionDraftLocation, title: String) =
        api.createSession(location.connection, title = title.takeIf { it.isNotBlank() },
            directory = location.directory, workspaceId = location.workspaceId)
    override suspend fun models(scope: VoiceAppReadTools.Scope) =
        api.listProviderCatalog(scope.connection, directory = scope.session.directory)
    override suspend fun models(location: VoiceSessionDraftLocation) =
        api.listProviderCatalog(location.connection, directory = location.directory)
    override suspend fun protocol(scope: VoiceAppReadTools.Scope) = api.serverProtocol(scope.connection)
    override suspend fun model(scope: VoiceAppReadTools.Scope, provider: String, id: String, variant: String?) =
        api.switchSessionModelV2(scope.connection, scope.session.id, ModelSelection(provider, id), variant)
    override suspend fun session(scope: VoiceAppReadTools.Scope) =
        api.getSession(scope.connection, scope.session.id, scope.session.directory)
    override suspend fun abort(scope: VoiceAppReadTools.Scope): Boolean =
        api.abortSession(scope.connection, scope.session.id, scope.session.directory)
}

/**
 * Drafts and uncertain writes belong to this call. A confirmed model change may be followed by
 * another explicit change; an uncertain write never clears its quarantine. A later running task
 * needs a distinct, verified identity before another interrupt can be requested.
 */
internal class VoiceSessionActions(
    private val api: VoiceSessionActionsGateway,
    private val resolve: suspend (String) -> VoiceAppReadTools.Scope?,
    private val current: suspend (VoiceAppReadTools.Scope) -> Boolean,
    private val original: String?,
    private val alive: () -> Boolean,
    private val running: (VoiceAppReadTools.Scope) -> Boolean = { false },
    private val confirmInterrupt: suspend (VoiceAppReadTools.Scope) -> Boolean = { false },
    private val resolveDraft: (suspend (String?, String?) -> VoiceSessionDraftLocation?)? = null,
    private val draftCurrent: (suspend (VoiceSessionDraftLocation) -> Boolean)? = null,
    private val showDraft: (suspend (String, VoiceSessionDraftLocation, String) -> Boolean)? = null,
    private val openSession: (suspend (VoiceSessionDraftLocation, Session) -> Boolean)? = null,
    private val submitCreated: (suspend (VoiceSessionDraftLocation, Session, String) -> String?)? = null,
    private val activeTask: suspend (VoiceAppReadTools.Scope) -> String? = { null },
    private val favoriteModels: suspend (VoiceAppReadTools.Scope) -> Set<Pair<String, String>>? = { null },
    private val discardDraft: (String) -> Unit = {},
    private val onClosed: () -> Unit = {},
    private val boundServerId: String? = null,
    private val retainCreatedMessage: suspend (VoiceSessionDraftLocation, Session, String, VoiceCreatedMessageRecovery) -> Boolean =
        { _, _, _, _ -> false },
) {
    private data class Draft(val id: String, val location: VoiceSessionDraftLocation,
        var title: String, var attempted: Boolean = false)
    private data class InterruptAttempt(val task: String?, val confirmed: Boolean)
    private data class ModelEntry(val provider: String, val providerName: String, val model: ProviderModel)
    private val lock = Mutex()
    private val drafts = linkedMapOf<String, Draft>()
    private val directDrafts = mutableMapOf<Triple<String, String, String>, String>()
    private val modelAttempts = mutableSetOf<String>()
    private val interruptAttempts = mutableMapOf<String, InterruptAttempt>()
    private val confirmedCreations = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val cancelledDrafts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var closed = false
    fun close() { closed = true; onClosed() }

    internal fun createdDraft(id: String): Boolean = id in confirmedCreations
    internal fun cancelDraft(id: String) { cancelledDrafts += id }

    /** Only the visible native editor may update its title before invoking the same guarded create tool. */
    internal suspend fun submitNativeDraft(id: String, title: String, text: String?): String {
        if (title.length > 160 || title.any(Char::isISOControl) ||
            text != null && (text.length > VoiceDelegationProtocol.MAX_TEXT || '\u0000' in text)) return failure("invalid_draft")
        lock.withLock {
            if (closed || !alive()) return failure("call_closed")
            val draft = drafts[id] ?: return failure("unknown_draft")
            if (id in cancelledDrafts) return failure("draft_cancelled")
            if (draft.attempted) return failure("creation_already_attempted")
            if (!locationCurrent(draft.location)) return failure("stale_scope")
            draft.title = title.trim()
        }
        return execute("create_session", buildJsonObject {
            put("draft_id", id); put("text", text?.takeIf { it.isNotBlank() }?.let(::JsonPrimitive) ?: JsonNull)
        })
    }

    suspend fun execute(name: String, args: JsonObject): String {
        VoiceAssistantProtocol.validate(name, args)
        if (closed || !alive()) return failure("call_closed")
        if (boundServerId != null && args.text("server_id")?.let { it != boundServerId } == true)
            return failure("wrong_server")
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
            catch (e: VoiceDelegationFailure) { failure(e.reason.name.lowercase(Locale.ROOT)) }
            catch (_: Exception) {
                failure(if (name in setOf("create_session", "switch_model", "interrupt_session"))
                    "mutation_unconfirmed" else "read_unavailable")
            }
        }
    }

    private suspend fun location(serverId: String?, directory: String?): VoiceSessionDraftLocation? {
        val explicit = resolveDraft
        val value = if (explicit != null) explicit(serverId, directory) else {
            val sessionId = original ?: return null
            val scope = resolve(sessionId) ?: return null
            if (!current(scope) || serverId != null && serverId != scope.serverId ||
                directory != null && directory != scope.session.directory) return null
            VoiceSessionDraftLocation(scope.serverId, scope.connection, scope.revision,
                scope.session.directory, scope.session.projectId.takeIf { it.isNotBlank() }, scope.session.workspaceId)
        }
        return value?.takeIf {
            it.serverId.isNotBlank() && it.serverId.length <= 256 && it.serverId.none(Char::isISOControl) &&
                it.directory.isNotBlank() && it.directory.length <= 4096 && it.directory.none(Char::isISOControl) &&
                (serverId == null || it.serverId == serverId) && (directory == null || it.directory == directory)
        }
    }

    private suspend fun locationCurrent(value: VoiceSessionDraftLocation): Boolean {
        if (closed || !alive()) return false
        val check = draftCurrent
        if (check != null) return check(value)
        val sessionId = original ?: return false
        val scope = resolve(sessionId) ?: return false
        return current(scope) && scope.serverId == value.serverId && scope.connection == value.connection &&
            scope.revision == value.revision && scope.session.directory == value.directory &&
            scope.session.projectId.takeIf { it.isNotBlank() } == value.projectId &&
            scope.session.workspaceId == value.workspaceId
    }

    private suspend fun draft(args: JsonObject): String {
        if (drafts.size >= 128) return failure("draft_capacity")
        val location = location(args.text("server_id"), args.text("directory"))
            ?: return failure("unknown_or_disallowed_project")
        if (!locationCurrent(location)) return failure("stale_scope")
        val title = args.text("title").orEmpty().trim()
        val id = "draft_" + UUID.randomUUID().toString().replace("-", "")
        val show = showDraft ?: return failure("draft_ui_unavailable")
        if (!show(id, location, title)) return failure("draft_not_opened")
        if (!locationCurrent(location)) { discardDraft(id); return failure("stale_scope") }
        drafts[id] = Draft(id, location, title)
        return buildJsonObject {
            put("status", "draft_ready"); put("draft_id", id); put("title", title)
            put("server_id", location.serverId); put("directory", location.directory)
            put("opened", true)
            put("instruction", "A blank session draft is open. No server session or coding prompt was created.")
        }.toString()
    }

    private suspend fun create(args: JsonObject): String {
        voiceRequireCurrentAdmission()
        val requestedId = args.text("draft_id")
        val draft = if (requestedId != null) {
            drafts[requestedId] ?: return failure("unknown_draft")
        } else {
            if (drafts.size >= 128) return failure("draft_capacity")
            val location = location(args.text("server_id"), args.text("directory"))
                ?: return failure("unknown_or_disallowed_project")
            if (!locationCurrent(location)) return failure("stale_scope")
            val title = args.text("title").orEmpty().trim()
            val key = Triple(location.serverId, location.directory, title)
            val previous = directDrafts[key]?.let(drafts::get)
            if (previous?.attempted == true) return failure("creation_already_attempted")
            previous ?: run {
                val id = "draft_" + UUID.randomUUID().toString().replace("-", "")
                Draft(id, location, title).also {
                    drafts[id] = it
                    directDrafts[key] = id
                }
            }
        }
        if (args.text("server_id")?.let { it != draft.location.serverId } == true ||
            args.text("directory")?.let { it != draft.location.directory } == true ||
            args.text("title")?.trim()?.let { it != draft.title } == true)
            return failure("draft_location_or_title_changed")
        if (draft.id in cancelledDrafts) return failure("draft_cancelled")
        if (draft.attempted) return failure("creation_already_attempted")
        if (!locationCurrent(draft.location)) return failure("stale_scope")
        voiceRequireCurrentAdmission()
        // Mark BEFORE the POST: lost acknowledgement, timeout and cancellation cannot create twice.
        draft.attempted = true
        val made = api.create(draft.location, draft.title)
        if (!locationCurrent(draft.location)) return failure("scope_changed_after_creation")
        if (!made.id.startsWith("ses_") || made.id.length > 256 || made.parentId != null ||
            made.isArchived || made.isVoiceReasoning || made.directory != draft.location.directory ||
            draft.location.projectId?.let { it != made.projectId } == true ||
            draft.location.workspaceId?.let { it != made.workspaceId } == true)
            return failure("creation_unconfirmed")

        confirmedCreations += draft.id
        // Creation is confirmed. Keep a native editor visible until its first-message result is
        // known, and prepare recovery before opening Chat so its ordinary persisted draft loads.
        val text = args.text("text")?.takeIf { it.isNotBlank() }
        var messageResult: String? = null
        var messageError: String? = null
        var textRetained: Boolean? = null
        if (text != null) {
            try {
                if (!locationCurrent(draft.location)) messageError = "scope_changed_before_message"
                else if (submitCreated == null) messageError = "message_submission_unavailable"
                else {
                    voiceRequireCurrentAdmission()
                    messageResult = submitCreated.invoke(draft.location, made, text)
                    if (messageResult == null) messageError = "message_submission_unavailable"
                }
            } catch (e: CancellationException) {
                // Local retention only: cancellation must never repeat creation or submit a prompt.
                withContext(NonCancellable) {
                    runCatching { retainCreatedMessage(draft.location, made, text, VoiceCreatedMessageRecovery.UNCONFIRMED) }
                }
                throw e
            } catch (e: VoiceDelegationFailure) {
                messageError = e.reason.name.lowercase(Locale.ROOT)
            } catch (_: Exception) { messageError = "message_submission_unconfirmed" }
            voiceCreatedMessageRecovery(messageResult, messageError)?.let { recovery ->
                textRetained = try {
                    withContext(NonCancellable) { retainCreatedMessage(draft.location, made, text, recovery) }
                }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
                if (messageError == null) messageError = if (recovery == VoiceCreatedMessageRecovery.NOT_SUBMITTED)
                    "message_not_submitted" else "message_submission_unconfirmed"
            }
        }
        discardDraft(draft.id)
        var opened: Boolean? = null
        openSession?.let { open ->
            opened = try { open(draft.location, made) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
        }
        return buildJsonObject {
            put("status", "created"); put("draft_id", draft.id); put("server_id", draft.location.serverId)
            put("session_id", made.id); put("directory", made.directory)
            put("title", made.title?.take(160)?.let(::JsonPrimitive) ?: JsonNull)
            put("opened", opened?.let(::JsonPrimitive) ?: JsonNull)
            put("message_requested", text != null)
            put("message_result", messageResult?.take(24_000)?.let(::JsonPrimitive) ?: JsonNull)
            put("message_error", messageError?.let(::JsonPrimitive) ?: JsonNull)
            put("draft_text_retained", textRetained?.let(::JsonPrimitive) ?: JsonNull)
            put("instruction", if (text == null)
                "Session creation completed; no coding prompt was submitted or model changed."
            else "The session was created. Check message_result for admission; never repeat creation or an uncertain message submission.")
        }.toString()
    }

    private suspend fun models(args: JsonObject): String {
        val directory = args.text("directory")
        val sessionId = args.text("session_id") ?: original.takeIf { directory == null }
        val scope = sessionId?.let { resolve(it) }
        if (sessionId != null && scope == null) return failure("unknown_or_disconnected_session")
        if (scope != null && args.text("server_id")?.let { it != scope.serverId } == true)
            return failure("wrong_server")
        if (scope != null && directory != null && directory != scope.session.directory)
            return failure("session_directory_mismatch")
        val location = scope?.let {
            VoiceSessionDraftLocation(it.serverId, it.connection, it.revision, it.session.directory,
                it.session.projectId.takeIf(String::isNotBlank), it.session.workspaceId)
        } ?: location(args.text("server_id"), directory) ?: return failure("project_or_session_required")
        suspend fun stillCurrent() = !closed && alive() &&
            if (scope != null) current(scope) else locationCurrent(location)
        if (!stillCurrent()) return failure("stale_scope")
        val catalog = if (scope != null) api.models(scope) else api.models(location)
        val observed = scope?.let { api.session(it) }
        if (scope != null && (observed == null || !sameSession(scope, observed)) || !stillCurrent())
            return failure("stale_scope")
        val favorites = scope?.let { favoriteModels(it) }
        if (!stillCurrent()) return failure("stale_scope")
        val query = args.text("query").orEmpty().trim().lowercase(Locale.ROOT)
        val words = query.split(Regex("\\s+")).filter { it.isNotBlank() }
        val connected = catalog.connected.toSet()
        val all = catalog.all.filter { it.id in connected }.flatMap { provider ->
            provider.models.values.map { ModelEntry(provider.id, provider.name, it) }
        }.distinctBy { it.provider to it.model.id }.filter { entry ->
            val haystack = listOf(entry.provider, entry.providerName, entry.model.id, entry.model.name)
                .joinToString(" ").lowercase(Locale.ROOT)
            words.all(haystack::contains)
        }.sortedWith(compareBy<ModelEntry> { it.provider }.thenBy { it.model.id })
        val fingerprint = catalogFingerprint(location, sessionId, query, all)
        var index = 0
        var variantOffset = 0
        args.text("cursor")?.let { cursor ->
            val match = Regex("models_([a-f0-9]{24})_([0-9]+)_([0-9]+)").matchEntire(cursor)
                ?: return failure("invalid_model_cursor")
            if (match.groupValues[1] != fingerprint) return failure("model_catalog_changed")
            index = match.groupValues[2].toIntOrNull() ?: return failure("invalid_model_cursor")
            variantOffset = match.groupValues[3].toIntOrNull() ?: return failure("invalid_model_cursor")
            if (index !in all.indices || variantOffset < 0) return failure("invalid_model_cursor")
        }
        val limit = (args["limit"] as? JsonPrimitive)?.intOrNull ?: 40
        require(limit in 1..50)
        fun response(rows: List<JsonObject>, more: Boolean, next: String?) = buildJsonObject {
            put("status", "ok"); put("server_id", location.serverId)
            put("session_id", sessionId?.let(::JsonPrimitive) ?: JsonNull); put("directory", location.directory)
            put("total_models", all.size); put("truncated", more)
            put("next_cursor", next?.let(::JsonPrimitive) ?: JsonNull)
            put("favorites_available", favorites != null)
            put("models", JsonArray(rows))
        }
        // Bound the complete encoded result, including long project paths, JSON separators and
        // continuation. Reserving the longest possible cursor also covers the final null cursor.
        val longestCursor = "models_" + fingerprint + "_" + Int.MAX_VALUE + "_" + Int.MAX_VALUE
        val rowBudget = VoiceAssistantProtocol.MAX_RESULT -
            response(emptyList(), false, longestCursor).toString().toByteArray(Charsets.UTF_8).size
        require(rowBudget > 0)
        val rows = mutableListOf<JsonObject>()
        var size = 0
        while (index < all.size && rows.size < limit) {
            val entry = all[index]
            val variants = entry.model.variants.orEmpty().keys.sorted()
            if (variantOffset > 0 && variantOffset >= variants.size) return failure("invalid_model_cursor")
            val included = variants.drop(variantOffset).take(20)
            val complete = variantOffset + included.size >= variants.size
            val row = buildJsonObject {
                put("provider_id", entry.provider); put("provider_name", entry.providerName.take(120))
                put("model_id", entry.model.id); put("name", entry.model.name.take(120))
                put("status", entry.model.status.take(30))
                val selected = observed?.model?.let { model ->
                    model.providerId == entry.provider && model.id == entry.model.id
                }
                put("current", selected?.let(::JsonPrimitive) ?: JsonNull)
                put("current_variant", observed?.model?.variant?.takeIf { selected == true }?.let(::JsonPrimitive) ?: JsonNull)
                put("favorite", favorites?.contains(entry.provider to entry.model.id)?.let(::JsonPrimitive) ?: JsonNull)
                putJsonArray("variants") { included.forEach { add(it) } }
                put("variant_offset", variantOffset); put("variants_complete", complete)
            }
            val rowSize = row.toString().toByteArray(Charsets.UTF_8).size
            require(rowSize <= rowBudget)
            val separatorSize = if (rows.isEmpty()) 0 else 1
            if (rows.isNotEmpty() && size + separatorSize + rowSize > rowBudget) break
            rows += row; size += separatorSize + rowSize
            if (complete) { index++; variantOffset = 0 }
            else { variantOffset += included.size; break }
        }
        val more = index < all.size
        return response(rows, more,
            if (more) "models_" + fingerprint + "_" + index + "_" + variantOffset else null).toString()
    }

    private fun catalogFingerprint(location: VoiceSessionDraftLocation, sessionId: String?,
        query: String, entries: List<ModelEntry>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun include(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8)); digest.update(0.toByte()); digest.update(bytes)
        }
        include(location.serverId); include(sessionId.orEmpty()); include(location.directory)
        include(location.revision.configurationRevision.toString()); include(location.revision.connectionRevision.toString())
        include(query)
        entries.forEach { entry ->
            include(entry.provider); include(entry.providerName); include(entry.model.id)
            include(entry.model.name); include(entry.model.status)
            include(entry.model.variants.orEmpty().size.toString())
            entry.model.variants.orEmpty().keys.sorted().forEach(::include)
        }
        return digest.digest().take(12).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private suspend fun switch(args: JsonObject): String {
        val sessionId = args.getValue("session_id").jsonPrimitive.content
        val scope = resolve(sessionId) ?: return failure("unknown_or_disconnected_session")
        if (args.text("server_id")?.let { it != scope.serverId } == true) return failure("wrong_server")
        val key = scope.serverId + ":" + sessionId
        if (key in modelAttempts) return failure("model_change_already_attempted")
        if (!current(scope)) return failure("stale_scope")
        if (api.protocol(scope) != ServerProtocol.V2) return failure("requires_v2")
        val provider = args.getValue("provider_id").jsonPrimitive.content
        val modelId = args.getValue("model_id").jsonPrimitive.content
        val variant = args.text("variant")
        val observed = api.session(scope)
        if (!sameSession(scope, observed) || !current(scope)) return failure("stale_scope")
        if (observed.model?.providerId == provider && observed.model?.id == modelId &&
            observed.model?.variant == variant) return modelResult("already_selected", scope, provider, modelId, variant)
        val catalog = api.models(scope)
        val entry = catalog.all.singleOrNull { it.id == provider && it.id in catalog.connected }
            ?.models?.values?.singleOrNull { it.id == modelId }
            ?: return failure("unknown_or_disconnected_model")
        if (entry.status != "active" || variant != null && variant !in entry.variants.orEmpty())
            return failure("unavailable_model_or_variant")
        if (!current(scope) || !alive() || closed) return failure("stale_scope")
        modelAttempts += key
        api.model(scope, provider, modelId, variant)
        if (!alive() || closed || !current(scope)) return failure("scope_changed_after_mutation")
        val updated = api.session(scope)
        if (!alive() || closed || !current(scope)) return failure("scope_changed_after_mutation")
        if (!sameSession(scope, updated) || updated.model?.providerId != provider ||
            updated.model?.id != modelId || updated.model?.variant != variant) return failure("model_change_unconfirmed")
        modelAttempts -= key
        return modelResult("ok", scope, provider, modelId, variant)
    }

    private fun modelResult(status: String, scope: VoiceAppReadTools.Scope,
        provider: String, modelId: String, variant: String?) = buildJsonObject {
        put("status", status); put("server_id", scope.serverId); put("session_id", scope.session.id)
        put("provider_id", provider); put("model_id", modelId)
        put("variant", variant?.let(::JsonPrimitive) ?: JsonNull)
    }.toString()

    /** Native approval and a stable running-task identity prevent aborting later work by replay. */
    private suspend fun interrupt(args: JsonObject): String {
        val serverId = args.getValue("server_id").jsonPrimitive.content
        val sessionId = args.getValue("session_id").jsonPrimitive.content
        val scope = resolve(sessionId) ?: return failure("unknown_or_disconnected_session")
        if (scope.serverId != serverId) return failure("wrong_server")
        val key = scope.serverId + ":" + scope.session.id
        if (!current(scope)) return failure("stale_scope")
        val observed = api.session(scope)
        if (!sameSession(scope, observed)) return failure("session_identity_changed")
        val task = activeTask(scope)
        val previous = interruptAttempts[key]
        if (previous != null && (!previous.confirmed || previous.task == null || task == null || previous.task == task))
            return failure("interrupt_already_attempted")
        if (!running(scope)) return failure("session_not_running")
        if (!confirmInterrupt(scope)) return failure("confirmation_denied")
        if (closed || !alive() || !current(scope)) return failure("stale_scope")
        if (!running(scope)) return failure("session_not_running")
        if (activeTask(scope) != task) return failure("running_task_changed")
        if (closed || !alive() || !current(scope)) return failure("stale_scope")
        interruptAttempts[key] = InterruptAttempt(task, false)
        val accepted = api.abort(scope)
        if (!closed && alive() && current(scope) && accepted) {
            interruptAttempts[key] = InterruptAttempt(task, true)
            return buildJsonObject {
                put("status", "interrupt_requested"); put("server_id", scope.serverId); put("session_id", sessionId)
                put("instruction", "Abort request was sent. Verify the session status before claiming it stopped.")
            }.toString()
        }
        return failure("interrupt_unconfirmed")
    }

    private fun sameSession(scope: VoiceAppReadTools.Scope, value: Session) =
        value.id == scope.session.id && value.directory == scope.session.directory &&
            value.projectId == scope.session.projectId && value.time.created == scope.session.time.created &&
            !value.isArchived && !value.isVoiceReasoning && value.parentId == null

    private fun JsonObject.text(name: String) = get(name)?.takeUnless { it == JsonNull }?.jsonPrimitive?.content

    private fun failure(reason: String) = buildJsonObject {
        put("status", "failed"); put("reason", reason)
        put("instruction", "Never automatically repeat a mutation with an uncertain result.")
    }.toString()
}

/** Only an exact admission acknowledgement permits dropping the local first-message copy. */
internal enum class VoiceCreatedMessageRecovery { NOT_SUBMITTED, UNCONFIRMED }

internal fun voiceCreatedMessageRecovery(result: String?, error: String?): VoiceCreatedMessageRecovery? {
    val data = result?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
    val status = (data?.get("status") as? JsonPrimitive)?.contentOrNull
    if (data?.get("admission_confirmed") == JsonPrimitive(true) || status == "admitted") return null
    if (data?.get("admission_attempted") == JsonPrimitive(true) ||
        status in setOf("queued", "running", "needs_input", "uncertain", "completed"))
        return VoiceCreatedMessageRecovery.UNCONFIRMED
    val reason = error ?: (data?.get("reason") as? JsonPrimitive)?.contentOrNull
    if (reason in setOf("scope_changed_before_message", "message_submission_unavailable",
            "new_input_before_admission", "invalid_arguments", "invalid_delivery", "scope_denied",
            "explicit_session_required", "unknown_server", "unknown_session", "capacity",
            "stale_scope", "target_changed", "unsupported") ||
        data?.get("admission_attempted") == JsonPrimitive(false) && status in setOf("failed", "cancelled", "rejected"))
        return VoiceCreatedMessageRecovery.NOT_SUBMITTED
    // Queued means a local receipt. A later cancelled/uncertain admission must not lose the text.
    return VoiceCreatedMessageRecovery.UNCONFIRMED
}
