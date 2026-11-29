package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerProfileRevision
import dev.minios.ocremote.data.repository.savedProfileRevision
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

private const val WORKSPACE_TAG = "ServerTerminalWorkspace"
private val RECONNECT_BACKOFF_MS = longArrayOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L)
private const val CLOSED_CREATE_GRACE_MS = 10_000L
// OpenCode retains at most 2 Mi UTF-16 code units for ordinary PTY replay.
private const val MAX_REPLAY_CHARS = 2 * 1024 * 1024
internal const val DEFAULT_TERMINAL_FONT_SIZE_SP = 13f

internal fun isMissingPtyFailure(error: Throwable): Boolean {
    return generateSequence(error) { it.cause }
        .take(8).any { cause -> cause is dev.minios.ocremote.data.api.OpenCodeHttpException && cause.statusCode == 404 ||
            cause.message?.contains("404 Not Found", ignoreCase = true) == true }
}

enum class TerminalTabState {
    Starting,
    Connecting,
    Connected,
    Reconnecting,
    Inactive,
    Disconnected,
    Exited,
}

enum class TerminalRecoveryAction {
    None,
    Reconnect,
    Restart,
}

internal fun terminalRecoveryAction(state: TerminalTabState, hasPty: Boolean): TerminalRecoveryAction = when {
    state == TerminalTabState.Connected || state == TerminalTabState.Starting || state == TerminalTabState.Connecting ||
        state == TerminalTabState.Reconnecting || state == TerminalTabState.Inactive -> TerminalRecoveryAction.None
    state == TerminalTabState.Exited || !hasPty -> TerminalRecoveryAction.Restart
    else -> TerminalRecoveryAction.Reconnect
}

data class TerminalTabUi(
    val id: String,
    val title: String,
    val state: TerminalTabState,
    val hasPty: Boolean,
    val persistent: Boolean = false,
) {
    val connected: Boolean get() = state == TerminalTabState.Connected
    val connectionBusy: Boolean get() = state == TerminalTabState.Starting || state == TerminalTabState.Connecting ||
        state == TerminalTabState.Reconnecting
    val showConnectionStatus: Boolean get() = !connected && state != TerminalTabState.Inactive
    val recoveryAction: TerminalRecoveryAction get() = if (persistent && state == TerminalTabState.Exited) TerminalRecoveryAction.None
        else terminalRecoveryAction(state, hasPty)
}

