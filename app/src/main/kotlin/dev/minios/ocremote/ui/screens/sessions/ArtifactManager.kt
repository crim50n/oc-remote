package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.ServerArtifact
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ArtifactUiState(
    val visible: Boolean = false,
    val session: Session? = null,
    val target: ArtifactTarget? = null,
    val providers: List<ServerArtifact.Provider> = emptyList(),
    val entries: List<ServerArtifact> = emptyList(),
    val content: ServerArtifact.Content? = null,
    val editing: Boolean = false,
    val draft: ArtifactDraft? = null,
    val drafts: List<ArtifactDraft> = emptyList(),
    val viewingFile: String = "",
    val loading: Boolean = false,
    val working: Boolean = false,
    val error: Boolean = false,
    val refreshError: Boolean = false,
    val conflict: Boolean = false,
    val contextChanged: Boolean = false,
    val availability: FeatureAvailability? = null,
    val acknowledged: ServerArtifact? = null,
    val deleted: Boolean = false,
    val serverUrl: String = "",
) {
    val title: String get() = draft?.text?.title.orEmpty()
    val entry: String get() = draft?.text?.entry ?: "index.html"
    val files: Map<String, String> get() = draft?.text?.files.orEmpty()
    val provider: String? get() = draft?.text?.provider
}

/** Artifact-only seam: tests exercise real controller transitions without HTTP or Android. */
internal interface ArtifactGateway {
    suspend fun requireAvailable(target: ArtifactTarget, force: Boolean)
    suspend fun providers(target: ArtifactTarget): List<ServerArtifact.Provider>
    suspend fun list(target: ArtifactTarget): List<ServerArtifact>
    suspend fun read(target: ArtifactTarget, id: String): ServerArtifact.Content
    suspend fun publish(target: ArtifactTarget, id: String?, text: ArtifactDraftText): ServerArtifact
    suspend fun remove(target: ArtifactTarget, id: String)
}

