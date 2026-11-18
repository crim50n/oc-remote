package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.MessagePage
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ForkSourceCheckException
import dev.minios.ocremote.data.api.ServerAuthenticationException
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

internal data class ForkTarget(
    val serverId: String,
    val sessionId: String,
    val configurationRevision: Long,
    val locationRevision: Long,
    val directory: String,
    val workspaceId: String?,
    val sourceDirectory: String = directory,
)

internal data class ForkSource(val message: MessageWithParts, val text: String, val draft: Draft) {
    val id: String get() = message.info.id
}

/** A fork boundary is BEFORE this user prompt on both released protocols, never through it. */
internal fun forkSource(value: MessageWithParts, directory: String? = null): ForkSource? {
    val user = value.info as? Message.User ?: return null
    if (user.role != "user") return null
    val text = value.parts.filterIsInstance<Part.Text>()
        .filter { it.synthetic != true && it.ignored != true }.joinToString("\n") { it.text }
        .takeIf { it.isNotBlank() } ?: return null
    val files = value.parts.filterIsInstance<Part.File>()
    val images = files.filter { file ->
        val source = file.source as? JsonObject
        file.mime.startsWith("image/") && source?.get("text") == null && source?.get("path") == null &&
            (source?.get("uri") as? JsonPrimitive)?.contentOrNull?.startsWith("file:") != true
    }.mapNotNull { it.url }
    val mentions = files.mapNotNull { file ->
        val source = file.source as? JsonObject
        val mention = ((source?.get("text") as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull
        val path = mention?.takeIf { it.startsWith("@") }?.removePrefix("@")
            ?: (source?.get("path") as? JsonPrimitive)?.contentOrNull
            ?: (source?.get("uri") as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("file:") }
                ?.let { uri -> runCatching { java.net.URI(uri).path }.getOrNull() }
        path?.let { if (directory != null) it.removePrefix(directory.trimEnd('/') + "/") else it }
    }.filter { it.isNotBlank() }.distinct()
    // V2's shared DTO retains file source URIs but not mention offsets. Represent an unmentioned
    // file reference using the existing native @file composer rather than silently dropping it.
    val restoredText = mentions.fold(text) { restored, path ->
        if (restored.contains("@$path")) restored else "$restored\n@$path"
    }
    return ForkSource(value, text, Draft(
        text = restoredText, imageUris = images, confirmedFilePaths = mentions,
        attachmentSources = files.mapNotNull { file ->
            file.url?.takeIf { it in images }?.let { uri -> file.source?.let { uri to it } }
        }.toMap(),
        selectedAgent = user.agent, selectedVariant = user.variant,
        selectedProviderId = user.model?.providerId, selectedModelId = user.model?.modelId,
    ))
}

internal data class ForkUiState(
    val visible: Boolean = false,
    val target: ForkTarget? = null,
    val sources: List<ForkSource> = emptyList(),
    val query: String = "",
    val selectedId: String? = null,
    val loading: Boolean = false,
    val nextCursor: String? = null,
    val historyError: Boolean = false,
    val busy: Boolean = false,
    val rejected: Boolean = false,
    val uncertain: Boolean = false,
    val contextChanged: Boolean = false,
    val created: Session? = null,
    val openError: Boolean = false,
    val autoOpenPending: Boolean = false,
    val savedForks: List<Session> = emptyList(),
    val recoveryUnavailable: Boolean = false,
) {
    val matches: List<ForkSource> get() = sources.filter { it.text.contains(query, ignoreCase = true) }
    val canCreate: Boolean get() = visible && target != null && selectedId != null && !busy && !uncertain &&
        !contextChanged && !recoveryUnavailable && created == null
}

/** Owns one mutation attempt, independently of SSE/catalog delivery and Compose effect cancellation. */
internal class ForkController(
    private val scope: CoroutineScope,
    private val target: () -> ForkTarget?,
    private val connected: () -> Boolean,
    private val active: () -> Boolean,
    private val history: suspend (ForkTarget, String?) -> MessagePage,
    private val create: suspend (ForkTarget, String) -> Session,
    private val prepare: (ForkTarget, Session, Draft) -> Unit,
    private val recovery: ForkRecoveryStore = ForkRecoveryStore(),
    private val publish: (ForkTarget, Session) -> Unit = { _, _ -> },
) {
    private val _state = MutableStateFlow(ForkUiState())
    val state = _state.asStateFlow()
    private var readJob: Job? = null
    private var mutationJob: Job? = null
    private var readGeneration = 0L
    private var createdDraft: Draft? = null
    private var prepared = false
    private var opened = false
    private var recoveryJob: Job? = null
    private var boundTarget: ForkTarget? = null
    private var attempt: Long? = null
    private var retired = false
    private var historyStarted = false

    private fun bind(captured: ForkTarget) {
        if (boundTarget == captured) return
        recoveryJob?.cancel()
        boundTarget = captured
        applyRecovery(captured)
        recoveryJob = scope.launch {
            recovery.changes.collect { if (!retired) applyRecovery(captured) }
        }
    }

    private fun applyRecovery(captured: ForkTarget) {
        val saved = recovery.get(captured) ?: return
        if (_state.value.target != captured) return
        createdDraft = saved.source?.draft
        prepared = saved.prepared
        val state = _state.value
        _state.value = state.copy(query = saved.query, selectedId = saved.source?.id,
            sources = (state.sources + listOfNotNull(saved.source)).distinctBy { it.id },
            busy = saved.pending, uncertain = saved.uncertain, rejected = saved.rejected,
            created = saved.created, savedForks = saved.acknowledged)
    }

    private fun rememberSelection(): Boolean {
        val state = _state.value
        if (state.contextChanged) return true
        val captured = state.target ?: return true
        return recovery.remember(captured, state.query, state.sources.firstOrNull { it.id == state.selectedId })
    }

    /** Called synchronously when the source entry is destroyed, even before its coroutine can start/catch. */
    fun retainForNavigation() {
        if (retired) return
        rememberSelection()
        retired = true
        val captured = boundTarget
        val token = attempt
        if (captured != null && token != null) recovery.uncertain(captured, token)
        close()
        recoveryJob?.cancel()
    }

    fun open() {
        if (retired) return
        val current = target()
        if (current != null && recovery.get(current)?.opened == true) recovery.nextChoice(current)
        if (opened) {
            _state.value = ForkUiState()
            prepared = false
            opened = false
            createdDraft = null
            historyStarted = false
        }
        val old = _state.value
        // Closing/reopening must not turn an acknowledgement or uncertain outcome into another POST.
        if (old.busy || old.created != null || old.uncertain) {
            _state.value = old.copy(visible = true)
            contextChanged()
            return
        }
        if (old.target == current && old.sources.isNotEmpty() && !old.contextChanged) {
            _state.value = old.copy(visible = true)
        } else {
            historyStarted = false
            _state.value = ForkUiState(visible = true, target = current, contextChanged = current == null)
        }
        if (current != null) {
            bind(current)
            applyRecovery(current)
        }
        if (!historyStarted && _state.value.created == null && !_state.value.uncertain && !_state.value.busy) loadOlder()
    }

    fun close() {
        if (!retired) rememberSelection()
        readGeneration++
        readJob?.cancel()
        _state.value = _state.value.copy(visible = false, loading = false, autoOpenPending = false)
        // An already dispatched POST continues; its acknowledged ID stays available on reopen.
    }

    fun setQuery(value: String) {
        val state = _state.value
        val selected = state.selectedId?.takeIf { id -> state.sources.any { it.id == id && it.text.contains(value, ignoreCase = true) } }
        _state.value = state.copy(query = value, selectedId = selected, recoveryUnavailable = false)
        rememberSelection()
    }
    fun select(id: String) {
        val state = _state.value
        if (!state.busy && state.created == null && !state.uncertain && state.sources.any { it.id == id }) {
            _state.value = state.copy(selectedId = id, rejected = false, recoveryUnavailable = false)
            rememberSelection()
        }
    }

    fun contextChanged() {
        val state = _state.value
        if (state.target != null && target() != state.target) {
            readGeneration++
            readJob?.cancel()
            _state.value = state.copy(contextChanged = true, sources = emptyList(), loading = false,
                nextCursor = null, autoOpenPending = false)
        }
    }

    fun loadOlder() {
        val state = _state.value
        val captured = state.target ?: return
        if (!state.visible || state.loading || state.busy || state.contextChanged || state.created != null || !connected()) return
        if (historyStarted && state.nextCursor == null) return
        if (target() != captured) { contextChanged(); return }
        val cursor = state.nextCursor
        val generation = ++readGeneration
        _state.value = state.copy(loading = true, historyError = false)
        readJob = scope.launch {
            try {
                val page = history(captured, cursor)
                if (generation != readGeneration || target() != captured) { contextChanged(); return@launch }
                val sources = page.messages.filter { it.info.sessionId == captured.sessionId }
                    .mapNotNull { forkSource(it, captured.directory) }
                historyStarted = true
                _state.value = _state.value.copy(
                    sources = (_state.value.sources + sources).distinctBy { it.id }
                        .sortedWith(compareByDescending<ForkSource> { it.message.info.time.created }.thenByDescending { it.id }),
                    nextCursor = page.nextCursor?.takeUnless { it == cursor }, loading = false,
                )
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.e("ForkController", "Cannot load fork source history", e)
                if (generation == readGeneration && target() == captured) {
                    _state.value = _state.value.copy(loading = false, historyError = true)
                }
            } finally {
                if (generation == readGeneration) _state.value = _state.value.copy(loading = false)
            }
        }
    }

    fun submit() {
        val state = _state.value
        if (retired || !state.canCreate || !connected() || !active() || mutationJob?.isActive == true) return
        val captured = state.target ?: return
        if (target() != captured) { contextChanged(); return }
        val source = state.sources.firstOrNull { it.id == state.selectedId } ?: return
        val token = recovery.reserve(captured, state.query, source)
        if (token == null) {
            applyRecovery(captured)
            if (!_state.value.busy && !_state.value.uncertain && _state.value.created == null) {
                _state.value = _state.value.copy(recoveryUnavailable = true)
            }
            return
        }
        attempt = token
        _state.value = state.copy(busy = true, rejected = false, historyError = false)
        mutationJob = scope.launch {
            try {
                val session = create(captured, source.id)
                recovery.acknowledge(captured, token, session)
                if (retired) return@launch
                createdDraft = source.draft
                // Record acknowledgement BEFORE publication/draft/navigation, including stale completions.
                _state.value = _state.value.copy(created = session, busy = false,
                    autoOpenPending = _state.value.visible && active() && target() == captured)
                if (target() == captured) prepareCreated() else contextChanged()
            } catch (e: CancellationException) {
                recovery.uncertain(captured, token)
                if (_state.value.created == null) _state.value = _state.value.copy(busy = false, uncertain = true)
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.e("ForkController", "Fork request did not complete", e)
                // Only explicit client rejection proves that no fork was accepted. 5xx/parse/I/O are uncertain.
                val rejected = e is ForkSourceCheckException || e is ServerAuthenticationException || e is OpenCodeHttpException &&
                    e.statusCode in setOf(400, 401, 403, 404, 409, 422)
                if (rejected) recovery.reject(captured, token) else recovery.uncertain(captured, token)
                if (retired) return@launch
                _state.value = _state.value.copy(busy = false, rejected = rejected, uncertain = !rejected)
                contextChanged()
            }
        }
        mutationJob?.invokeOnCompletion { cause ->
            if (cause is CancellationException) recovery.uncertain(captured, token)
        }
    }

    private fun prepareCreated(): Boolean {
        val state = _state.value
        val captured = state.target ?: return false
        val session = state.created ?: return false
        if (target() != captured || state.contextChanged) return false
        return try {
            publish(captured, session)
            if (!prepared) {
                prepare(captured, session, createdDraft ?: return false)
                prepared = true
                recovery.prepared(captured, session.id)
            }
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("ForkController", "Cannot prepare acknowledged fork", e)
            _state.value = _state.value.copy(openError = true, autoOpenPending = false)
            false
        }
    }

    /** Navigation failure retries only opening the saved ID, never creation. */
    fun openCreated(navigate: (String) -> Boolean) {
        _state.value = _state.value.copy(autoOpenPending = false)
        if (retired || !_state.value.visible || !active() || !prepareCreated()) return
        val state = _state.value
        if (target() != state.target || state.contextChanged) { contextChanged(); return }
        val session = state.created ?: return
        try {
            if (navigate(session.id)) {
                opened = true
                state.target?.let { recovery.opened(it, session.id) }
                _state.value = _state.value.copy(visible = false, openError = false)
            } else _state.value = _state.value.copy(openError = true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("ForkController", "Cannot open acknowledged fork", e)
            _state.value = _state.value.copy(openError = true)
        }
    }

    fun openSaved(id: String, navigate: (String) -> Boolean) {
        val state = _state.value
        if (retired || !state.visible || !active() || target() != state.target || state.contextChanged ||
            state.savedForks.none { it.id == id }) return
        try {
            val saved = state.savedForks.first { it.id == id }
            publish(state.target ?: return, saved)
            if (navigate(id)) _state.value = _state.value.copy(visible = false, openError = false)
            else _state.value = _state.value.copy(openError = true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("ForkController", "Cannot open saved fork", e)
            _state.value = _state.value.copy(openError = true)
        }
    }
}
