package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.ServerSchedule
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import java.time.Clock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

data class ScheduleTarget(val sessionId: String, val directory: String?, val workspaceId: String?,
    val configurationRevision: Long, val locationRevision: Long)

enum class ScheduleAcknowledgement { CREATED, PAUSED, RESUMED, DELETED }

data class ScheduleUiState(
    val visible: Boolean = false,
    val session: Session? = null,
    val target: ScheduleTarget? = null,
    val entries: List<ServerSchedule> = emptyList(),
    val loading: Boolean = false,
    val working: Boolean = false,
    val error: Boolean = false,
    val refreshError: Boolean = false,
    val availability: FeatureAvailability? = null,
    val editing: Boolean = false,
    val draft: ScheduleDraft? = null,
    val draftTarget: ScheduleTarget? = null,
    val contextChanged: Boolean = false,
    val acknowledgement: ScheduleAcknowledgement? = null,
    val validation: ScheduleValidation = ScheduleValidation(),
    val submitted: Boolean = false,
)

/** Small schedule-only seam for deterministic controller tests. */
internal interface ScheduleGateway {
    suspend fun requireAvailable(session: Session, force: Boolean)
    suspend fun list(sessionId: String): List<ServerSchedule>
    suspend fun create(sessionId: String, request: JsonObject): ServerSchedule
    suspend fun pause(id: String, pause: Boolean): ServerSchedule
    suspend fun remove(id: String)
}

