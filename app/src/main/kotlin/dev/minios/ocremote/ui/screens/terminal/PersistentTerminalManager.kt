package dev.minios.ocremote.ui.screens.terminal

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.PersistentReplay
import dev.minios.ocremote.data.api.PersistentTerminalSocket
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.persistentAttachmentMatches
import dev.minios.ocremote.data.api.persistentControlGranted
import dev.minios.ocremote.domain.model.PersistentTerminal
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionLogPage
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.UUID

private const val ATTACH_IDLE_TIMEOUT_MS = 15_000L
private const val PTY_UNAVAILABLE_CLOSE_CODE = 4404

enum class PersistentPanel { TERMINALS, HISTORY, LOG }

data class PersistentTerminalUiState(
    val visible: Boolean = false, val session: Session? = null,
    val mode: PersistentPanel = PersistentPanel.TERMINALS,
    val terminals: List<PersistentTerminal> = emptyList(), val selectedId: String? = null,
    val snapshot: PersistentTerminal.Snapshot? = null, val history: PersistentTerminal.ReadResult? = null,
    val log: SessionLogPage? = null, val logPage: Int = 0,
    val loading: Boolean = false, val working: Boolean = false,
    val connecting: Boolean = false, val attached: Boolean = false, val controller: Boolean = false,
    val reconnecting: Boolean = false, val retryPending: Boolean = false,
    val replayReady: Boolean = false,
    val replayTruncated: Boolean = false,
    val sending: Boolean = false,
    val terminalVersion: Long = 0,
    val error: Boolean = false, val unavailable: Boolean = false,
    val unsupported: Boolean = false,
    val renameUnavailable: Boolean = false,
    val liveLog: Boolean = false, val logFollowing: Boolean = false,
) {
    val selected: PersistentTerminal? get() = terminals.firstOrNull { it.id == selectedId }
    val connectionBusy: Boolean get() = loading || working || connecting || retryPending
    val viewerConnected: Boolean get() = attached && replayReady
    val inputEnabled: Boolean get() = visible && mode == PersistentPanel.TERMINALS && viewerConnected &&
        controller && !connecting && !working && selected?.status == "running"
}