class ArtifactManager internal constructor(
    private val scope: CoroutineScope,
    private val gateway: ArtifactGateway,
    private val connected: () -> Boolean,
    changes: Flow<String?>,
    private val sessions: StateFlow<List<Session>>,
    private val configurationRevision: () -> Long = { 0L },
    private val locationRevision: (String) -> Long = { 0L },
    revisionChanges: Flow<Unit> = emptyFlow(),
    private val serverUrl: String = "",
    private val canOpen: () -> Boolean = { false },
) {
    constructor(scope: CoroutineScope, api: OpenCodeApi, conn: ServerConnection,
        connected: () -> Boolean, changes: Flow<String?>, sessions: StateFlow<List<Session>>,
        configurationRevision: () -> Long = { 0L }, locationRevision: (String) -> Long = { 0L },
        revisionChanges: Flow<Unit> = emptyFlow(),
        canOpen: () -> Boolean = { false },
    ) : this(scope, object : ArtifactGateway {
        override suspend fun requireAvailable(target: ArtifactTarget, force: Boolean) {
            api.requireFeature(conn, ApiFeature.ARTIFACTS, target.directory, force)
        }
        override suspend fun providers(target: ArtifactTarget) = api.artifactProviders(conn, target.directory)
        override suspend fun list(target: ArtifactTarget) = api.artifacts(conn, target.directory, target.sessionId)
        override suspend fun read(target: ArtifactTarget, id: String) = api.artifact(conn, target.directory, id)
        override suspend fun publish(target: ArtifactTarget, id: String?, text: ArtifactDraftText) =
            api.saveArtifact(conn, target.directory, id, target.sessionId, text.title.trim(), text.entry,
                text.files, text.provider.takeIf { id == null })
        override suspend fun remove(target: ArtifactTarget, id: String) = api.removeArtifact(conn, target.directory, id)
    }, connected, changes, sessions, configurationRevision, locationRevision, revisionChanges, conn.baseUrl, canOpen)

    private val _state = MutableStateFlow(ArtifactUiState(serverUrl = serverUrl))
    val state = _state.asStateFlow()
    // No eviction: switching artifacts/sessions must never silently discard a draft.
    private val retained = linkedMapOf<String, ArtifactDraft>()
    private var job: Job? = null
    private var poll: Job? = null
    private var foreground = false
    private var generation = 0L

    init {
        scope.launch { sessions.collect { reconcileContext() } }
        scope.launch { revisionChanges.collect { reconcileContext() } }
        scope.launch {
            changes.collect { directory ->
                val session = _state.value.session
                if (foreground && _state.value.visible && session != null &&
                    (directory == null || dev.minios.ocremote.domain.model.sameWorktreeDirectory(directory, session.directory))) refresh()
            }
        }
    }

    private fun target(session: Session): ArtifactTarget? = session.directory.takeIf { it.isNotBlank() }?.let {
        ArtifactTarget(session.id, it, session.workspaceId, configurationRevision(), locationRevision(session.id))
    }

    private fun currentTarget(): ArtifactTarget? = _state.value.session?.id?.let { id ->
        sessions.value.firstOrNull { it.id == id }?.let(::target)
    }

    private fun retain() {
        _state.value.draft?.let { retained[it.key] = it }
    }

    private fun updateDrafts() {
        retain()
        _state.update { state -> state.copy(drafts = retained.values.filter { it.target.sessionId == state.session?.id }) }
    }

    private fun reconcileContext() {
        val state = _state.value
        if (state.session == null) return
        val next = currentTarget()
        if (next == state.target) return
        generation++; job?.cancel()
        val draft = state.draft?.let { it.copy(uncertain = it.uncertain || state.working && it.acknowledgement == null) }
        _state.update { it.copy(session = sessions.value.firstOrNull { item -> item.id == state.session.id } ?: state.session,
            target = next, entries = emptyList(), providers = emptyList(), content = draft?.base,
            draft = draft, loading = false, working = false, contextChanged = draft != null || next == null,
            availability = null, acknowledged = null, deleted = false, refreshError = false,
            error = state.error || state.working) }
        updateDrafts()
    }

    private fun matches(token: Long, captured: ArtifactTarget): Boolean {
        reconcileContext()
        return token == generation && currentTarget() == captured
    }

    private fun valid(token: Long, captured: ArtifactTarget) = matches(token, captured) && connected()

    fun open(session: Session) {
        if (!canOpen() && (!_state.value.visible || _state.value.session?.id != session.id)) return
        if (_state.value.working && _state.value.session?.id != session.id) return
        if (_state.value.session?.id != session.id) {
            retain(); generation++; job?.cancel()
            val target = target(session)
            _state.value = ArtifactUiState(visible = true, session = session, target = target,
                contextChanged = target == null, serverUrl = serverUrl)
        } else _state.update { it.copy(visible = true) }
        reconcileContext(); updateDrafts(); refresh()
        if (foreground) setForeground(true)
    }

    fun close() { retain(); _state.update { it.copy(visible = false) }; poll?.cancel() }

    fun setForeground(value: Boolean) {
        foreground = value; poll?.cancel()
        if (value) poll = scope.launch {
            while (foreground && _state.value.visible) {
                reconcileContext()
                if (!_state.value.editing && _state.value.content == null) refresh()
                delay(5000)
            }
        }
    }

    /** Metadata refresh never replaces the editor's file map or its conflict baseline. */
    fun refresh(force: Boolean = false) {
        reconcileContext()
        val captured = currentTarget() ?: return
        if (!connected() || _state.value.working || _state.value.loading) return
        val token = ++generation
        _state.update { it.copy(loading = true) }
        job = scope.launch {
            try {
                gateway.requireAvailable(captured, force)
                if (!valid(token, captured)) return@launch
                val providers = gateway.providers(captured)
                if (!valid(token, captured)) return@launch
                val entries = gateway.list(captured)
                if (!valid(token, captured)) return@launch
                _state.update { it.copy(providers = providers, entries = entries, availability = FeatureAvailability.AVAILABLE) }
                val current = _state.value
                val viewed = current.content?.info?.id?.takeIf {
                    !current.contextChanged && (current.draft == null || current.draft.target == captured)
                }
                if (viewed != null) {
                    val content = gateway.read(captured, viewed)
                    check(content.info.id == viewed)
                    if (!valid(token, captured)) return@launch
                    _state.update { it.copy(content = content) }
                }
                if (valid(token, captured)) _state.update { it.copy(refreshError = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (valid(token, captured)) failed(e, refresh = true) }
            finally { if (token == generation) _state.update { it.copy(loading = false) } }
        }
    }

    fun read(artifact: ServerArtifact) {
        reconcileContext()
        val captured = currentTarget() ?: return
        if (!connected() || _state.value.working || _state.value.availability != FeatureAvailability.AVAILABLE ||
            _state.value.entries.none { it.id == artifact.id }) return
        retain(); generation++; job?.cancel()
        val token = generation
        _state.update { it.copy(editing = false, draft = null, content = null, loading = true, error = false,
            contextChanged = false, conflict = false, acknowledged = null, deleted = false) }
        job = scope.launch {
            try {
                val content = gateway.read(captured, artifact.id)
                check(content.info.id == artifact.id)
                if (valid(token, captured)) _state.update { it.copy(content = content, viewingFile = content.info.entry,
                    refreshError = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (valid(token, captured)) failed(e, refresh = true) }
            finally { if (token == generation) _state.update { it.copy(loading = false) } }
        }
    }

    /** Return to list while retaining even uncheckpointed keystrokes. */
    fun back() {
        if (_state.value.working) return
        retain(); generation++; job?.cancel()
        _state.update { it.copy(content = null, draft = null, editing = false, loading = false, error = false,
            conflict = false, contextChanged = currentTarget() == null, acknowledged = null) }
        updateDrafts(); refresh()
    }

    fun edit(new: Boolean) {
        reconcileContext()
        if (_state.value.working || _state.value.loading) return
        val target = currentTarget() ?: return
        val content = _state.value.content.takeUnless { new }
        if (!new && content == null) return
        retain()
        val existing = content?.let { selected -> retained.values.firstOrNull {
            it.target.sessionId == target.sessionId && it.base?.info?.id == selected.info.id
        } }
        if (existing != null) { resumeDraft(existing.key); return }
        val text = content?.let { ArtifactDraftText(it.info.title, it.info.entry, it.files, it.info.provider) }
            ?: ArtifactDraftText(provider = _state.value.providers.firstOrNull { it.default }?.id
                ?: _state.value.providers.firstOrNull()?.id)
        val draft = ArtifactDraft(target = target, text = text, checkpoint = text.takeIf { content != null }, base = content)
        showDraft(draft)
    }

    fun resumeDraft(key: String) {
        reconcileContext()
        if (_state.value.working) return
        val draft = retained[key]?.takeIf { it.target.sessionId == _state.value.session?.id } ?: return
        retain(); showDraft(draft)
    }

    private fun showDraft(draft: ArtifactDraft) {
        generation++; job?.cancel()
        _state.update { it.copy(draft = draft, content = draft.base, editing = true, loading = false,
            contextChanged = draft.target != currentTarget(), conflict = draft.conflict,
            acknowledged = draft.acknowledgement, error = draft.uncertain, deleted = false) }
        updateDrafts()
    }

    private fun changeDraft(change: (ArtifactDraft) -> ArtifactDraft) {
        if (_state.value.working) return
        _state.update { it.copy(draft = it.draft?.let(change)) }; updateDrafts()
    }

    fun setTitle(value: String) = changeDraft { it.copy(text = it.text.copy(title = value)) }
    fun setEntry(value: String) = changeDraft { if (value in it.text.files) it.copy(text = it.text.copy(entry = value)) else it }
    fun setProvider(value: String) = changeDraft {
        if (it.base == null && _state.value.providers.any { provider -> provider.id == value })
            it.copy(text = it.text.copy(provider = value)) else it
    }
    fun selectFile(path: String) = changeDraft { if (path in it.text.files) it.copy(selectedFile = path) else it }
    fun viewFile(path: String) { if (path in _state.value.content?.files.orEmpty()) _state.update { it.copy(viewingFile = path) } }
    fun setNewFilePath(path: String) = changeDraft { it.copy(newFilePath = path) }
    fun addFile() {
        val draft = _state.value.draft ?: return
        val path = draft.newFilePath
        if (validArtifactPath(path) && path !in draft.text.files) changeDraft {
            it.copy(text = it.text.copy(files = it.text.files + (path to "")), selectedFile = path, newFilePath = "")
        }
    }
    fun putFile(path: String, text: String) {
        if (validArtifactPath(path)) changeDraft { it.copy(text = it.text.copy(files = it.text.files + (path to text))) }
    }
    fun removeFile(path: String) = changeDraft {
        val files = it.text.files - path
        it.copy(text = it.text.copy(files = files, entry = it.text.entry.takeUnless { entry -> entry == path }.orEmpty()),
            selectedFile = it.selectedFile.takeIf { selected -> selected in files } ?: files.keys.firstOrNull().orEmpty())
    }
    fun saveLocalDraft() = changeDraft { it.copy(checkpoint = it.text) }

    /** Only explicit, confirmed UI discard removes a retained draft. */
    fun discardDraft() {
        if (_state.value.working) return
        generation++; job?.cancel()
        _state.value.draft?.key?.let(retained::remove)
        _state.update { it.copy(draft = null, editing = false, content = null, contextChanged = currentTarget() == null,
            conflict = false, error = false, acknowledged = null, loading = false) }
        updateDrafts()
    }

    /** Copy locally into the current scope, preserving the source draft and its publication identity. */
    fun prepareCopy() {
        reconcileContext()
        val target = currentTarget() ?: return
        val source = _state.value.draft ?: return
        if (_state.value.working) return
        retain()
        showDraft(ArtifactDraft(target = target, text = source.text.copy(provider = null),
            selectedFile = source.selectedFile, newFilePath = source.newFilePath))
        refresh(force = true)
    }

    /** Compatibility name; this is publication, never a server-side draft save. */
    fun save() = publish()

    fun publish() {
        reconcileContext()
        val state = _state.value
        val draft = state.draft ?: return
        val captured = currentTarget() ?: return
        if (!state.editing || !draft.unpublished || !connected() || state.working || state.loading || state.contextChanged ||
            draft.target != captured || draft.conflict || draft.uncertain ||
            state.availability != FeatureAvailability.AVAILABLE) return
        val provider = draft.base?.info?.provider ?: draft.text.provider
        if (!validArtifactDraft(draft.text) || state.providers.none { it.id == provider }) {
            _state.update { it.copy(error = true) }; return
        }
        val token = ++generation
        job?.cancel()
        _state.update { it.copy(working = true, error = false, refreshError = false, acknowledged = null, deleted = false,
            draft = draft.copy(acknowledgement = null)) }
        updateDrafts()
        job = scope.launch {
            var sent = false
            try {
                gateway.requireAvailable(captured, false)
                if (!valid(token, captured)) return@launch
                draft.base?.let { base ->
                    val latest = gateway.read(captured, base.info.id)
                    if (!valid(token, captured)) return@launch
                    if (latest != base) {
                        changeConflict(draft.key)
                        return@launch
                    }
                }
                if (!valid(token, captured)) return@launch
                sent = true
                val info = gateway.publish(captured, draft.base?.info?.id, draft.text)
                check(info.id.isNotBlank() && info.provider == provider && info.entry == draft.text.entry &&
                    info.sessionId == captured.sessionId && (draft.base == null || info.id == draft.base.info.id))
                // Preserve the exact acknowledgement even when cancellation/context movement won the race.
                val latestDraft = retained[draft.key] ?: draft
                val submitted = draft.text.copy(title = info.title, entry = info.entry, provider = info.provider)
                val acknowledged = latestDraft.copy(base = ServerArtifact.Content(info, draft.text.files),
                    text = if (latestDraft.text == draft.text) submitted else latestDraft.text,
                    checkpoint = submitted,
                    acknowledgement = info, uncertain = false, conflict = false)
                retained[draft.key] = acknowledged
                if (!matches(token, captured)) {
                    if (_state.value.draft?.key == draft.key) {
                        _state.update { it.copy(draft = acknowledged, content = acknowledged.base, contextChanged = true) }
                        updateDrafts()
                    }
                    return@launch
                }
                _state.update { it.copy(draft = acknowledged, content = acknowledged.base, acknowledged = info,
                    entries = listOf(info) + it.entries.filterNot { entry -> entry.id == info.id },
                    conflict = false, error = false) }
                updateDrafts()
                if (!valid(token, captured)) return@launch
                try {
                    val content = gateway.read(captured, info.id)
                    check(content.info.id == info.id)
                    if (valid(token, captured)) {
                        // A read of newer remote files must not replace this publication's retained editor.
                        _state.update { it.copy(content = content) }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (valid(token, captured)) failed(e, refresh = true) }
            } catch (e: CancellationException) {
                if (sent && retained[draft.key]?.acknowledgement == null) markUncertain(draft)
                throw e
            } catch (e: Exception) {
                if (sent) markUncertain(draft)
                if (valid(token, captured)) failed(e)
            } finally {
                if (token == generation) _state.update { it.copy(working = false) }
            }
        }
    }

    private fun changeConflict(key: String) {
        _state.update { it.copy(conflict = true, draft = it.draft?.takeIf { draft -> draft.key == key }?.copy(conflict = true)) }
        updateDrafts()
    }

    private fun markUncertain(draft: ArtifactDraft) {
        val saved = retained[draft.key] ?: draft
        if (saved.acknowledgement != null) return
        val uncertain = saved.copy(uncertain = true)
        retained[draft.key] = uncertain
        if (_state.value.draft?.key == draft.key) _state.update { it.copy(draft = uncertain) }
        // Do not call retain(): a different active draft must not overwrite this outcome.
        _state.update { it.copy(drafts = retained.values.filter { item -> item.target.sessionId == it.session?.id }) }
    }

    fun remove(artifact: ServerArtifact) {
        reconcileContext()
        val captured = currentTarget() ?: return
        val state = _state.value
        if (!connected() || state.editing || state.working || state.loading || state.contextChanged ||
            state.availability != FeatureAvailability.AVAILABLE ||
            state.entries.none { it.id == artifact.id } && state.content?.info?.id != artifact.id) return
        val token = ++generation
        job?.cancel()
        _state.update { it.copy(working = true, error = false, refreshError = false, deleted = false) }
        job = scope.launch {
            try {
                gateway.requireAvailable(captured, false)
                if (!valid(token, captured)) return@launch
                gateway.remove(captured, artifact.id)
                if (valid(token, captured)) {
                    // Keep local drafts, but do not allow them to overwrite the deleted ID.
                    retained.replaceAll { _, draft -> if (draft.target == captured && draft.base?.info?.id == artifact.id)
                        draft.copy(conflict = true) else draft }
                    _state.update { it.copy(content = null, entries = it.entries.filterNot { entry -> entry.id == artifact.id },
                        deleted = true, acknowledged = null) }
                    updateDrafts()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (valid(token, captured)) failed(e) }
            finally { if (token == generation) { _state.update { it.copy(working = false) }; refresh() } }
        }
    }

    private fun failed(error: Exception, refresh: Boolean = false) {
        runCatching { Log.e("Artifacts", "Artifact operation failed", java.io.IOException(error.javaClass.simpleName)) }
        _state.update { it.copy(error = it.error || !refresh, refreshError = it.refreshError || refresh,
            availability = apiFailureAvailability(error) ?: it.availability) }
    }
}
