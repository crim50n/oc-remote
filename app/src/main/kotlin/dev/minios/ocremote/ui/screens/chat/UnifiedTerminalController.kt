package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.terminal.PersistentPanel
import dev.minios.ocremote.ui.screens.terminal.PersistentTerminalManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

internal enum class TerminalKind { SESSION, WORKSPACE }

internal enum class TerminalOpenPhase {
    Idle,
    CheckingSupport,
    OpeningWorkspace;

    val busy: Boolean get() = this != Idle
}

/** A viewer adapter only. Each transport retains its original ownership and lifetime. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class UnifiedTerminalController(
    private val scope: CoroutineScope,
    private val api: OpenCodeApi,
    private val conn: ServerConnection,
    private val workspaces: StateFlow<ServerTerminalWorkspace>,
    val persistent: PersistentTerminalManager,
    private val serverId: String = conn.baseUrl,
    private val target: () -> TerminalTarget?,
) {
    data class TerminalTarget(val session: Session, val configuration: Long, val connection: Long, val location: Long)

    private val persistentSelected = MutableStateFlow(false)
    private val font = MutableStateFlow(DEFAULT_TERMINAL_FONT_SIZE_SP)
    private var visible = false
    private var foreground = false
    private var openedTarget: TerminalTarget? = null
    private var operation: Job? = null
    private var generation = 0L
    private val _openPhase = MutableStateFlow(TerminalOpenPhase.Idle)
    val openPhase = _openPhase.asStateFlow()
    private val _error = MutableStateFlow(false)
    val error = _error.asStateFlow()
    private val _contextRevision = MutableStateFlow(0L)
    val contextRevision = _contextRevision.asStateFlow()
    private var defaultFont = DEFAULT_TERMINAL_FONT_SIZE_SP

    private fun fontKey(id: String): TerminalFontOverrides.Key? = target()?.let {
        TerminalFontOverrides.Key(serverId, it.configuration, it.session.id, id)
    }
    private fun savedFont(id: String?): Float = id?.let(::fontKey)?.let(TerminalFontOverrides::get) ?: defaultFont

    private fun persistentKey(id: String) = "session:${persistent.state.value.session?.id}:$id"
    private fun persistentId(key: String) = persistent.state.value.terminals.firstOrNull { persistentKey(it.id) == key }?.id
    val isPersistent = persistentSelected.asStateFlow()
    val tabs = combine(workspaces.flatMapLatest { it.tabList }, persistent.state, persistentSelected) { ordinary, state, showingPersistent ->
        ordinary + state.terminals.map { terminal ->
            val selected = terminal.id == state.selectedId
            val status = when {
                terminal.status != "running" -> TerminalTabState.Exited
                !selected || !showingPersistent || !state.visible -> TerminalTabState.Inactive
                state.viewerConnected -> TerminalTabState.Connected
                state.connectionBusy -> if (state.reconnecting) TerminalTabState.Reconnecting else TerminalTabState.Connecting
                else -> TerminalTabState.Disconnected
            }
            TerminalTabUi(persistentKey(terminal.id), terminal.title.ifBlank { "[${state.terminals.indexOf(terminal) + 1}]" }, status, true,
                persistent = true)
        }
    }.stateIn(scope, SharingStarted.Eagerly, workspaces.value.tabList.value)
    val activeId = combine(persistentSelected, workspaces.flatMapLatest { it.activeTabId }, persistent.state) { selected, ordinary, state ->
        if (selected) state.selectedId?.let(::persistentKey) else ordinary
    }.stateIn(scope, SharingStarted.Eagerly, workspaces.value.activeTabId.value)
    val version = combine(persistentSelected, workspaces.flatMapLatest { it.activeVersion }, persistent.state) { selected, ordinary, state ->
        if (selected) state.terminalVersion else ordinary
    }.stateIn(scope, SharingStarted.Eagerly, 0L)
    // The ordinary UI uses this for ALL input, including mouse and viewport resize.
    val inputEnabled = combine(persistentSelected, workspaces.flatMapLatest { it.activeConnected }, persistent.state) { selected, ordinary, state ->
        if (selected) state.inputEnabled else ordinary
    }.stateIn(scope, SharingStarted.Eagerly, false)
    val fontSize = combine(persistentSelected, workspaces.flatMapLatest { it.activeFontSizeSp }, font) { selected, ordinary, size ->
        if (selected) size else ordinary
    }.stateIn(scope, SharingStarted.Eagerly, DEFAULT_TERMINAL_FONT_SIZE_SP)
    val emulator get() = if (persistentSelected.value) persistent.emulator else workspaces.value.activeEmulator()

    private fun current(expected: TerminalTarget?): Boolean {
        val now = target() ?: return false
        return expected != null && expected.configuration == now.configuration && expected.connection == now.connection &&
            expected.location == now.location && expected.session.id == now.session.id &&
            expected.session.directory == now.session.directory && expected.session.workspaceId == now.session.workspaceId
    }
    private fun updateForeground() = persistent.setForeground(visible && foreground && persistentSelected.value)

    fun setForeground(value: Boolean) { foreground = value; updateForeground() }

    /** Epoch invalidation is synchronous even when A→B→A is conflated by StateFlow. */
    fun contextChanged() {
        if (visible && openedTarget != null && !current(openedTarget)) { hide(); _contextRevision.value++ }
    }

    fun open(newTab: Boolean = false, kind: TerminalKind? = null, onResult: (Boolean) -> Unit = {}) {
        val expected = target() ?: run { onResult(false); return }
        if (_openPhase.value.busy || persistent.state.value.working) return
        visible = true
        openedTarget = expected
        val token = ++generation
        _error.value = false
        val workspace = workspaces.value
        val freshV1 = ServerProtocolRegistry.freshMetadata(conn)?.protocol == ServerProtocol.V1
        fun canReuseV1Viewer() = kind == null && !newTab && !persistentSelected.value &&
            ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V1 && workspace.hasConnectedActiveTab()
        val reuseV1Viewer = canReuseV1Viewer()
        _openPhase.value = if (kind == TerminalKind.WORKSPACE || kind == null && (freshV1 || reuseV1Viewer)) {
            TerminalOpenPhase.OpeningWorkspace
        } else {
            TerminalOpenPhase.CheckingSupport
        }
        operation = scope.launch {
            try {
                if (token != generation || !current(expected) || workspaces.value !== workspace) return@launch
                if (kind == TerminalKind.WORKSPACE) {
                    openWorkspace(workspace, expected, token, newTab = true, onResult)
                    return@launch
                }
                if (reuseV1Viewer && canReuseV1Viewer()) {
                    // Only show the retained V1 viewer. Never use expired protocol knowledge to
                    // create/reconnect a socket, or bypass the V2 session-list safety check.
                    onResult(true)
                    return@launch
                }
                // Missing capability metadata is not permission to create. A successful read-only
                // session list can confirm older V2 services that predate the advertised field.
                if (!freshV1) _openPhase.value = TerminalOpenPhase.CheckingSupport
                val supported = api.persistentTerminalCapability(conn)
                if (token != generation || !current(expected) || workspaces.value !== workspace) return@launch
                when (supported) {
                    false -> {
                        if (kind == TerminalKind.SESSION) { onResult(false); return@launch }
                        openWorkspace(workspace, expected, token, newTab, onResult)
                    }
                    true, null -> {
                        _openPhase.value = TerminalOpenPhase.CheckingSupport
                        if (!persistent.state.value.visible || persistent.state.value.session != expected.session) {
                            persistent.open(expected.session, supportChecked = true)
                        } else {
                            persistent.refresh(supportChecked = true)
                        }
                        val loaded = persistent.state.first { !it.loading }
                        if (token != generation || !current(expected) || workspaces.value !== workspace) return@launch
                        if (loaded.unsupported) {
                            if (kind == TerminalKind.SESSION) { onResult(false); return@launch }
                            openWorkspace(workspace, expected, token, newTab, onResult)
                            return@launch
                        }
                        if (loaded.error || loaded.unavailable) {
                            // A failed session list must never spawn a fallback/duplicate process.
                            _error.value = true
                            onResult(workspaces.value.tabList.value.isNotEmpty())
                            return@launch
                        }
                        val hasOrdinary = workspaces.value.tabList.value.isNotEmpty()
                        if (newTab || !hasOrdinary || persistentSelected.value) {
                            // Reserve the mutation before foreground activation: setForeground(true)
                            // can synchronously start a refresh and make create reject loading state.
                            if ((newTab || loaded.terminals.isEmpty()) &&
                                !persistent.create(nextTitle(loaded.terminals.map { it.title }))) {
                                _error.value = true
                                onResult(false)
                                return@launch
                            }
                            persistentSelected.value = true
                        }
                        updateForeground()
                        onResult(true)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                dev.minios.ocremote.logging.AppLogger.e("UnifiedTerminal", "Unable to resolve terminal backend", java.io.IOException(e.javaClass.simpleName))
                if (token == generation && current(expected) && workspaces.value === workspace) {
                    _error.value = true
                    onResult(workspace.tabList.value.isNotEmpty())
                }
            } finally { if (token == generation) _openPhase.value = TerminalOpenPhase.Idle }
        }
    }

    private suspend fun openWorkspace(
        workspace: ServerTerminalWorkspace,
        expected: TerminalTarget,
        token: Long,
        newTab: Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        _openPhase.value = TerminalOpenPhase.OpeningWorkspace
        persistentSelected.value = false
        updateForeground()
        // Workspace creation/connect outlives createTab's return. Keep New and selection guarded
        // until its callback, and publish the result only to the original viewer context.
        val result = CompletableDeferred<Boolean>()
        val completed: (Boolean) -> Unit = { result.complete(it) }
        if (newTab) workspace.createTab(expected.session.directory, expected.session.directory, completed)
        else workspace.ensureActiveTab(expected.session.directory, expected.session.directory, completed)
        val success = result.await()
        if (token == generation && current(expected) && workspaces.value === workspace) onResult(success)
    }

    fun select(key: String) {
        if (!current(openedTarget) || _openPhase.value.busy) return
        val id = persistentId(key)
        if (id != null) {
            persistentSelected.value = true
            font.value = savedFont(id)
            persistent.select(id)
        } else if (workspaces.value.tabList.value.any { it.id == key }) {
            persistentSelected.value = false
            workspaces.value.switchTab(key)
        }
        updateForeground()
    }

    /** Explicit destructive action; UI captures and confirms the exact tab before invoking this. */
    fun remove(key: String) {
        if (!current(openedTarget)) return
        val id = persistentId(key)
        if (id != null) persistent.state.value.terminals.firstOrNull { it.id == id }?.let(persistent::remove)
        else workspaces.value.closeTab(key)
    }

    fun removalAction(key: String): () -> Unit {
        val expected = openedTarget
        return { if (current(expected) && current(openedTarget)) remove(key) }
    }

    fun renameRequest(): TerminalRenameRequest? {
        val terminal = persistent.state.value.selected ?: return null
        val expected = openedTarget
        return TerminalRenameRequest(terminal.title) { title, done ->
            if (current(expected) && current(openedTarget)) persistent.rename(terminal, title, done)
        }
    }

    fun recover(key: String, result: (Boolean) -> Unit) {
        if (!current(openedTarget)) { result(false); return }
        val expected = openedTarget
        val token = generation
        val tab = tabs.value.firstOrNull { it.id == key } ?: run { result(false); return }
        if (_openPhase.value.busy || tab.recoveryAction == TerminalRecoveryAction.None) { result(true); return }
        if (persistentId(key) != null) {
            if (persistent.state.value.connectionBusy) { result(true); return }
            select(key); persistent.reconnect(); result(true)
        }
        else workspaces.value.recoverTab(key) { ok ->
            if (token == generation && current(expected)) result(ok)
        }
    }

    fun send(text: String) { activeId.value?.let { sendTo(it, text) } }
    fun sendTo(key: String, text: String) {
        if (!visible || !current(openedTarget) || key != activeId.value) return
        if (persistentSelected.value) persistentId(key)?.let { persistent.sendTo(it, text) }
        else if (key == workspaces.value.activeTabId.value) workspaces.value.sendTabInput(key, text)
    }
    fun resize(cols: Int, rows: Int) { activeId.value?.let { resizeTo(it, cols, rows) } }
    fun resizeTo(key: String, cols: Int, rows: Int) {
        if (!visible || !current(openedTarget) || activeId.value != key) return
        if (persistentSelected.value) persistent.state.value.selectedId?.let { persistent.resize(it, cols, rows) }
        else if (workspaces.value.activeTabId.value == key) workspaces.value.resizeActive(cols, rows)
    }
    fun setFont(size: Float) {
        if (persistentSelected.value) {
            font.value = size.coerceIn(6f, 20f)
            persistent.state.value.selectedId?.let(::fontKey)?.let { TerminalFontOverrides.put(it, font.value) }
        } else workspaces.value.setActiveFontSize(size)
    }
    fun setDefaultFont(size: Float) {
        defaultFont = size.coerceIn(6f, 20f)
        font.value = savedFont(persistent.state.value.selectedId)
    }
    fun clear() { if (!persistentSelected.value) workspaces.value.clearActiveBuffer() }
    fun diagnostics(mode: PersistentPanel) { if (current(openedTarget)) persistent.setMode(mode) }
    fun hide() {
        visible = false
        generation++
        operation?.cancel(); operation = null
        _openPhase.value = TerminalOpenPhase.Idle
        persistent.close()
        updateForeground()
    }

    private fun nextTitle(titles: List<String>): String {
        var n = 1
        while ("[$n]" in titles) n++
        return "[$n]"
    }

    init {
        scope.launch {
            persistent.state.map { it.selectedId }.distinctUntilChanged().collect { id -> font.value = savedFont(id) }
        }
    }
}
