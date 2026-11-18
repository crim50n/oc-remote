package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.ServerShellJob
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionDetails
import dev.minios.ocremote.domain.model.SessionStatistics
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

enum class SessionDetailsPanel { OVERVIEW, INSTRUCTIONS, REFERENCES, CONTEXT, GOAL, JOBS, STATISTICS }
enum class DetailsAcknowledgement { INSTRUCTION_SAVED, INSTRUCTION_REMOVED, JOB_CREATED, JOB_REMOVED }

data class SessionDetailsUiState(
    val visible: Boolean = false,
    val session: Session? = null,
    val serverLabel: String = "",
    val target: SessionDetailsTarget? = null,
    val panel: SessionDetailsPanel = SessionDetailsPanel.OVERVIEW,
    val instructions: List<SessionDetails.Instruction> = emptyList(),
    val references: List<SessionDetails.Reference> = emptyList(),
    val context: List<MessageWithParts> = emptyList(),
    val selectedContextId: String? = null,
    val goal: SessionDetails.Goal? = null,
    val jobs: List<ServerShellJob> = emptyList(),
    val selectedJob: ServerShellJob? = null,
    val jobMissing: Boolean = false,
    val jobOutput: ServerShellJob.Output? = null,
    val jobOutputStart: Long = 0,
    val jobPage: Int = 0,
    val statistics: SessionStatistics? = null,
    val statisticsDraft: DetailsStatisticsDraft = DetailsStatisticsDraft(),
    val statisticsApplied: DetailsStatisticsDraft? = null,
    val statisticsInvalid: Boolean = false,
    val instructionDraft: InstructionDraft? = null,
    val instructionTarget: SessionDetailsTarget? = null,
    val instructionIssue: InstructionIssue? = null,
    val editing: Boolean = false,
    val command: String = "",
    val commandTarget: SessionDetailsTarget? = null,
    val commandUncertain: Boolean = false,
    val creatingJob: Boolean = false,
    val recoveryFull: Boolean = false,
    val loading: Boolean = false,
    val working: Boolean = false,
    val error: Boolean = false,
    val refreshError: Boolean = false,
    val mutationUncertain: Boolean = false,
    val acknowledgement: DetailsAcknowledgement? = null,
    val availability: FeatureAvailability? = null,
) {
    val instructionContextChanged get() = instructionDraft != null && instructionTarget != target
    val commandContextChanged get() = (command.isNotEmpty() || commandUncertain) && commandTarget != target
    val jobsContextAvailable get() = target?.directory?.isNotBlank() == true
}

/** Details-only test seam; the shared REST facade remains unchanged. */
internal interface SessionDetailsGateway {
    suspend fun instructions(session: Session): List<SessionDetails.Instruction>
    suspend fun references(session: Session): List<SessionDetails.Reference>
    suspend fun context(session: Session): List<MessageWithParts>
    suspend fun goal(session: Session): SessionDetails.Goal?
    suspend fun statistics(from: Long?, to: Long?, project: String?, timezone: String): SessionStatistics
    suspend fun put(session: Session, key: String, value: JsonElement)
    suspend fun remove(session: Session, key: String)
    suspend fun jobs(session: Session): List<ServerShellJob>
    suspend fun job(session: Session, id: String): ServerShellJob
    suspend fun output(session: Session, id: String, cursor: Long): ServerShellJob.Output
    suspend fun createJob(session: Session, command: String): ServerShellJob
    suspend fun removeJob(session: Session, id: String)
}