class ScheduleManager internal constructor(
    private val scope: CoroutineScope,
    private val gateway: ScheduleGateway,
    private val connected: () -> Boolean,
    private val json: Json,
    private val sessions: StateFlow<List<Session>>? = null,
    private val configurationRevision: () -> Long = { 0L },
    private val locationRevision: (String) -> Long = { 0L },
    revisionChanges: Flow<Unit> = emptyFlow(),
    private val clock: Clock = Clock.systemDefaultZone(),
    private val canOpen: () -> Boolean = { false },
) {
    constructor(scope: CoroutineScope, api: OpenCodeApi, conn: ServerConnection,
        connected: () -> Boolean, json: Json, sessions: StateFlow<List<Session>>? = null,
        configurationRevision: () -> Long = { 0L }, locationRevision: (String) -> Long = { 0L },
        revisionChanges: Flow<Unit> = emptyFlow(), clock: Clock = Clock.systemDefaultZone(),
        canOpen: () -> Boolean = { false },
    ) : this(scope, object : ScheduleGateway {
        override suspend fun requireAvailable(session: Session, force: Boolean) {
            api.requireFeature(conn, ApiFeature.SCHEDULES, session.directory, force)
        }
        override suspend fun list(sessionId: String) = api.schedules(conn, sessionId)
        override suspend fun create(sessionId: String, request: JsonObject) = api.createSchedule(conn, sessionId, request)
        override suspend fun pause(id: String, pause: Boolean) = api.updateSchedule(conn, id, pause)
        override suspend fun remove(id: String) = api.removeSchedule(conn, id)
    }, connected, json, sessions, configurationRevision, locationRevision, revisionChanges, clock, canOpen)

    private val _state = MutableStateFlow(ScheduleUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var poll: Job? = null
    private var generation = 0L
    private var foreground = false
    private var acceptedTarget: ScheduleTarget? = null
    private val retained = mutableMapOf<String, ScheduleUiState>()

    init {
        sessions?.let { scope.launch { it.collect { reconcileContext() } } }
        scope.launch { revisionChanges.collect { reconcileContext() } }
    }

    private fun target(session: Session) = ScheduleTarget(session.id, session.directory, session.workspaceId,
        configurationRevision(), locationRevision(session.id))

    private fun currentSession(): Session? = _state.value.session?.let { previous ->
        if (sessions == null) previous else sessions.value.firstOrNull { it.id == previous.id }
    }

    private fun reconcileContext() {
        val previous = _state.value.session ?: return
        val current = currentSession()
        val next = current?.let(::target)
        if (next == acceptedTarget) return
        generation++
        job?.cancel()
        acceptedTarget = next
        _state.update { it.copy(session = current ?: previous, target = next, entries = emptyList(), loading = false,
            working = false, contextChanged = it.draft != null || current == null,
            availability = null, acknowledgement = null, error = it.error || it.working) }
    }

    private fun valid(token: Long, captured: ScheduleTarget): Boolean {
        reconcileContext()
        return token == generation && connected() && currentSession()?.let(::target) == captured
    }

    fun open(session: Session) {
        if (!canOpen() && (!_state.value.visible || _state.value.session?.id != session.id)) return
        if (_state.value.session?.id != session.id) {
            _state.value.session?.id?.let { retained[it] = _state.value.copy(working = false, loading = false,
                error = _state.value.error || _state.value.working) }
            generation++; job?.cancel()
            _state.value = retained.remove(session.id)?.copy(visible = true, session = session)
                ?: ScheduleUiState(visible = true, session = session, target = target(session))
            acceptedTarget = _state.value.target ?: target(session)
        } else _state.update { it.copy(visible = true, session = session) }
        reconcileContext()
        refresh()
    }

    fun close() { _state.update { it.copy(visible = false) }; poll?.cancel() }

    fun edit() {
        reconcileContext()
        if (_state.value.working) return
        val session = currentSession() ?: return
        _state.update { it.copy(editing = true, draft = it.draft ?: ScheduleDraft.initial(clock),
            draftTarget = it.draftTarget ?: target(session), submitted = false) }
        validateDraft()
    }

    /** Leave the editor without discarding. Only discardDraft clears unsent input. */
    fun keepDraft() { _state.update { it.copy(editing = false) } }
    fun discardDraft() {
        if (_state.value.working) return
        _state.update { it.copy(draft = null, draftTarget = null, editing = false, contextChanged = false,
            submitted = false, validation = ScheduleValidation(), error = false) }
    }

    fun updateDraft(update: (ScheduleDraft) -> ScheduleDraft) {
        if (_state.value.working) return
        _state.update { it.copy(draft = it.draft?.let(update)) }
        validateDraft()
    }

    fun validateDraft(): ScheduleValidation {
        val result = _state.value.draft?.let { validateSchedule(it, json, clock) } ?: ScheduleValidation()
        _state.update { it.copy(validation = result) }
        return result
    }

    /** Explicit re-targeting after a move/configuration change. Does not submit anything. */
    fun prepareCopy() {
        reconcileContext()
        val session = currentSession() ?: return
        if (_state.value.working || _state.value.draft == null) return
        _state.update { it.copy(draftTarget = target(session), contextChanged = false, error = false,
            acknowledgement = null, submitted = false) }
        refresh(force = true)
    }

    fun setForeground(value: Boolean) {
        foreground = value; poll?.cancel()
        if (value) poll = scope.launch {
            while (foreground && _state.value.visible) {
                reconcileContext(); validateDraft(); refresh(); delay(5000)
            }
        }
    }

    fun refresh(force: Boolean = false) {
        reconcileContext()
        val session = currentSession() ?: return
        val state = _state.value
        if (!connected() || state.loading || state.working) return
        val captured = target(session)
        val token = ++generation
        _state.update { it.copy(loading = true) }
        job = scope.launch {
            try {
                gateway.requireAvailable(session, force)
                if (!valid(token, captured)) return@launch
                val entries = gateway.list(session.id)
                if (valid(token, captured)) _state.update { it.copy(entries = entries, refreshError = false,
                    availability = FeatureAvailability.AVAILABLE) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (valid(token, captured)) failed(e, refresh = true) }
            finally { if (token == generation) _state.update { it.copy(loading = false) } }
        }
    }

    fun submit() {
        reconcileContext()
        val validation = validateDraft()
        _state.update { it.copy(submitted = true) }
        val state = _state.value
        val request = validation.request ?: return
        val session = currentSession() ?: return
        if (state.draftTarget != target(session) || state.contextChanged) return
        mutate(ScheduleAcknowledgement.CREATED, { gateway.create(session.id, request) }) { current, result ->
            current.copy(entries = current.entries + requireNotNull(result), draft = null, draftTarget = null,
                editing = false, submitted = false, validation = ScheduleValidation())
        }
    }

    fun pause(schedule: ServerSchedule) {
        reconcileContext()
        if (_state.value.entries.none { it == schedule } || schedule.status !in setOf("active", "paused")) return
        val pause = schedule.status == "active"
        mutate(if (pause) ScheduleAcknowledgement.PAUSED else ScheduleAcknowledgement.RESUMED,
            { gateway.pause(schedule.id, pause) }) { current, result ->
            current.copy(entries = current.entries.map { entry -> if (entry.id == schedule.id) requireNotNull(result) else entry })
        }
    }

    fun remove(schedule: ServerSchedule) {
        reconcileContext()
        if (_state.value.entries.none { it == schedule }) return
        mutate(ScheduleAcknowledgement.DELETED, { gateway.remove(schedule.id); null }) { current, _ ->
            current.copy(entries = current.entries.filterNot { entry -> entry.id == schedule.id })
        }
    }

    private fun mutate(ack: ScheduleAcknowledgement, operation: suspend () -> ServerSchedule?,
        publish: (ScheduleUiState, ServerSchedule?) -> ScheduleUiState) {
        val session = currentSession() ?: return
        if (!connected() || _state.value.working || _state.value.contextChanged ||
            _state.value.availability != FeatureAvailability.AVAILABLE) return
        val captured = target(session)
        val token = ++generation
        job?.cancel()
        _state.update { it.copy(working = true, loading = false, error = false, acknowledgement = null) }
        job = scope.launch {
            var refresh = false
            try {
                gateway.requireAvailable(session, false)
                if (!valid(token, captured)) return@launch
                val result = operation()
                if (!valid(token, captured)) {
                    if (token == generation) _state.update { it.copy(error = true) }
                    return@launch
                }
                _state.update { publish(it, result).copy(acknowledgement = ack) }
                refresh = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (valid(token, captured)) {
                    failed(e, refresh = false)
                    refresh = apiFailureAvailability(e) == FeatureAvailability.RESOURCE_NOT_FOUND
                } else if (token == generation) _state.update { it.copy(error = true) }
            } finally {
                if (token == generation) {
                    _state.update { it.copy(working = false) }
                    if (refresh) refresh()
                }
            }
        }
    }

    private fun failed(error: Exception, refresh: Boolean) {
        Log.e("Schedules", "Schedule operation failed", java.io.IOException(error.javaClass.simpleName))
        _state.update { it.copy(error = it.error || !refresh, refreshError = it.refreshError || refresh,
            availability = apiFailureAvailability(error) ?: it.availability) }
    }
}