internal class ServerTerminalWorkspace(
    private val transport: Transport,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(api: OpenCodeApi, conn: ServerConnection, workspaceId: String? = null) :
        this(ApiTransport(api, conn, workspaceId))

    internal data class PtyHandle(val id: String, val directory: String?)

    internal interface Transport {
        suspend fun create(title: String, cwd: String?, directory: String?): String
        suspend fun connect(pty: PtyHandle, cursor: Long): Socket
        suspend fun resize(pty: PtyHandle, cols: Int, rows: Int): Boolean
        /** Returns once DELETE was accepted or the scoped PTY was already absent. */
        suspend fun delete(pty: PtyHandle)
    }

    internal interface Socket {
        /** True when a successful attachment guarantees an absolute marker after replay. */
        val confirmsAttachment: Boolean get() = false
        suspend fun read(onCursor: suspend (Long) -> Unit, onText: suspend (String) -> Unit): Int?
        suspend fun send(input: String)
        suspend fun close()
    }

    private class ApiTransport(
        private val api: OpenCodeApi,
        private val conn: ServerConnection,
        private val workspaceId: String?,
    ) : Transport {
        override suspend fun create(title: String, cwd: String?, directory: String?) =
            api.createPty(conn, title, cwd, directory, workspaceId).id

        override suspend fun connect(pty: PtyHandle, cursor: Long): Socket {
            val socket = api.openPtySocket(conn, pty.id, cursor, pty.directory, workspaceId)
            val modern = ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2
            return object : Socket {
                override val confirmsAttachment = modern

                override suspend fun read(onCursor: suspend (Long) -> Unit, onText: suspend (String) -> Unit) =
                    socket.readLoop(onText = onText, onCursor = onCursor)?.code?.toInt()

                override suspend fun send(input: String) = socket.send(input)
                override suspend fun close() = socket.close()
            }
        }

        override suspend fun resize(pty: PtyHandle, cols: Int, rows: Int) =
            api.updatePtySize(conn, pty.id, cols, rows, pty.directory, workspaceId)

        override suspend fun delete(pty: PtyHandle) {
            // The facade returns false only for an acknowledged 404, and throws for other failures.
            api.removePty(conn, pty.id, pty.directory, workspaceId)
        }
    }

    private class RuntimeTab(
        val id: String,
        val title: String,
        val cwd: String?,
        val directory: String?,
        var fontSizeSp: Float,
    ) {
        val emulator = TerminalEmulator()
        val resizeMutex = Mutex()
        var pty: PtyHandle? = null
        var cursor = 0L
        var resetOnAttach = false
        var generation = 0L
        var attachment: Attachment? = null
        var connectionJob: Job? = null
        var createInFlight = false
        var reconnectFailures = 0
        var removeIfInterrupted = false
        val waiters = mutableListOf<(Boolean) -> Unit>()
        var state = TerminalTabState.Starting
        var desiredSize: Pair<Int, Int>? = null
    }

    private class Attachment(val socket: Socket) {
        val input = Channel<String>(Channel.UNLIMITED)
        val sizeChanged = Channel<Unit>(Channel.CONFLATED)
        var unconfirmedReplay = if (socket.confirmsAttachment) StringBuilder() else null
        var acknowledgedSize: Pair<Int, Int>? = null
        var confirmationJob: Job? = null
        var readerJob: Job? = null
        var writerJob: Job? = null
        var resizeJob: Job? = null
    }

    private class PendingDelete {
        var job: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val tabs = mutableListOf<RuntimeTab>()
    private val pendingDeletes = mutableMapOf<PtyHandle, PendingDelete>()
    private val closingSockets = mutableSetOf<Job>()
    private val lock = Any()
    private var nextTabNumber = 1
    private var defaultFontSizeSp: Float = DEFAULT_TERMINAL_FONT_SIZE_SP
    private var serverAvailable = false
    private var disposed = false

    private val _tabList = MutableStateFlow<List<TerminalTabUi>>(emptyList())
    val tabList: StateFlow<List<TerminalTabUi>> = _tabList

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId

    private val _activeVersion = MutableStateFlow(0L)
    val activeVersion: StateFlow<Long> = _activeVersion

    private val _activeConnected = MutableStateFlow(false)
    val activeConnected: StateFlow<Boolean> = _activeConnected

    private val _activeFontSizeSp = MutableStateFlow(DEFAULT_TERMINAL_FONT_SIZE_SP)
    val activeFontSizeSp: StateFlow<Float> = _activeFontSizeSp

    val fallbackEmulator = TerminalEmulator()

    fun activeEmulator(): TerminalEmulator {
        val id = _activeTabId.value
        if (id == null) return fallbackEmulator
        synchronized(lock) {
            return tabs.firstOrNull { it.id == id }?.emulator ?: fallbackEmulator
        }
    }

    /** A viewer may reuse a socket without resolving capabilities or touching the server. */
    fun hasConnectedActiveTab(): Boolean = synchronized(lock) {
        serverAvailable && activeTabLocked()?.state == TerminalTabState.Connected
    }

    fun ensureActiveTab(cwd: String?, directory: String?, onResult: (Boolean) -> Unit = {}) {
        val result = synchronized(lock) {
            val tab = activeTabLocked()
            when {
                disposed -> false
                tab == null && !serverAvailable -> false
                tab == null -> {
                    startCreationLocked(addTabLocked(cwd, directory), removeOnFailure = true, onResult)
                    null
                }
                isConnectingLocked(tab) -> {
                    tab.waiters += onResult
                    null
                }
                serverAvailable && canAutoReconnectLocked(tab) -> {
                    startReconnectLocked(tab, immediate = true, onResult = onResult)
                    null
                }
                else -> true // An existing buffer can be opened while offline or after exit.
            }
        }
        result?.let(onResult)
    }

    fun createTab(cwd: String?, directory: String?, onResult: (Boolean) -> Unit = {}) {
        synchronized(lock) {
            if (serverAvailable) {
                startCreationLocked(addTabLocked(cwd, directory), removeOnFailure = true, onResult)
                return
            }
        }
        onResult(false)
    }

    private fun addTabLocked(cwd: String?, directory: String?): RuntimeTab {
        val tab = RuntimeTab(
            id = UUID.randomUUID().toString(),
            title = "[${nextTabNumber++}]",
            cwd = cwd,
            directory = directory,
            fontSizeSp = defaultFontSizeSp,
        )
        tabs += tab
        _activeTabId.value = tab.id
        return tab
    }

    private fun startCreationLocked(
        tab: RuntimeTab,
        removeOnFailure: Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        val generation = ++tab.generation
        tab.state = TerminalTabState.Starting
        tab.reconnectFailures = 0
        tab.removeIfInterrupted = removeOnFailure
        tab.waiters += onResult
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var created: PtyHandle? = null
            var unbound: Socket? = null
            try {
                synchronized(lock) {
                    if (!isCurrentLocked(tab, generation)) return@launch
                    tab.createInFlight = true
                }
                val pty = try {
                    PtyHandle(transport.create(tab.title, tab.cwd, tab.directory), tab.directory).also { created = it }
                } finally {
                    synchronized(lock) {
                        if (tab.generation == generation) tab.createInFlight = false
                    }
                }
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    if (!isCurrentLocked(tab, generation)) return@launch
                    tab.state = TerminalTabState.Connecting
                    publishStateLocked()
                }
                val socket = transport.connect(pty, cursor = 0L)
                unbound = socket
                currentCoroutineContext().ensureActive()
                val callbacks = synchronized(lock) {
                    if (!isCurrentLocked(tab, generation)) return@launch
                    tab.pty = pty
                    tab.cursor = 0L
                    tab.resetOnAttach = !removeOnFailure
                    unbound = null
                    created = null
                    bindSocketLocked(tab, generation, pty, socket)
                }
                completeConnected(tab, generation, callbacks)
            } catch (e: CancellationException) {
                finishFailedCreation(tab, generation)
                throw e
            } catch (e: Exception) {
                Log.e(WORKSPACE_TAG, "Failed to create tab", e)
                finishFailedCreation(tab, generation)
            } finally {
                created?.let { synchronized(lock) { enqueueDeleteLocked(it) } }
                unbound?.let { withContext(NonCancellable) { closeSocket(it) } }
            }
        }
        tab.connectionJob = job
        publishStateLocked()
        job.start()
    }

    private fun finishFailedCreation(tab: RuntimeTab, generation: Long) {
        val callbacks = synchronized(lock) {
            if (!isCurrentLocked(tab, generation)) return
            if (tab.removeIfInterrupted) removeTabLocked(tab) else tab.state = TerminalTabState.Exited
            finishConnectionLocked(tab)
        }
        complete(callbacks, false)
    }

    fun switchTab(tabId: String) {
        synchronized(lock) {
            if (tabs.none { it.id == tabId }) return
            _activeTabId.value = tabId
            publishStateLocked()
        }
    }

    fun closeTab(tabId: String) {
        val callbacks = synchronized(lock) {
            val tab = tabs.firstOrNull { it.id == tabId } ?: return
            removeTabLocked(tab)
            detachLocked(tab, allowCreateCleanup = true)
            tab.pty?.let(::enqueueDeleteLocked)
            takeWaitersLocked(tab).also { publishStateLocked() }
        }
        complete(callbacks, false)
    }

    private fun removeTabLocked(tab: RuntimeTab) {
        val index = tabs.indexOf(tab)
        tabs.removeAt(index)
        if (_activeTabId.value == tab.id) {
            _activeTabId.value = tabs.getOrNull(index)?.id ?: tabs.lastOrNull()?.id
        }
    }

    fun sendTabInput(tabId: String, input: String) {
        synchronized(lock) {
            val tab = tabs.firstOrNull { it.id == tabId } ?: return
            if (tab.state == TerminalTabState.Connected) tab.attachment?.input?.trySend(input)
        }
    }

    fun clearActiveBuffer() {
        synchronized(lock) {
            val tab = activeTabLocked() ?: return
            tab.emulator.reset()
            _activeVersion.value = tab.emulator.version
        }
    }

    fun setActiveFontSize(fontSizeSp: Float) {
        val clamped = fontSizeSp.coerceIn(6f, 20f)
        synchronized(lock) {
            val tab = activeTabLocked() ?: return
            tab.fontSizeSp = clamped
            if (_activeTabId.value == tab.id) {
                _activeFontSizeSp.value = clamped
            }
        }
    }

    fun setDefaultFontSize(fontSizeSp: Float) {
        val clamped = fontSizeSp.coerceIn(6f, 20f)
        synchronized(lock) {
            defaultFontSizeSp = clamped
            if (activeTabLocked() == null) {
                _activeFontSizeSp.value = clamped
            }
        }
    }

    fun disposeTransport() {
        val (callbacks, closing) = synchronized(lock) {
            if (disposed) return
            disposed = true
            serverAvailable = false
            // Retirement only detaches. Never retry destructive requests with a retired profile.
            stopDeletesLocked()
            pendingDeletes.clear()
            disconnectTabsLocked() to closingSockets.toList()
        }
        complete(callbacks, false)
        scope.launch {
            try {
                closing.joinAll()
            } finally {
                scope.cancel()
            }
        }
    }

    fun setServerAvailable(available: Boolean) {
        val callbacks = synchronized(lock) {
            if (disposed || serverAvailable == available) return
            serverAvailable = available
            if (!available) {
                stopDeletesLocked()
                disconnectTabsLocked()
            } else {
                pendingDeletes.toMap().forEach { (pty, pending) -> scheduleDeleteLocked(pty, pending) }
                tabs.toList().forEach { tab ->
                    if (canAutoReconnectLocked(tab)) {
                        startReconnectLocked(tab, immediate = true)
                    }
                }
                emptyList()
            }
        }
        complete(callbacks, false)
    }

    private fun disconnectTabsLocked(): List<(Boolean) -> Unit> {
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        for (tab in tabs.toList()) {
            detachLocked(tab)
            callbacks += takeWaitersLocked(tab)
            when {
                tab.removeIfInterrupted -> removeTabLocked(tab)
                tab.state == TerminalTabState.Exited -> Unit
                tab.pty == null -> tab.state = TerminalTabState.Exited
                else -> tab.state = TerminalTabState.Disconnected
            }
        }
        publishStateLocked()
        return callbacks
    }

    fun resizeActive(cols: Int, rows: Int) {
        if (cols <= 0 || rows <= 0) return
        val size = cols to rows
        synchronized(lock) {
            val tab = activeTabLocked() ?: return
            if (tab.desiredSize != size) {
                tab.emulator.resize(cols, rows)
                tab.desiredSize = size
                _activeVersion.value = tab.emulator.version
            }
            tab.attachment?.sizeChanged?.trySend(Unit)
        }
    }

    private suspend fun resizeLoop(tab: RuntimeTab, generation: Long, pty: PtyHandle, attachment: Attachment) {
        var failures = 0
        while (true) {
            val settled = synchronized(lock) {
                if (!isCurrentLocked(tab, generation, attachment)) return
                tab.state != TerminalTabState.Connected ||
                    tab.desiredSize == null || tab.desiredSize == attachment.acknowledgedSize
            }
            if (settled) attachment.sizeChanged.receive()
            delay(120)
            // Do not let an older in-flight PUT overwrite the new attachment's acknowledged size.
            val result = tab.resizeMutex.withLock {
                val size = synchronized(lock) {
                    if (!isCurrentLocked(tab, generation, attachment)) return
                    attachment.sizeChanged.tryReceive()
                    if (tab.state != TerminalTabState.Connected) null
                    else tab.desiredSize?.takeUnless { it == attachment.acknowledgedSize }
                } ?: return@withLock null
                currentCoroutineContext().ensureActive()
                val ok = try {
                    transport.resize(pty, size.first, size.second)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(WORKSPACE_TAG, "Failed to resize tab ${tab.id}", e)
                    false
                }
                size to ok
            } ?: continue
            val (size, ok) = result
            synchronized(lock) {
                if (!isCurrentLocked(tab, generation, attachment)) return
                // An unacknowledged request might still have changed the remote size.
                attachment.acknowledgedSize = size.takeIf { ok }
            }
            if (ok) {
                failures = 0
            } else {
                val backoff = RECONNECT_BACKOFF_MS[failures]
                failures = (failures + 1).coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)
                withTimeoutOrNull(backoff) { attachment.sizeChanged.receive() }
            }
        }
    }

    fun recoverTab(tabId: String, onResult: (Boolean) -> Unit = {}) {
        val result = synchronized(lock) {
            val tab = tabs.firstOrNull { it.id == tabId }
            when {
                tab == null || !serverAvailable -> false
                isConnectingLocked(tab) -> {
                    tab.waiters += onResult
                    null
                }
                else -> when (terminalRecoveryAction(tab.state, tab.pty != null)) {
                    TerminalRecoveryAction.None -> true
                    TerminalRecoveryAction.Restart -> {
                        // Keep the exact old handle even if replacement creation wins the race with DELETE.
                        tab.pty?.let(::enqueueDeleteLocked)
                        tab.pty = null
                        startCreationLocked(tab, removeOnFailure = false, onResult)
                        null
                    }
                    TerminalRecoveryAction.Reconnect -> {
                        tab.reconnectFailures = 0
                        startReconnectLocked(tab, immediate = true, onResult = onResult)
                        null
                    }
                }
            }
        }
        result?.let(onResult)
    }

    private fun startReconnectLocked(tab: RuntimeTab, immediate: Boolean, onResult: ((Boolean) -> Unit)? = null) {
        val pty = checkNotNull(tab.pty)
        val backoff = if (immediate) 0L else RECONNECT_BACKOFF_MS[tab.reconnectFailures]
        val generation = ++tab.generation
        tab.state = TerminalTabState.Reconnecting
        onResult?.let { tab.waiters += it }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (backoff > 0) delay(backoff)
            reconnect(tab, generation, pty)
        }
        tab.connectionJob = job
        publishStateLocked()
        job.start()
    }

    private fun bindSocketLocked(
        tab: RuntimeTab,
        generation: Long,
        pty: PtyHandle,
        socket: Socket,
    ): List<(Boolean) -> Unit> {
        val attachment = Attachment(socket)
        tab.attachment = attachment
        tab.connectionJob = null
        tab.removeIfInterrupted = false
        val callbacks = if (socket.confirmsAttachment) {
            attachment.confirmationJob = scope.launch {
                delay(10_000)
                onSocketClosed(tab, generation, attachment, code = null, onlyIfUnconfirmed = true)
            }
            publishStateLocked()
            emptyList()
        } else {
            confirmAttachmentLocked(tab, attachment)
        }
        attachment.writerJob = scope.launch {
            try {
                for (input in attachment.input) {
                    if (!synchronized(lock) { isCurrentLocked(tab, generation, attachment) }) return@launch
                    currentCoroutineContext().ensureActive()
                    socket.send(input)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(WORKSPACE_TAG, "Failed to write terminal input", e)
                onSocketClosed(tab, generation, attachment, code = null)
            }
        }
        attachment.readerJob = scope.launch {
            var code: Int? = null
            try {
                code = socket.read(
                    onCursor = readCursor@{ cursor ->
                        val ready = synchronized(lock) {
                            if (!isCurrentLocked(tab, generation, attachment)) return@readCursor
                            if (attachment.unconfirmedReplay != null) {
                                confirmAttachmentLocked(tab, attachment, cursor)
                            } else {
                                // Legacy sockets may emit a marker, but cannot require it for attachment.
                                if (!socket.confirmsAttachment) tab.cursor = cursor
                                emptyList()
                            }
                        }
                        completeConnected(tab, generation, ready)
                    },
                    onText = readText@{ chunk ->
                        synchronized<Unit>(lock) {
                            if (!isCurrentLocked(tab, generation, attachment)) return@readText
                            val replay = attachment.unconfirmedReplay
                            if (replay != null) {
                                if (chunk.length > MAX_REPLAY_CHARS - replay.length) {
                                    throw IOException("PTY replay exceeded its size limit")
                                }
                                replay.append(chunk)
                            } else {
                                tab.emulator.process(chunk)
                                // Both API versions measure JS string.length (UTF-16), not UTF-8 bytes.
                                tab.cursor += chunk.length
                                if (_activeTabId.value == tab.id) _activeVersion.value = tab.emulator.version
                            }
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(WORKSPACE_TAG, "Tab stream closed: ${tab.id}", e)
            } finally {
                onSocketClosed(tab, generation, attachment, code)
            }
        }
        attachment.resizeJob = scope.launch { resizeLoop(tab, generation, pty, attachment) }
        return callbacks
    }

    private fun confirmAttachmentLocked(
        tab: RuntimeTab,
        attachment: Attachment,
        absoluteCursor: Long? = null,
    ): List<(Boolean) -> Unit> {
        if (tab.state == TerminalTabState.Connected) return emptyList()
        if (tab.resetOnAttach) {
            tab.resetOnAttach = false
            tab.emulator.reset()
        }
        attachment.unconfirmedReplay?.let { replay ->
            // The server can clamp the replay start to its retained window. Commit the delivered
            // suffix once and use the absolute marker, not requested cursor + replay length.
            if (replay.isNotEmpty()) tab.emulator.process(replay.toString())
            tab.cursor = checkNotNull(absoluteCursor)
            attachment.unconfirmedReplay = null
        }
        tab.reconnectFailures = 0
        tab.state = TerminalTabState.Connected
        attachment.confirmationJob?.cancel()
        attachment.confirmationJob = null
        attachment.sizeChanged.trySend(Unit)
        publishStateLocked()
        return takeWaitersLocked(tab)
    }

    private fun onSocketClosed(
        tab: RuntimeTab,
        generation: Long,
        attachment: Attachment,
        code: Int?,
        onlyIfUnconfirmed: Boolean = false,
    ) {
        val callbacks = synchronized(lock) {
            if (!isCurrentLocked(tab, generation, attachment)) return
            if (onlyIfUnconfirmed && tab.state == TerminalTabState.Connected) return
            val waiting = takeWaitersLocked(tab)
            val failedBeforeConfirmation = tab.state != TerminalTabState.Connected
            detachLocked(tab)
            if (code == 4404) {
                // V2 can upgrade an exited PTY, then reject attachment. Keep its DELETE handle.
                tab.state = TerminalTabState.Exited
                publishStateLocked()
            } else {
                retryReconnectLocked(tab, failedBeforeConfirmation)
            }
            waiting
        }
        complete(callbacks, false)
    }

    private suspend fun reconnect(tab: RuntimeTab, generation: Long, pty: PtyHandle) {
        val cursor = synchronized(lock) {
            if (!isCurrentLocked(tab, generation)) return
            tab.cursor
        }
        var unbound: Socket? = null
        try {
            val socket = transport.connect(pty, cursor)
            unbound = socket
            currentCoroutineContext().ensureActive()
            val callbacks = synchronized(lock) {
                if (!isCurrentLocked(tab, generation)) return
                unbound = null
                bindSocketLocked(tab, generation, pty, socket)
            }
            completeConnected(tab, generation, callbacks)
        } catch (e: CancellationException) {
            val callbacks = synchronized(lock) {
                if (!isCurrentLocked(tab, generation)) return
                tab.state = TerminalTabState.Disconnected
                finishConnectionLocked(tab)
            }
            complete(callbacks, false)
            throw e
        } catch (e: Exception) {
            val callbacks = synchronized(lock) {
                if (!isCurrentLocked(tab, generation)) return
                if (isMissingPtyFailure(e)) {
                    tab.pty = null
                    tab.state = TerminalTabState.Exited
                    finishConnectionLocked(tab)
                } else {
                    takeWaitersLocked(tab).also { retryReconnectLocked(tab, failed = true) }
                }
            }
            Log.w(WORKSPACE_TAG, "Unable to reconnect terminal ${tab.id}", e)
            complete(callbacks, false)
        } finally {
            unbound?.let { withContext(NonCancellable) { closeSocket(it) } }
        }
    }

    private fun retryReconnectLocked(tab: RuntimeTab, failed: Boolean) {
        if (failed) tab.reconnectFailures++
        if (tab.reconnectFailures < RECONNECT_BACKOFF_MS.size) {
            startReconnectLocked(tab, immediate = false)
        } else {
            tab.connectionJob = null
            tab.state = TerminalTabState.Disconnected
            publishStateLocked()
        }
    }

    private fun canAutoReconnectLocked(tab: RuntimeTab): Boolean =
        tab.state == TerminalTabState.Disconnected && tab.pty != null &&
            tab.reconnectFailures < RECONNECT_BACKOFF_MS.size

    private fun detachLocked(tab: RuntimeTab, allowCreateCleanup: Boolean = false) {
        tab.generation++
        val attachment = tab.attachment
        tab.attachment = null
        val connectionJob = tab.connectionJob
        tab.connectionJob = null
        if (connectionJob != null) {
            if (allowCreateCleanup && tab.createInFlight) {
                // The server may already have created the process. Let the same job receive its
                // ID and enqueue DELETE, but the invalidated generation may never connect it.
                val deadline = scope.launch {
                    delay(CLOSED_CREATE_GRACE_MS)
                    connectionJob.cancel()
                }
                connectionJob.invokeOnCompletion { deadline.cancel() }
            } else {
                connectionJob.cancel()
            }
        }
        tab.createInFlight = false
        if (attachment == null) return
        attachment.unconfirmedReplay = null
        attachment.input.cancel()
        attachment.sizeChanged.cancel()
        attachment.confirmationJob?.cancel()
        attachment.readerJob?.cancel()
        attachment.writerJob?.cancel()
        attachment.resizeJob?.cancel()
        val closing = scope.launch { closeSocket(attachment.socket) }
        closingSockets += closing
        closing.invokeOnCompletion { synchronized(lock) { closingSockets -= closing } }
    }

    private suspend fun closeSocket(socket: Socket) {
        try {
            withTimeoutOrNull(2_000) { socket.close() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(WORKSPACE_TAG, "Unable to detach terminal transport", e)
        }
    }

    private fun enqueueDeleteLocked(pty: PtyHandle) {
        if (disposed) return
        val pending = pendingDeletes.getOrPut(pty, ::PendingDelete)
        if (serverAvailable) scheduleDeleteLocked(pty, pending)
    }

    private fun scheduleDeleteLocked(pty: PtyHandle, pending: PendingDelete) {
        if (pending.job != null) return
        val deleteJob = scope.launch(start = CoroutineStart.LAZY) {
            val job = currentCoroutineContext()[Job]
            var failure = 0
            try {
                while (synchronized(lock) { serverAvailable && pending.job === job }) {
                    currentCoroutineContext().ensureActive()
                    val acknowledged = try {
                        transport.delete(pty)
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(WORKSPACE_TAG, "Unable to remove terminal", e)
                        false
                    }
                    synchronized(lock) {
                        if (!serverAvailable || pending.job !== job) return@launch
                        if (acknowledged) {
                            pendingDeletes.remove(pty)
                            return@launch
                        }
                    }
                    delay(RECONNECT_BACKOFF_MS[failure])
                    failure = (failure + 1).coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)
                }
            } finally {
                synchronized(lock) { if (pending.job === job) pending.job = null }
            }
        }
        pending.job = deleteJob
        deleteJob.start()
    }

    private fun stopDeletesLocked() {
        pendingDeletes.values.forEach { pending ->
            val job = pending.job
            pending.job = null
            job?.cancel()
        }
    }

    private fun isCurrentLocked(tab: RuntimeTab, generation: Long, attachment: Attachment? = null): Boolean =
        serverAvailable && tab.generation == generation && tab in tabs &&
            (attachment == null || tab.attachment === attachment)

    private fun isConnectingLocked(tab: RuntimeTab): Boolean =
        tab.connectionJob != null || (tab.attachment != null && tab.state != TerminalTabState.Connected)

    private fun takeWaitersLocked(tab: RuntimeTab): List<(Boolean) -> Unit> =
        tab.waiters.toList().also { tab.waiters.clear() }

    private fun finishConnectionLocked(tab: RuntimeTab): List<(Boolean) -> Unit> {
        tab.connectionJob = null
        tab.removeIfInterrupted = false
        publishStateLocked()
        return takeWaitersLocked(tab)
    }

    private fun complete(callbacks: List<(Boolean) -> Unit>, success: Boolean) {
        deliver(callbacks) { success }
    }

    private fun completeConnected(tab: RuntimeTab, generation: Long, callbacks: List<(Boolean) -> Unit>) {
        // A close/offline transition may happen after binding and before callback dispatch.
        deliver(callbacks) { synchronized(lock) { isCurrentLocked(tab, generation) } }
    }

    private fun deliver(callbacks: List<(Boolean) -> Unit>, success: () -> Boolean) {
        for (callback in callbacks) {
            try {
                callback(success())
            } catch (e: Exception) {
                Log.e(WORKSPACE_TAG, "Terminal result callback failed", e)
            }
        }
    }

    private fun activeTabLocked(): RuntimeTab? = tabs.firstOrNull { it.id == _activeTabId.value }

    private fun publishStateLocked() {
        val active = activeTabLocked()
        _activeConnected.value = active?.state == TerminalTabState.Connected
        _activeVersion.value = active?.emulator?.version ?: 0L
        _activeFontSizeSp.value = active?.fontSizeSp ?: defaultFontSizeSp
        _tabList.value = tabs.map { TerminalTabUi(it.id, it.title, it.state, it.pty != null) }
    }
}

internal class TerminalWorkspaceRegistry<Workspace : Any>(
    private val setAvailable: (Workspace, Boolean) -> Unit,
    private val detach: (Workspace) -> Unit,
) {
    private data class ProfileKey(
        val serverId: String,
        val revision: ServerProfileRevision?,
        val connection: ServerConnection,
    )

    private class Profile<Workspace> {
        val workspaces = mutableMapOf<String?, Workspace>()
        var job: Job? = null
        var available = false
    }

    private val lock = Any()
    private val profiles = mutableMapOf<ProfileKey, Profile<Workspace>>()
    // Revisions never become current again. Keep only credential-free markers so late callers
    // cannot recreate a usable old scope or let a stale service start make it available.
    private val retired = mutableSetOf<ServerProfileRevision>()

    fun workspaceFor(
        server: ServerConfig,
        workspaceId: String?,
        create: (ServerConnection) -> Workspace,
    ): Workspace = synchronized(lock) {
        val key = server.profileKey()
        if (key.isRetired()) return@synchronized create(key.connection).also(detach)
        val profile = profiles.getOrPut(key) { Profile() }
        profile.workspaces.getOrPut(workspaceId) {
            create(key.connection).also { setAvailable(it, profile.available) }
        }
    }

    fun connectionStarted(server: ServerConfig, job: Job) = synchronized(lock) {
        val key = server.profileKey()
        if (job.isCancelled || key.isRetired()) return@synchronized
        val profile = profiles.getOrPut(key) { Profile() }
        if (profile.job === job) return@synchronized
        profile.job = job
        profile.publishAvailable(false)
    }

    fun setServerAvailable(server: ServerConfig, job: Job, available: Boolean) = synchronized(lock) {
        val profile = profiles[server.profileKey()] ?: return@synchronized
        if (profile.job === job && job.isActive) profile.publishAvailable(available)
    }

    fun connectionStopped(server: ServerConfig, job: Job) = synchronized(lock) {
        val key = server.profileKey()
        val profile = profiles[key] ?: return@synchronized
        if (profile.job !== job) return@synchronized
        profile.job = null
        profile.publishAvailable(false)
        if (profile.workspaces.isEmpty()) profiles.remove(key)
    }

    fun retireChangedProfiles(previous: Collection<ServerConfig>, current: Collection<ServerConfig>) {
        val byId = current.groupBy(ServerConfig::id)
        for (server in previous) {
            val latest = byId[server.id]?.singleOrNull()
            if (latest?.profileKey() != server.profileKey()) retireProfile(server)
        }
    }

    fun retireProfile(server: ServerConfig) = synchronized(lock) {
        val key = server.profileKey()
        val revision = key.revision
        if (revision != null) {
            retired.add(revision)
            // A saved revision represents exactly one connection. Do not leave any alternate
            // transport scopes for that revision attached if a caller supplied a wrong connection.
            removeMatchingProfiles { it.revision == revision }
        } else {
            removeMatchingProfiles { it == key }
        }
    }

    fun clearForServer(serverId: String) = synchronized(lock) {
        removeMatchingProfiles { it.serverId == serverId }
    }

    private fun removeMatchingProfiles(matches: (ProfileKey) -> Boolean) {
        val removed = profiles.keys.filter(matches)
        removed.forEach { key -> profiles.remove(key)?.workspaces?.values?.forEach(detach) }
    }

    private fun Profile<Workspace>.publishAvailable(value: Boolean) {
        if (available == value) return
        available = value
        workspaces.values.toList().forEach { setAvailable(it, value) }
    }

    private fun ServerConfig.profileKey() = ProfileKey(
        id, savedProfileRevision(), ServerConnection.from(url, username, password),
    )

    private fun ProfileKey.isRetired(): Boolean = revision != null && revision in retired
}

internal object ServerTerminalRegistry {
    private val registry = TerminalWorkspaceRegistry(
        ServerTerminalWorkspace::setServerAvailable, ServerTerminalWorkspace::disposeTransport,
    )

    fun workspaceFor(server: ServerConfig, api: OpenCodeApi, workspaceId: String? = null): ServerTerminalWorkspace {
        return registry.workspaceFor(server, workspaceId) { ServerTerminalWorkspace(api, it, workspaceId) }
    }

    fun connectionStarted(server: ServerConfig, job: Job) = registry.connectionStarted(server, job)

    fun setServerAvailable(server: ServerConfig, job: Job, available: Boolean) =
        registry.setServerAvailable(server, job, available)

    fun connectionStopped(server: ServerConfig, job: Job) = registry.connectionStopped(server, job)

    fun retireChangedProfiles(previous: Collection<ServerConfig>, current: Collection<ServerConfig>) =
        registry.retireChangedProfiles(previous, current)

    fun retireProfile(server: ServerConfig) = registry.retireProfile(server)

    fun clearForServer(serverId: String) = registry.clearForServer(serverId)
}