/** Session-owned PTYs outlive this viewer. Closing it only detaches its input connection. */
class PersistentTerminalManager(private val scope: CoroutineScope, private val api: OpenCodeApi,
    private val conn: ServerConnection, private val connected: () -> Boolean,
    terminalChanges: Flow<Pair<String, String>>, private val serverId: String,
    sessions: Flow<List<Session>> = kotlinx.coroutines.flow.emptyFlow(),
    private val configurationRevision: () -> Long = { 0L },
    private val locationRevision: (String) -> Long = { 0L },
    private val canOpenLog: () -> Boolean = { false },
    private val connectionRevision: () -> Long = { 0L },
) {
    private val _state = MutableStateFlow(PersistentTerminalUiState())
    val state = _state.asStateFlow()
    val emulator = dev.minios.ocremote.ui.screens.chat.TerminalEmulator()
    private val inputMutex = Mutex()
    private var inputSize: PersistentTerminal.Size? = null
    private var resizeJob: Job? = null
    private var desiredControl = false
    private var reconnectAttempts = 0
    private var loadJob: Job? = null
    private var retryJob: Job? = null
    private var controlJob: Job? = null
    private var socket: PersistentTerminalSocket? = null
    private var loadGeneration = 0
    @Volatile private var controlGeneration = 0
    private var foreground = false
    private val logStarts = mutableListOf<Long?>(null)
    private var liveLogJob: Job? = null
    @Volatile private var liveLogGeneration = 0
    @Volatile private var liveLogCursor: Long? = null
    private var liveLogAttempts = 0
    private var mutationJob: Job? = null
    private var mutationGeneration = 0
    private var configurationAtOpen = configurationRevision()
    private var locationAtOpen = 0L
    private var connectionAtOpen = connectionRevision()

    private fun isConnected() = connected() && configurationAtOpen == configurationRevision() && connectionAtOpen == connectionRevision() &&
        (_state.value.session?.let { locationAtOpen == locationRevision(it.id) } != false)

    init {
        scope.launch {
            terminalChanges.collect { (changedServer, sessionId) ->
                if (changedServer == serverId && sessionId == _state.value.session?.id && foreground &&
                    _state.value.visible && _state.value.mode == PersistentPanel.TERMINALS && !_state.value.working) refresh()
            }
        }
        scope.launch {
            sessions.collect { list ->
                val previous = _state.value.session ?: return@collect
                val current = list.firstOrNull { it.id == previous.id } ?: return@collect
                if (previous.directory == current.directory && previous.workspaceId == current.workspaceId &&
                    locationAtOpen == locationRevision(current.id)) {
                    _state.update { it.copy(session = current) }
                } else if (_state.value.visible) {
                    val mode = _state.value.mode
                    open(current)
                    setMode(mode)
                } else _state.update { it.copy(session = current) }
            }
        }
    }

    fun open(session: Session) = open(session, supportChecked = false)

    internal fun open(session: Session, supportChecked: Boolean) {
        val selected = _state.value.takeIf { isConnected() && it.session?.id == session.id &&
            it.session.directory == session.directory && it.session.workspaceId == session.workspaceId }?.selectedId
        close()
        // Request an interactive attachment, but never take another client's control on open.
        desiredControl = true
        configurationAtOpen = configurationRevision()
        connectionAtOpen = connectionRevision()
        locationAtOpen = locationRevision(session.id)
        logStarts.clear(); logStarts.add(null)
        liveLogCursor = null; liveLogAttempts = 0
        _state.value = PersistentTerminalUiState(visible = true, session = session, selectedId = selected)
        refresh(supportChecked = supportChecked)
    }

    fun close() {
        mutationGeneration++; mutationJob?.cancel(); mutationJob = null
        stopLiveLog()
        desiredControl = false
        loadGeneration++; loadJob?.cancel()
        disconnect()
        _state.update { it.copy(visible = false, loading = false, working = false, liveLog = false) }
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (!value) { disconnect(); stopLiveLog() }
        else if (_state.value.visible && !_state.value.loading && !_state.value.working) {
            if (_state.value.liveLog && _state.value.mode == PersistentPanel.LOG) { liveLogAttempts = 0; startLiveLog() } else refresh()
        }
    }

    fun setMode(mode: PersistentPanel) {
        if (mode == PersistentPanel.LOG && _state.value.mode != mode && !canOpenLog()) return
        if (_state.value.working || _state.value.mode == mode) return
        desiredControl = false
        stopLiveLog()
        disconnect()
        _state.update { it.copy(mode = mode, error = false, unavailable = false, liveLog = false) }
        refresh()
    }

    fun select(id: String) {
        val state = _state.value
        if (state.working || state.loading || state.selectedId == id || state.terminals.none { it.id == id }) return
        desiredControl = true; reconnectAttempts = 0
        disconnect()
        _state.update { it.copy(selectedId = id, snapshot = null, error = false) }
        ensureStream()
    }

    /** Rebuild the selected viewer from a fresh checkpoint; never creates or removes a PTY. */
    fun reconnect() {
        val state = _state.value
        if (state.connectionBusy || state.unavailable || state.attached && state.replayReady) return
        reconnectAttempts = 0
        connectStream(desiredControl, false)
    }

    fun refresh(logIndex: Int = _state.value.logPage) = refresh(logIndex, supportChecked = false)

    internal fun refresh(logIndex: Int = _state.value.logPage, supportChecked: Boolean) {
        val state = _state.value
        val session = state.session ?: return
        if (!isConnected() || !state.visible || state.working) return
        if (state.mode == PersistentPanel.LOG && state.liveLog) { liveLogAttempts = 0; startLiveLog(); return }
        if (!state.connecting && !state.retryPending) reconnectAttempts = 0
        loadJob?.cancel()
        val generation = ++loadGeneration
        _state.update { it.copy(loading = true, error = false, unavailable = false, unsupported = false) }
        loadJob = scope.launch {
            try {
                when (state.mode) {
                    PersistentPanel.TERMINALS -> {
                        // The unified opener already read the capability for this operation.
                        // Regardless of that result, always validate the exact session list.
                        if (!supportChecked && api.persistentTerminalCapability(conn) == false) {
                            throw UnsupportedOperationException("Persistent terminal service disabled")
                        }
                        val terminals = api.persistentTerminals(conn, session.id)
                        check(terminals.all { it.sessionId == session.id }) { "Terminal session mismatch" }
                        if (generation == loadGeneration && isConnected()) {
                            val selected = state.selectedId?.takeIf { id -> terminals.any { it.id == id } } ?: terminals.firstOrNull()?.id
                            if (selected != state.selectedId) {
                                desiredControl = true
                                reconnectAttempts = 0
                                disconnect()
                            }
                            _state.update { it.copy(terminals = terminals, selectedId = selected,
                                snapshot = it.snapshot?.takeIf { snapshot -> snapshot.info.id == selected }) }
                            ensureStream()
                        }
                    }
                    PersistentPanel.HISTORY -> {
                        val history = api.persistentRead(conn, session.id)
                        if (generation == loadGeneration && isConnected()) _state.update { it.copy(history = history) }
                    }
                    PersistentPanel.LOG -> {
                        val page = api.sessionLog(conn, session.id, logStarts[logIndex])
                        if (generation == loadGeneration && isConnected()) _state.update { it.copy(log = page, logPage = logIndex) }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == loadGeneration && isConnected()) failed(e) }
            finally { if (generation == loadGeneration) _state.update { it.copy(loading = false) } }
        }
    }

    fun nextLog() {
        val state = _state.value
        val page = state.log ?: return
        if (!page.hasMore || page.next == null || state.loading || state.liveLog) return
        while (logStarts.size > state.logPage + 1) logStarts.removeAt(logStarts.lastIndex)
        logStarts += page.next
        refresh(state.logPage + 1)
    }
    fun previousLog() { if (_state.value.logPage > 0 && !_state.value.loading && !_state.value.liveLog) refresh(_state.value.logPage - 1) }

    fun setLiveLog(enabled: Boolean) {
        if (_state.value.working || _state.value.mode != PersistentPanel.LOG || (enabled && !isConnected())) return
        loadGeneration++; loadJob?.cancel()
        stopLiveLog()
        liveLogAttempts = 0
        if (enabled) liveLogCursor = _state.value.log?.next
        logStarts.clear(); logStarts.add(null)
        _state.update { it.copy(liveLog = enabled, logFollowing = false, loading = false, logPage = 0, error = false) }
        if (enabled) startLiveLog()
    }

    private fun stopLiveLog() {
        liveLogGeneration++; liveLogJob?.cancel(); liveLogJob = null
        _state.update { it.copy(logFollowing = false) }
    }

    private fun startLiveLog() {
        val state = _state.value
        val session = state.session ?: return
        if (!foreground || !state.visible || !state.liveLog || state.mode != PersistentPanel.LOG || !isConnected()) return
        stopLiveLog()
        val generation = liveLogGeneration
        val after = liveLogCursor
        _state.update { it.copy(error = false, unavailable = false) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var retryable = false
            try {
                api.followSessionLog(conn, session.id, after) { update ->
                    if (generation == liveLogGeneration && isConnected()) {
                        liveLogCursor = update.cursor
                        _state.update { current ->
                            val previous = current.log?.entries.orEmpty()
                            val entries = update.entry?.let { entry ->
                                if (previous.any { it.sequence == entry.sequence }) previous else (previous + entry).takeLast(100)
                            } ?: previous
                            current.copy(log = SessionLogPage(entries, update.cursor, false),
                                logFollowing = current.logFollowing || update.synced, logPage = 0)
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                retryable = e !is UnsupportedOperationException && e !is dev.minios.ocremote.data.api.ServerAuthenticationException &&
                    (e !is OpenCodeHttpException || e.statusCode >= 500 || e.statusCode == 429)
                if (generation == liveLogGeneration) failed(e)
            } finally {
                if (generation == liveLogGeneration) {
                    _state.update { it.copy(logFollowing = false) }
                    if (retryable && foreground && _state.value.visible && _state.value.liveLog && isConnected() && liveLogAttempts++ < 3) {
                        liveLogJob = scope.launch {
                            delay(liveLogAttempts * 1000L)
                            if (generation == liveLogGeneration) startLiveLog()
                        }
                    }
                }
            }
        }
        liveLogJob = job
        job.start()
    }

    private fun ensureStream() {
        val state = _state.value
        if (!foreground || !state.visible || state.mode != PersistentPanel.TERMINALS || !isConnected()) return
        // A list refresh with the same selection cannot supersede its pending reconnect.
        if (socket == null && !state.connecting && !state.retryPending && state.selected != null) connectStream(desiredControl, false)
    }

    fun attach(takeover: Boolean = false) {
        val state = _state.value
        if (state.connectionBusy || state.unavailable || state.selected?.status != "running") return
        desiredControl = true; reconnectAttempts = 0
        connectStream(true, takeover)
    }

    private fun connectStream(control: Boolean, takeover: Boolean) {
        val state = _state.value
        val terminal = state.selected ?: return
        if (!isConnected() || !foreground || !state.visible || state.working || state.mode != PersistentPanel.TERMINALS) return
        val previous = controlJob
        // Detach the retired socket and publish the next attempt atomically. A temporary idle
        // state here would expose manual recovery between backoff and the next handshake.
        disconnect(connecting = true, reconnecting = state.reconnecting)
        val generation = controlGeneration
        controlJob = scope.launch {
            var connection: PersistentTerminalSocket? = null
            var retryControl = control
            try {
                previous?.join()
                val snapshot = api.persistentSnapshot(conn, terminal.id)
                check(snapshot.info.sessionId == state.session?.id) { "Terminal session mismatch" }
                if (generation != controlGeneration || !isConnected()) return@launch
                withContext(Dispatchers.IO) {
                    synchronized(emulator) {
                        if (generation == controlGeneration) restorePersistentCheckpoint(emulator, requireNotNull(snapshot.checkpoint), snapshot.info.size.cols, snapshot.info.size.rows)
                    }
                }
                if (generation != controlGeneration || !isConnected()) return@launch
                _state.update { it.copy(snapshot = snapshot, terminalVersion = it.terminalVersion + 1,
                    terminals = it.terminals.map { item -> if (item.id == terminal.id) snapshot.info else item }) }
                if (snapshot.info.status != "running") return@launch
                var decoder = TerminalUtf8Decoder()
                val active = api.persistentSocket(conn, snapshot.info, UUID.randomUUID().toString(), takeover, control)
                connection = active
                if (generation != controlGeneration || !isConnected()) return@launch
                socket = connection
                var attached = false
                var ready = false
                var replay: PersistentReplay? = null
                while (true) {
                    val packet = if (ready) active.readEvent() else readAttachEvent(active)
                    if (generation != controlGeneration || !isConnected()) break
                    if (packet is PersistentTerminalSocket.Event.Closed) {
                        val phase = if (ready) "live" else if (attached) "replay" else "attachment"
                        Log.w("PersistentTerminal", "Terminal WebSocket closed during $phase (code=${packet.code ?: "unknown"})")
                        // The daemon rejects a competing controller instead of granting observer.
                        // 4404 is also used for other failures, so don't infer a conflict or take over.
                        // Retry as observer within the existing budget, with a fresh snapshot and ticket.
                        if (!attached && control && !takeover && packet.code == PTY_UNAVAILABLE_CLOSE_CODE) {
                            retryControl = false
                        }
                        break
                    }
                    if (packet is PersistentTerminalSocket.Event.Output) {
                        check(attached) { "Terminal output arrived before attachment" }
                        val reachedLiveOutput = !ready && replay?.acceptOutput(packet.bytes.size) == true
                        withContext(Dispatchers.IO) { synchronized(emulator) {
                            if (generation == controlGeneration) emulator.process(decoder.decode(packet.bytes))
                        } }
                        if (generation != controlGeneration || !isConnected()) break
                        ready = ready || reachedLiveOutput
                        _state.update { it.afterStreamEvent(ready) }
                        continue
                    }
                    val event = (packet as PersistentTerminalSocket.Event.Control).value
                    val info = event["info"] as? JsonObject
                    val type = event["type"]?.jsonPrimitive?.contentOrNull
                    if (type == "attached") {
                        check(!attached && persistentAttachmentMatches(event, terminal.id, active.attachmentId)) {
                            "Terminal attachment mismatch"
                        }
                        check(event["inputProtocol"]?.jsonPrimitive?.intOrNull == 1) { "Unsupported terminal input protocol" }
                        attached = true
                        val replayInfo = event["replay"] as? JsonObject
                        replay = PersistentReplay.from(replayInfo, snapshot.info.output.tail)
                        // Like the official GUI, continue from the checkpoint and available replay.
                        // Expose the missing interval instead of treating a retention gap as a socket failure.
                        _state.update { it.copy(replayTruncated =
                            (replayInfo?.get("truncated") as? JsonPrimitive)?.booleanOrNull == true) }
                    }
                    if (type == "replay_complete") {
                        check(attached) { "Terminal replay completed before attachment" }
                        ready = true
                    }
                    val size = info?.get("size") as? JsonObject
                    val cols = (size?.get("cols") ?: event["cols"])?.jsonPrimitive?.intOrNull
                    val rows = (size?.get("rows") ?: event["rows"])?.jsonPrimitive?.intOrNull
                    if (type == "resized" && cols != null && rows != null) {
                        val checkpoint = event["checkpoint"]!!.jsonPrimitive.content
                        decoder = TerminalUtf8Decoder()
                        withContext(Dispatchers.IO) { synchronized(emulator) {
                            if (generation == controlGeneration) restorePersistentCheckpoint(emulator, checkpoint, cols, rows)
                        } }
                    }
                    if (generation != controlGeneration || !isConnected()) break
                    _state.update { it.afterStreamEvent(ready).copy(
                        attached = attached,
                        controller = persistentControlGranted(event, active.attachmentId, it.controller),
                        terminals = if (cols != null && rows != null && cols > 0 && rows > 0) it.terminals.map { item ->
                            if (item.id == terminal.id) item.copy(size = PersistentTerminal.Size(cols, rows)) else item
                        } else it.terminals) }
                    if (type == "exited") {
                        _state.update { it.copy(terminals = it.terminals.map { item -> if (item.id == terminal.id) item.copy(status = "exited") else item }) }
                        break
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == controlGeneration && isConnected()) failed(e) }
            finally {
                if (generation == controlGeneration) {
                    socket = null
                    val retry = foreground && _state.value.visible && isConnected() &&
                        _state.value.selected?.status == "running" && reconnectAttempts++ < 3
                    _state.update { it.copy(connecting = false, retryPending = retry,
                        reconnecting = it.reconnecting || it.attached,
                        attached = false, controller = false, replayReady = false, sending = false) }
                }
                withContext(NonCancellable) {
                    try { withTimeoutOrNull(2000) { connection?.close() } }
                    catch (e: Exception) { report("Failed to detach persistent terminal", e) }
                }
                if (generation == controlGeneration && _state.value.retryPending) {
                    retryJob = scope.launch {
                        delay(1000L * reconnectAttempts)
                        if (generation == controlGeneration) {
                            retryJob = null
                            connectStream(retryControl, false)
                        }
                    }
                }
            }
        }
    }

    private suspend fun readAttachEvent(socket: PersistentTerminalSocket): PersistentTerminalSocket.Event {
        // Bound only a stalled attach/replay. A live PTY may legitimately be idle indefinitely.
        return try {
            withTimeout(ATTACH_IDLE_TIMEOUT_MS) { socket.readEvent() }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("Terminal attachment stopped responding")
        }
    }

    private fun PersistentTerminalUiState.afterStreamEvent(ready: Boolean) = copy(
        connecting = connecting && !ready,
        reconnecting = reconnecting && !ready,
        replayReady = ready,
        terminalVersion = terminalVersion + 1,
    )

    private fun disconnect(connecting: Boolean = false, reconnecting: Boolean = false) {
        resizeJob?.cancel(); inputSize = null
        retryJob?.cancel(); retryJob = null
        controlGeneration++; controlJob?.cancel(); socket = null
        _state.update { it.copy(connecting = connecting, reconnecting = reconnecting, retryPending = false,
            attached = false, controller = false, replayReady = false, sending = false,
            error = if (connecting) false else it.error, replayTruncated = if (connecting) false else it.replayTruncated) }
    }

    fun detach() { desiredControl = false; disconnect(); ensureStream() }

    fun resize(terminalId: String, cols: Int, rows: Int) {
        val connection = socket ?: return
        if (!_state.value.inputEnabled || _state.value.selectedId != terminalId || !isConnected()) return
        if (cols !in 1..1000 || rows !in 1..1000 || cols.toLong() * rows > 100_000) return
        val size = PersistentTerminal.Size(cols, rows)
        if (inputSize == size) return
        inputSize = size
        resizeJob?.cancel()
        resizeJob = scope.launch {
            try {
                delay(100)
                if (socket === connection && _state.value.inputEnabled && isConnected()) api.resizePersistentTerminal(conn, terminalId, connection.attachmentId, cols, rows)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (socket === connection) failed(e) }
        }
    }

    fun sendTo(id: String, text: String) { if (_state.value.selectedId == id) send(text) }

    fun send(text: String, onAccepted: (Boolean) -> Unit = {}) {
        val connection = socket
        val terminal = _state.value.selected
        if (connection == null || terminal == null || !_state.value.inputEnabled || !isConnected()) {
            onAccepted(false); return
        }
        _state.update { it.copy(sending = true) }
        scope.launch {
            var accepted = false
            try {
                inputMutex.withLock {
                    if (socket !== connection || !_state.value.inputEnabled || !isConnected() || _state.value.selectedId != terminal.id) return@withLock
                    val size = inputSize ?: _state.value.selected?.size ?: terminal.size
                    connection.send(size.cols, size.rows, text)
                    accepted = true
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (socket === connection) { disconnect(); failed(e) } else report("Terminal input failed", e) }
            finally {
                if (socket === connection) _state.update { it.copy(sending = false) }
                onAccepted(accepted)
            }
        }
    }

    /** Returns synchronous mutation admission, not server acknowledgement. */
    fun create(title: String): Boolean = mutate { session ->
        val terminal = api.createPersistentTerminal(conn, session.id, title, session.directory)
        currentCoroutineContext().ensureActive()
        if (!isConnected()) return@mutate
        check(terminal.sessionId == session.id) { "Terminal session mismatch" }
        desiredControl = true
        _state.update { it.copy(terminals = it.terminals + terminal, selectedId = terminal.id, snapshot = null) }
    }
    fun remove(terminal: PersistentTerminal) {
        val current = _state.value
        if (terminal.sessionId != current.session?.id || current.terminals.none { it.id == terminal.id }) return
        mutate {
            api.removePersistentTerminal(conn, terminal.id)
            currentCoroutineContext().ensureActive()
            if (!isConnected()) return@mutate
            _state.update { state ->
                val remaining = state.terminals.filterNot { it.id == terminal.id }
                val selected = state.selectedId?.takeIf { id -> remaining.any { it.id == id } } ?: remaining.firstOrNull()?.id
                state.copy(terminals = remaining, selectedId = selected,
                    snapshot = state.snapshot?.takeIf { it.info.id == selected })
            }
        }
    }

    fun rename(terminal: PersistentTerminal, title: String?, onSuccess: () -> Unit) {
        val state = _state.value
        if (!isConnected() || state.working || state.loading || !state.visible || state.unavailable ||
            terminal.sessionId != state.session?.id || state.terminals.none { it.id == terminal.id }) return
        val generation = ++mutationGeneration
        _state.update { it.copy(working = true, error = false, renameUnavailable = false) }
        mutationJob = scope.launch {
            try {
                val renamed = api.renamePersistentTerminal(conn, terminal.id, title)
                if (generation != mutationGeneration || !isConnected()) return@launch
                check(renamed.id == terminal.id && renamed.sessionId == state.session?.id) { "Terminal session mismatch" }
                _state.update { it.copy(terminals = it.terminals.map { item -> if (item.id == renamed.id) renamed else item }) }
                onSuccess()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == mutationGeneration && isConnected()) {
                    failed(e)
                    _state.update { it.copy(renameUnavailable = e is OpenCodeHttpException && e.statusCode == 501) }
                }
            } finally { if (generation == mutationGeneration) _state.update { it.copy(working = false) } }
        }
    }

    private fun mutate(block: suspend (Session) -> Unit): Boolean {
        val state = _state.value
        val session = state.session ?: return false
        if (!isConnected() || !state.visible || state.unavailable || state.working || state.loading) return false
        val generation = ++mutationGeneration
        desiredControl = false
        disconnect()
        _state.update { it.copy(working = true, error = false) }
        mutationJob = scope.launch {
            try { block(session) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == mutationGeneration && isConnected()) failed(e) }
            finally {
                if (generation == mutationGeneration) {
                    _state.update { it.copy(working = false) }
                    ensureStream()
                }
            }
        }
        return true
    }

    private fun failed(error: Exception) {
        report("Persistent terminal operation failed", error)
        _state.update { it.copy(error = true, unsupported = error is UnsupportedOperationException ||
            (error is OpenCodeHttpException && error.statusCode in listOf(404, 405)), unavailable = error is UnsupportedOperationException ||
            (error is OpenCodeHttpException && error.statusCode == 503)) }
    }
    private fun report(message: String, error: Exception) {
        // Terminal output and ticket URLs must not enter diagnostics through parser/socket errors.
        Log.e("PersistentTerminal", message, java.io.IOException(error.javaClass.simpleName))
    }
}