class SessionDetailsManager internal constructor(
    private val scope: CoroutineScope,
    private val gateway: SessionDetailsGateway,
    private val connected: () -> Boolean,
    private val json: Json,
    changes: Flow<String?>,
    private val sessions: StateFlow<List<Session>>,
    private val configurationRevision: () -> Long = { 0L },
    private val locationRevision: (String) -> Long = { 0L },
    revisionChanges: Flow<Unit> = emptyFlow(),
    private val serverId: String = "",
    private val serverLabel: String = "",
    private val drafts: SessionDetailsDraftStore = SessionDetailsDraftStore(),
    private val canOpen: () -> Boolean = { false },
) {
    constructor(scope: CoroutineScope, api: OpenCodeApi, conn: ServerConnection, connected: () -> Boolean,
        json: Json, changes: Flow<String?>, sessions: StateFlow<List<Session>>,
        configurationRevision: () -> Long = { 0L }, locationRevision: (String) -> Long = { 0L },
        revisionChanges: Flow<Unit> = emptyFlow(), serverId: String = "",
        drafts: SessionDetailsDraftStore = SessionDetailsDraftStore.process,
        canOpen: () -> Boolean = { false },
    ) : this(scope, object : SessionDetailsGateway {
        override suspend fun instructions(session: Session) = api.instructions(conn, session.id)
        override suspend fun references(session: Session) = api.references(conn, session.directory)
        override suspend fun context(session: Session) = api.sessionContext(conn, session.id)
        override suspend fun goal(session: Session) = api.sessionGoal(conn, session.id, session.directory)
        override suspend fun statistics(from: Long?, to: Long?, project: String?, timezone: String) =
            api.sessionStatistics(conn, from, to, project, timezone)
        override suspend fun put(session: Session, key: String, value: JsonElement) = api.putInstruction(conn, session.id, key, value)
        override suspend fun remove(session: Session, key: String) = api.removeInstruction(conn, session.id, key)
        override suspend fun jobs(session: Session) = api.shellJobs(conn, session.directory)
        override suspend fun job(session: Session, id: String) = api.shellJob(conn, session.directory, id)
        override suspend fun output(session: Session, id: String, cursor: Long) = api.shellOutput(conn, session.directory, id, cursor)
        override suspend fun createJob(session: Session, command: String) = api.createShellJob(conn, session.directory, session.id, command)
        override suspend fun removeJob(session: Session, id: String) = api.removeShellJob(conn, session.directory, id)
    }, connected, json, changes, sessions, configurationRevision, locationRevision, revisionChanges,
        serverId, detailsServerLabel(conn.baseUrl), if (serverId.isBlank()) SessionDetailsDraftStore() else drafts, canOpen)

    private val _state = MutableStateFlow(SessionDetailsUiState(serverLabel = serverLabel))
    val state = _state.asStateFlow()
    private var request: Job? = null
    private var poll: Job? = null
    private var foreground = false
    private var generation = 0L
    private val jobStarts = mutableListOf(0L)
    private var appliedStatistics = DetailsStatisticsDraft()

    init {
        scope.launch { sessions.collect { reconcileContext() } }
        scope.launch { revisionChanges.collect { reconcileContext() } }
        scope.launch { changes.collect { id ->
            if (foreground && _state.value.visible && (id == null || id == _state.value.session?.id)) refresh()
        } }
    }

    private fun target(session: Session) = SessionDetailsTarget(session.id, session.directory, session.workspaceId,
        configurationRevision(), locationRevision(session.id))

    private fun currentSession() = _state.value.session?.id?.let { id -> sessions.value.firstOrNull { it.id == id } }

    private fun reconcileContext() {
        val state = _state.value
        if (state.session == null) return
        val current = currentSession()
        val next = current?.let(::target)
        if (next == state.target) return
        generation++
        request?.cancel()
        jobStarts.clear(); jobStarts.add(0L)
        // Preserve drafts and their ORIGINAL targets. A -> B -> A is blocked by monotonic revisions.
        _state.update { SessionDetailsUiState(visible = it.visible, session = current ?: it.session,
            serverLabel = serverLabel, target = next, panel = it.panel,
            instructionDraft = it.instructionDraft, instructionTarget = it.instructionTarget, editing = it.editing,
            command = it.command, commandTarget = it.commandTarget, commandUncertain = it.commandUncertain,
            creatingJob = it.creatingJob, statisticsDraft = it.statisticsDraft,
            mutationUncertain = it.mutationUncertain || it.working) }
        retain()
    }

    private fun validTarget(token: Long, captured: SessionDetailsTarget): Boolean {
        reconcileContext()
        return token == generation && currentSession()?.let(::target) == captured
    }

    private fun valid(token: Long, captured: SessionDetailsTarget): Boolean = validTarget(token, captured) && connected()

    fun open(session: Session) { openAt(session, SessionDetailsPanel.OVERVIEW) }
    fun openJobs(session: Session) { openAt(session, SessionDetailsPanel.JOBS) }

    private fun openAt(session: Session, panel: SessionDetailsPanel) {
        if (!canOpen() && (!_state.value.visible || _state.value.session?.id != session.id)) return
        if (_state.value.working) {
            if (_state.value.session?.id == session.id) _state.update { it.copy(visible = true) }
            startPolling()
            return
        }
        if (_state.value.session?.id != session.id) {
            generation++; request?.cancel()
            val saved = drafts.read(serverId, session.id)
            _state.value = SessionDetailsUiState(session = session, target = target(session), serverLabel = serverLabel,
                instructionDraft = saved?.instruction, instructionTarget = saved?.instructionTarget,
                command = saved?.command.orEmpty(), commandTarget = saved?.commandTarget,
                commandUncertain = saved?.commandUncertain == true,
                statisticsDraft = saved?.statistics ?: DetailsStatisticsDraft(project = session.projectId))
            appliedStatistics = DetailsStatisticsDraft(project = session.projectId)
            jobStarts.clear(); jobStarts.add(0L)
        }
        if (_state.value.panel != panel) {
            generation++; request?.cancel()
            _state.update { it.copy(loading = false, availability = null, refreshError = false) }
        }
        _state.update { it.copy(visible = true, panel = panel) }
        reconcileContext()
        refresh()
        startPolling()
    }

    fun close() { _state.update { it.copy(visible = false) }; poll?.cancel(); retain() }
    fun setForeground(value: Boolean) { foreground = value; startPolling() }
    private fun startPolling() {
        poll?.cancel()
        if (foreground && _state.value.visible) poll = scope.launch {
            while (foreground && _state.value.visible) {
                reconcileContext()
                if (_state.value.panel in setOf(SessionDetailsPanel.GOAL, SessionDetailsPanel.JOBS)) refresh()
                delay(5000)
            }
        }
    }

    fun setPanel(panel: SessionDetailsPanel) {
        if (_state.value.working) return
        generation++; request?.cancel()
        _state.update { it.copy(panel = panel, loading = false, refreshError = false, availability = null) }
        refresh()
    }

    fun selectContext(id: String?) {
        reconcileContext()
        if (id != null && _state.value.context.none { it.info.id == id }) return
        _state.update { it.copy(selectedContextId = id) }
    }

    fun refresh(force: Boolean = false) {
        reconcileContext()
        val state = _state.value
        val session = currentSession() ?: return
        val captured = state.target ?: return
        if (!connected() || state.loading || state.working || state.panel == SessionDetailsPanel.OVERVIEW) return
        if (state.panel == SessionDetailsPanel.JOBS && !state.jobsContextAvailable) return
        val token = ++generation
        _state.update { it.copy(loading = true, refreshError = false) }
        request = scope.launch {
            try {
                // Merge into current state, never a pre-request copy containing older editor text.
                val update: (SessionDetailsUiState) -> SessionDetailsUiState = when (state.panel) {
                    SessionDetailsPanel.INSTRUCTIONS -> gateway.instructions(session).let { entries -> { current: SessionDetailsUiState -> current.copy(instructions = entries) } }
                    SessionDetailsPanel.REFERENCES -> gateway.references(session).let { entries -> { current: SessionDetailsUiState -> current.copy(references = entries) } }
                    SessionDetailsPanel.CONTEXT -> gateway.context(session).let { entries -> { current: SessionDetailsUiState ->
                        current.copy(context = entries, selectedContextId = current.selectedContextId?.takeIf { id -> entries.any { entry -> entry.info.id == id } })
                    } }
                    SessionDetailsPanel.GOAL -> gateway.goal(session).let { goal -> { current: SessionDetailsUiState -> current.copy(goal = goal) } }
                    SessionDetailsPanel.STATISTICS -> {
                        val filters = appliedStatistics
                        val range = statisticsRange(filters.from, filters.to, filters.timezone)
                        val stats = gateway.statistics(range.first, range.second, filters.project.ifBlank { null }, filters.timezone)
                        val apply: (SessionDetailsUiState) -> SessionDetailsUiState = { it.copy(statistics = stats, statisticsApplied = filters) }
                        apply
                    }
                    SessionDetailsPanel.JOBS -> loadJobs(state, session, token, captured)
                    SessionDetailsPanel.OVERVIEW -> { it -> it }
                }
                currentCoroutineContext().ensureActive()
                if (valid(token, captured)) _state.update { update(it).copy(refreshError = false, availability = FeatureAvailability.AVAILABLE) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (valid(token, captured)) failed(e, refresh = true) }
            finally { if (token == generation) _state.update { it.copy(loading = false) } }
        }
    }

    private suspend fun loadJobs(state: SessionDetailsUiState, session: Session, token: Long,
        captured: SessionDetailsTarget): (SessionDetailsUiState) -> SessionDetailsUiState {
        if (session.directory.isBlank() || !valid(token, captured)) throw CancellationException()
        val running = gateway.jobs(session)
        currentCoroutineContext().ensureActive()
        if (!valid(token, captured)) throw CancellationException()
        val known = mutableListOf<ServerShellJob>()
        var selected: ServerShellJob? = null
        var missing = false
        // GET retains known completed jobs even though LIST intentionally returns running jobs only.
        val watched = (listOfNotNull(state.selectedJob) + state.jobs).distinctBy { it.id }.take(25)
        for (old in watched) {
            val entry = running.firstOrNull { it.id == old.id } ?: try { gateway.job(session, old.id) }
            catch (e: OpenCodeHttpException) { if (e.statusCode == 404) null else throw e }
            currentCoroutineContext().ensureActive()
            if (!valid(token, captured)) throw CancellationException()
            if (old.id == state.selectedJob?.id) { selected = entry; missing = entry == null }
            if (entry != null) known += entry
        }
        // Always read selected status authoritatively, including commands still in LIST.
        if (selected != null) {
            selected = try { gateway.job(session, selected.id) }
            catch (e: OpenCodeHttpException) { if (e.statusCode == 404) null else throw e }
            missing = selected == null
        }
        currentCoroutineContext().ensureActive()
        if (!valid(token, captured)) throw CancellationException()
        val output = selected?.let {
            try { gateway.output(session, it.id, jobStarts[state.jobPage]) }
            catch (e: OpenCodeHttpException) {
                if (e.statusCode != 404) throw e
                missing = true
                null
            }
        }
        val entries = (running + known).distinctBy { it.id }
            .filterNot { missing && it.id == state.selectedJob?.id }
            .map { entry -> selected?.takeIf { it.id == entry.id } ?: entry }
        return { it.copy(jobs = entries, selectedJob = selected ?: state.selectedJob,
            jobMissing = missing, jobOutput = output, jobOutputStart = jobStarts[state.jobPage]) }
    }

    private fun retain(next: SessionDetailsUiState = _state.value): Boolean {
        val id = next.session?.id ?: return true
        val stats = next.statisticsDraft.takeUnless { it == DetailsStatisticsDraft(project = next.session?.projectId.orEmpty()) }
        val saved = drafts.save(serverId, id, SessionDetailsDraftStore.Drafts(next.instructionDraft,
            next.instructionTarget, next.command, next.commandTarget, next.commandUncertain, stats))
        _state.update { it.copy(recoveryFull = !saved) }
        return saved
    }

    fun editInstruction(entry: SessionDetails.Instruction? = null) {
        reconcileContext()
        if (_state.value.working || _state.value.target == null) return
        val state = _state.value
        // An existing draft must be continued or explicitly discarded, never replaced by another row.
        val next = state.copy(editing = true, instructionDraft = state.instructionDraft ?: entry?.let(::instructionDraft) ?: InstructionDraft(),
            instructionTarget = state.instructionTarget ?: state.target, instructionIssue = null)
        if (retain(next)) _state.value = next.copy(recoveryFull = false)
    }

    fun keepInstructionDraft() { _state.update { it.copy(editing = false) } }
    fun discardInstructionDraft() {
        if (_state.value.working) return
        _state.update { it.copy(instructionDraft = null, instructionTarget = null, instructionIssue = null, editing = false) }
        retain()
    }
    fun updateInstructionDraft(update: (InstructionDraft) -> InstructionDraft) {
        if (_state.value.working) return
        val next = _state.value.copy(instructionDraft = _state.value.instructionDraft?.let(update), instructionIssue = null)
        if (retain(next)) _state.value = next.copy(recoveryFull = false)
    }
    fun useAdvancedInstruction(advanced: Boolean) {
        val draft = _state.value.instructionDraft ?: return
        if (advanced == draft.advanced) return
        if (advanced) updateInstructionDraft { it.copy(advanced = true, jsonText = JsonPrimitive(it.text).toString()) }
        else {
            val value = validateInstructionValue(draft, json)
            val text = (value.value as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            if (text == null) { _state.update { it.copy(instructionIssue = value.issue ?: InstructionIssue.JSON) }; return }
            updateInstructionDraft { it.copy(advanced = false, text = text) }
        }
    }
    fun prepareInstructionCopy() {
        reconcileContext()
        if (_state.value.working || _state.value.target == null) return
        _state.update { it.copy(instructionTarget = it.target) }; retain()
    }
    fun saveInstruction(onSuccess: () -> Unit = {}) {
        reconcileContext()
        val state = _state.value
        val draft = state.instructionDraft ?: return
        val validation = validateInstruction(draft, json)
        _state.update { it.copy(instructionIssue = validation.issue) }
        val value = validation.value ?: return
        if (state.instructionContextChanged) return
        mutate(DetailsAcknowledgement.INSTRUCTION_SAVED, { gateway.put(it, draft.key, value); null }, { current, _ ->
            current.copy(instructions = current.instructions.filterNot { it.key == draft.key } + SessionDetails.Instruction(draft.key, value),
                instructionDraft = null, instructionTarget = null, editing = false)
        }, onSuccess)
    }
    /** Compatibility for coordinator call sites; value remains advanced JSON. */
    fun put(key: String, value: String, onSuccess: () -> Unit) {
        editInstruction()
        updateInstructionDraft { it.copy(key = key, advanced = true, jsonText = value) }
        saveInstruction(onSuccess)
    }
    fun remove(instruction: SessionDetails.Instruction, expectedTarget: SessionDetailsTarget? = _state.value.target) {
        reconcileContext()
        if (expectedTarget != _state.value.target || _state.value.instructions.none { it == instruction }) return
        mutate(DetailsAcknowledgement.INSTRUCTION_REMOVED, { gateway.remove(it, instruction.key); null }, { current, _ ->
            current.copy(instructions = current.instructions.filterNot { it.key == instruction.key })
        })
    }

    fun selectJob(selected: ServerShellJob?) {
        reconcileContext()
        if (selected != null && !_state.value.jobsContextAvailable) return
        if (_state.value.working || selected != null && _state.value.jobs.none { it.id == selected.id }) return
        generation++; request?.cancel(); jobStarts.clear(); jobStarts.add(0L)
        _state.update { it.copy(selectedJob = selected, jobOutput = null, jobPage = 0, loading = false, jobMissing = false, creatingJob = false) }
        refresh()
    }
    fun nextJobOutput() {
        reconcileContext()
        val state = _state.value
        if (!state.jobsContextAvailable) return
        val output = state.jobOutput ?: return
        if (state.loading || state.working || output.cursor >= output.size || output.cursor <= jobStarts[state.jobPage]) return
        while (jobStarts.size > state.jobPage + 1) jobStarts.removeAt(jobStarts.lastIndex)
        jobStarts += output.cursor
        _state.update { it.copy(jobPage = it.jobPage + 1, jobOutput = null) }; refresh()
    }
    fun previousJobOutput() {
        reconcileContext()
        if (!_state.value.jobsContextAvailable) return
        if (_state.value.jobPage == 0 || _state.value.loading || _state.value.working) return
        _state.update { it.copy(jobPage = it.jobPage - 1, jobOutput = null) }; refresh()
    }
    fun editCommand() { reconcileContext(); _state.update { it.copy(creatingJob = true, selectedJob = null) } }
    fun keepCommandDraft() { _state.update { it.copy(creatingJob = false) } }
    fun updateCommand(command: String) {
        if (_state.value.working || _state.value.commandUncertain) return
        val next = _state.value.copy(command = command, commandTarget = _state.value.commandTarget ?: _state.value.target)
        if (retain(next)) _state.value = next.copy(recoveryFull = false)
    }
    fun discardCommand() {
        if (_state.value.working || _state.value.commandUncertain) return
        _state.update { it.copy(command = "", commandTarget = null, creatingJob = false) }; retain()
    }
    /** Explicit user acknowledgement after inspecting the original directory; never runs a command. */
    fun prepareAnotherCommand() {
        reconcileContext()
        if (_state.value.working || !_state.value.jobsContextAvailable) return
        _state.update { it.copy(commandTarget = it.target, commandUncertain = false, mutationUncertain = false) }; retain()
    }
    fun createJob(command: String, onSuccess: () -> Unit) {
        // Old callers with no draft still run at the current location; retained drafts never silently retarget.
        reconcileContext()
        if (_state.value.working || _state.value.commandUncertain) return
        updateCommand(command)
        val state = _state.value
        if (state.command != command || command.isBlank() || state.commandContextChanged || state.recoveryFull) return
        mutate(DetailsAcknowledgement.JOB_CREATED, { gateway.createJob(it, command) }, { current, created ->
            jobStarts.clear(); jobStarts.add(0L)
            current.copy(selectedJob = created, jobs = listOfNotNull(created) + current.jobs.filterNot { it.id == created?.id },
                jobOutput = null, jobPage = 0, command = "", commandTarget = null, commandUncertain = false, creatingJob = false)
        }, onSuccess)
    }
    fun removeJob(expected: ServerShellJob? = _state.value.selectedJob, expectedTarget: SessionDetailsTarget? = _state.value.target) {
        reconcileContext()
        val selected = _state.value.selectedJob ?: return
        if (selected != expected || expectedTarget != _state.value.target || _state.value.jobMissing) return
        mutate(DetailsAcknowledgement.JOB_REMOVED, { gateway.removeJob(it, selected.id); null }, { current, _ ->
            current.copy(selectedJob = null, jobs = current.jobs.filterNot { it.id == selected.id }, jobOutput = null, jobPage = 0)
        })
    }

    fun updateStatistics(update: (DetailsStatisticsDraft) -> DetailsStatisticsDraft) {
        val next = _state.value.copy(statisticsDraft = update(_state.value.statisticsDraft), statisticsInvalid = false)
        if (retain(next)) _state.value = next.copy(recoveryFull = false)
    }
    fun setStatisticsRange(from: String, to: String, timezone: String, project: String) {
        if (_state.value.loading || _state.value.working) return
        updateStatistics { DetailsStatisticsDraft(from, to, timezone.ifBlank { "UTC" }, project.trim()) }
        try {
            statisticsRange(from, to, timezone)
            appliedStatistics = _state.value.statisticsDraft
            _state.update { it.copy(statistics = null, statisticsInvalid = false) }; refresh()
        } catch (_: Exception) { _state.update { it.copy(statisticsInvalid = true) } }
    }

    private fun mutate(ack: DetailsAcknowledgement, operation: suspend (Session) -> ServerShellJob?,
        publish: (SessionDetailsUiState, ServerShellJob?) -> SessionDetailsUiState, onSuccess: () -> Unit = {}) {
        reconcileContext()
        val state = _state.value
        val session = currentSession() ?: return
        val captured = state.target ?: return
        if (ack in setOf(DetailsAcknowledgement.JOB_CREATED, DetailsAcknowledgement.JOB_REMOVED) && !state.jobsContextAvailable) return
        if (!connected() || state.working || state.availability?.allowsActions == false || state.recoveryFull) return
        val token = ++generation
        request?.cancel()
        // Reserve synchronously before launch; a lost response cannot enable accidental replay.
        _state.update { it.copy(working = true, loading = false, error = false, acknowledgement = null,
            mutationUncertain = true, commandUncertain = it.commandUncertain || ack == DetailsAcknowledgement.JOB_CREATED) }
        retain()
        request = scope.launch {
            var acknowledged = false
            try {
                if (!valid(token, captured)) return@launch
                val result = operation(session)
                currentCoroutineContext().ensureActive()
                // A successful response is an acknowledgement even if the connection indicator
                // dropped while it was in flight. Scope/ABA guards still apply to the retained state.
                if (!validTarget(token, captured)) return@launch
                _state.update { publish(it, result).copy(acknowledgement = ack, mutationUncertain = false) }
                acknowledged = true
                retain()
                // Active UI callbacks and follow-up reads still require connectivity. In particular,
                // keep a created job's ID for GET after reconnect, even if running-only LIST omits it.
                if (valid(token, captured)) onSuccess()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (valid(token, captured)) failed(e, refresh = false) }
            finally {
                if (token == generation) {
                    _state.update { it.copy(working = false) }
                    if (acknowledged) refresh()
                }
            }
        }
    }

    private fun failed(error: Exception, refresh: Boolean) {
        // Avoid command/instruction text in diagnostics, including exception messages.
        // Diagnostic storage (or Android stubs in JVM fixtures) must not break draft recovery.
        runCatching { Log.e("SessionDetails", "Session details operation failed", java.io.IOException(error.javaClass.simpleName)) }
        _state.update { it.copy(error = if (refresh) it.error else true, refreshError = refresh,
            availability = apiFailureAvailability(error) ?: it.availability) }
    }
}
