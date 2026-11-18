package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.FileTransfer
import dev.minios.ocremote.domain.model.GlobalFileTransfer
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.GlobalTransferStage
import dev.minios.ocremote.domain.model.TransferFailure
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal data class TransferResult(val uri: String? = null, val mime: String? = null)
internal class TransferConnectionChanged : Exception()
internal enum class TransferStop { COMPLETE, INTERRUPTED, PAUSE, CANCEL }
internal data class TransferRecovery(
    val durable: Boolean = false,
    val bytes: Long = 0,
    val total: Long? = null,
    val canResume: Boolean = false,
    val canPause: Boolean = false,
    val restartRequired: Boolean = false,
    val requiresDestination: Boolean? = null,
    val localComplete: Boolean = false,
    val stage: GlobalTransferStage = GlobalTransferStage.TRANSFERRING,
)

/** Process-local, bounded, FIFO serial execution. A terminal entry is published only after cleanup. */
internal class GlobalTransferQueue<R>(
    private val scope: CoroutineScope,
    private val foreground: TransferForeground,
    private val execute: suspend (R, (Long, Long?) -> Unit) -> TransferResult,
    private val renew: (R, String?) -> R?,
    private val onError: (Exception) -> Unit,
    private val maxActive: Int = 8,
    private val maxRecent: Int = 20,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val recovery: (R) -> TransferRecovery = { TransferRecovery() },
    private val settled: suspend (R, TransferStop) -> Unit = { _, _ -> },
    private val removed: (GlobalFileTransfer) -> Unit = {},
) {
    private data class Entry<R>(var state: GlobalFileTransfer, var request: R?, var job: Job? = null,
        var bytes: Long = 0, var total: Long? = null, var lastPublish: Long? = null,
        var forcedFailure: TransferFailure? = null, var progressUpdate: Job? = null)
    private val lock = Any()
    private val entries = linkedMapOf<String, Entry<R>>()
    private var tail = CompletableDeferred<Unit>().apply { complete(Unit) }
    private val _transfers = MutableStateFlow<List<GlobalFileTransfer>>(emptyList())
    val transfers = _transfers.asStateFlow()

    fun enqueue(ownerId: String, name: String, kind: TransferKind, request: R, requiresDestination: Boolean,
        mime: String? = null, id: String = UUID.randomUUID().toString(), editorOnly: Boolean = false): String? = synchronized(lock) {
        if (entries.values.count { it.state.active } >= maxActive) return@synchronized null
        require(id !in entries)
        val entry = Entry(GlobalFileTransfer(id, ownerId, FileTransfer(name, kind, mime = mime),
            requiresDestination = requiresDestination, editorOnly = editorOnly), request)
        entries[id] = entry
        applyRecovery(entry, terminal = false)
        startEntry(entry)
        id
    }

    fun request(id: String): R? = synchronized(lock) { entries[id]?.request }
    fun replaceRequest(id: String, request: R) = synchronized(lock) {
        entries[id]?.let { it.request = request }
    }

    fun restore(id: String, ownerId: String, file: FileTransfer, request: R, paused: Boolean,
        completed: Boolean = false, cleanupIncomplete: Boolean = false, editorOnly: Boolean = false) = synchronized(lock) {
        if (id !in entries) {
            val entry = Entry(GlobalFileTransfer(id, ownerId,
                file.copy(phase = if (completed) TransferPhase.COMPLETED else TransferPhase.FAILED),
                status = if (completed) GlobalTransferStatus.COMPLETED else if (paused) GlobalTransferStatus.PAUSED else GlobalTransferStatus.INTERRUPTED,
                canRetry = !completed, canRestart = !completed, cleanupIncomplete = cleanupIncomplete,
                editorOnly = editorOnly), request)
            entries[id] = entry
            applyRecovery(entry, terminal = true)
            publish()
        }
    }

    fun refresh(id: String) = synchronized(lock) {
        entries[id]?.let { applyRecovery(it, terminal = !it.state.active); publish() }
    }
    fun warnCleanup(id: String) = synchronized(lock) {
        entries[id]?.let { it.state = it.state.copy(cleanupIncomplete = true); publish() }
    }
    fun warnRequestCleanup(request: R) = synchronized(lock) {
        entries.values.firstOrNull { it.request === request }?.let {
            it.state = it.state.copy(cleanupIncomplete = true); publish()
        }
    }
    fun requireRequestDestination(request: R) = synchronized(lock) {
        entries.values.firstOrNull { it.request === request }?.let {
            it.state = it.state.copy(requiresDestination = true); publish()
        }
    }

    fun relaunch(id: String, request: R, resetBytes: Boolean): Boolean = synchronized(lock) {
        val entry = entries[id] ?: return@synchronized false
        if (!entry.state.canRetry || entry.job != null || entries.values.count { it.state.active } >= maxActive) return@synchronized false
        entry.request = request
        requeue(entry, resetBytes)
        true
    }

    fun retry(id: String, destination: String? = null): Boolean = synchronized(lock) {
        val entry = entries[id] ?: return@synchronized false
        if (!entry.state.canRetry || entry.job != null || entries.values.count { it.state.active } >= maxActive) return@synchronized false
        if (entry.state.requiresDestination && destination == null) return@synchronized false
        val request = entry.request?.let { renew(it, destination) } ?: return@synchronized false
        entry.request = request
        requeue(entry, resetBytes = true)
        true
    }

    private fun requeue(entry: Entry<R>, resetBytes: Boolean) {
        cancelProgressUpdate(entry)
        entries.remove(entry.state.id)
        entries[entry.state.id] = entry
        val retained = recovery(requireNotNull(entry.request))
        entry.bytes = if (resetBytes) 0 else retained.bytes
        entry.total = if (resetBytes) null else retained.total
        entry.lastPublish = null; entry.forcedFailure = null
        entry.state = entry.state.copy(file = entry.state.file.copy(phase = TransferPhase.PREPARING,
            bytes = entry.bytes, total = entry.total, uri = null),
            status = GlobalTransferStatus.QUEUED, failure = null, canRetry = false, cancelRequested = false, pauseRequested = false,
            canResume = false, canRestart = false, canPause = false,
            attempt = entry.state.attempt + 1)
        applyRecovery(entry, terminal = false)
        startEntry(entry)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startEntry(entry: Entry<R>, cleanupOnly: Boolean = false) {
        try {
            if (!cleanupOnly) foreground.start(entry.state.id)
        } catch (e: Exception) {
            onError(e)
            foreground.finished(entry.state.id)
            entry.state = entry.state.copy(status = GlobalTransferStatus.FAILED,
                file = entry.state.file.copy(phase = TransferPhase.FAILED),
                failure = TransferFailure.START_REJECTED, canRetry = true)
            applyRecovery(entry, terminal = true)
            publish()
            return
        }
        var result: TransferResult? = null
        var failure: TransferFailure? = null
        var settledStop: TransferStop? = null
        var acknowledged = false
        val predecessor = tail
        val retired = CompletableDeferred<Unit>()
        tail = retired
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            try {
                if (cleanupOnly) return@launch
                predecessor.await()
                withTimeout(15_000) { foreground.awaitReady(entry.state.id) }
                acknowledged = true
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    entry.state = entry.state.copy(status = GlobalTransferStatus.RUNNING)
                    publish()
                }
                val operationContext = currentCoroutineContext()
                result = execute(requireNotNull(entry.request)) { bytes, total ->
                    operationContext.ensureActive()
                    synchronized(lock) {
                        entry.bytes = bytes.coerceAtLeast(0)
                        entry.total = total?.takeIf { it >= 0 }
                        val now = clockMs()
                        val elapsed = (now - (entry.lastPublish ?: now)).coerceAtLeast(0)
                        // Announce new size information and received completion immediately. A
                        // trailing update also publishes the last chunk if the network goes quiet.
                        val boundary = entry.lastPublish == null || entry.total != entry.state.file.total ||
                            (entry.state.file.bytes == 0L && entry.bytes > 0L) ||
                            (entry.total != null && entry.bytes >= requireNotNull(entry.total))
                        if (boundary || elapsed >= 250) publishProgress(entry, now)
                        else if (entry.progressUpdate == null) {
                            val update = scope.launch(start = CoroutineStart.LAZY) {
                                delay((250 - elapsed).coerceIn(1, 250))
                                val scheduled = currentCoroutineContext()[Job]
                                synchronized(lock) {
                                    if (entry.progressUpdate === scheduled) {
                                        entry.progressUpdate = null
                                        if (entry.state.status == GlobalTransferStatus.RUNNING) publishProgress(entry, clockMs())
                                    }
                                }
                            }
                            entry.progressUpdate = update
                            update.start()
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                failure = if (acknowledged) TransferFailure.IO else TransferFailure.START_REJECTED
                onError(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failure = when {
                    !acknowledged -> TransferFailure.START_REJECTED
                    e is TransferConnectionChanged -> TransferFailure.CONNECTION_CHANGED
                    else -> TransferFailure.IO
                }
                if (e is TransferRestartRequired) failure = TransferFailure.REPRESENTATION_CHANGED
                if (e is TransferDestinationRequired) failure = TransferFailure.DESTINATION_REQUIRED
                if (e is TransferStorageLimit) failure = if (e is TransferCacheLimit) TransferFailure.CACHE_LIMIT
                    else TransferFailure.STORAGE_LIMIT
                onError(e)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        val reason = synchronized(lock) { when {
                            entry.state.cancelRequested -> TransferStop.CANCEL
                            entry.state.pauseRequested -> TransferStop.PAUSE
                            result != null -> TransferStop.COMPLETE
                            else -> TransferStop.INTERRUPTED
                        } }
                        settledStop = reason
                        entry.request?.let { settled(it, reason) }
                        if (reason == TransferStop.CANCEL) {
                            failure = null
                            synchronized(lock) { entry.forcedFailure = null }
                        } else if (reason == TransferStop.PAUSE && synchronized(lock) { entry.forcedFailure == null }) {
                            failure = null
                        }
                    } catch (e: Exception) { failure = TransferFailure.IO; result = null; onError(e) }
                }
            }
        }
        entry.job = job
        job.invokeOnCompletion { cause -> synchronized(lock) {
            cancelProgressUpdate(entry)
            entry.job = null
            // Cancel can supersede Pause while its descriptor checkpoint is still being fsynced.
            // Do not acknowledge CANCELED until the newer delete intent has actually settled.
            val newerStop = when {
                entry.state.cancelRequested -> TransferStop.CANCEL
                entry.state.pauseRequested -> TransferStop.PAUSE
                else -> null
            }
            if (entry.state.durable && newerStop != null && settledStop != newerStop) {
                entry.forcedFailure = null
                entry.state = entry.state.copy(status = GlobalTransferStatus.QUEUED, failure = null,
                    canRetry = false, canPause = false, canResume = false, canRestart = false)
                startEntry(entry, cleanupOnly = true)
                scope.launch(start = CoroutineStart.UNDISPATCHED) { predecessor.await(); retired.complete(Unit) }
                return@synchronized
            }
            val delivered = result != null && !entry.state.cancelRequested && !entry.state.pauseRequested
            val error = if (delivered) null else entry.forcedFailure ?: failure
            val status = when {
                error != null -> GlobalTransferStatus.FAILED
                entry.state.pauseRequested -> GlobalTransferStatus.PAUSED
                entry.state.cancelRequested -> GlobalTransferStatus.CANCELED
                result != null -> GlobalTransferStatus.COMPLETED
                cause is CancellationException -> GlobalTransferStatus.CANCELED
                else -> GlobalTransferStatus.FAILED
            }
            val canceledDurable = status == GlobalTransferStatus.CANCELED && entry.state.durable
            entry.state = entry.state.copy(status = status, failure = error,
                canRetry = status in listOf(GlobalTransferStatus.FAILED, GlobalTransferStatus.PAUSED) ||
                    (status == GlobalTransferStatus.CANCELED && !canceledDurable),
                canRestart = status != GlobalTransferStatus.COMPLETED,
                remoteMutationUncertain = status != GlobalTransferStatus.COMPLETED &&
                    (entry.state.remoteMutationUncertain || (entry.state.file.kind == TransferKind.UPLOAD &&
                        acknowledged && error != TransferFailure.CONNECTION_CHANGED)),
                file = entry.state.file.copy(bytes = entry.bytes, total = entry.total,
                    phase = if (status == GlobalTransferStatus.COMPLETED) TransferPhase.COMPLETED else TransferPhase.FAILED,
                    uri = result?.uri.takeIf { status == GlobalTransferStatus.COMPLETED },
                    mime = result?.mime.takeIf { status == GlobalTransferStatus.COMPLETED } ?: entry.state.file.mime))
            applyRecovery(entry, terminal = true)
            if ((status == GlobalTransferStatus.COMPLETED && !entry.state.durable) || canceledDurable) entry.request = null
            foreground.finished(entry.state.id)
            publish()
            // Canceled queued entries may finish before their predecessor. Keep their turn chained,
            // otherwise a third request could overtake the still-running first operation.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { predecessor.await(); retired.complete(Unit) }
        } }
        publish()
    }

    // Caller holds lock; stale timers cannot publish into a restarted or completed attempt.
    private fun cancelProgressUpdate(entry: Entry<R>) {
        entry.progressUpdate?.cancel()
        entry.progressUpdate = null
    }

    private fun publishProgress(entry: Entry<R>, now: Long) {
        cancelProgressUpdate(entry)
        entry.lastPublish = now
        entry.state = entry.state.copy(file = entry.state.file.copy(
            phase = TransferPhase.RUNNING, bytes = entry.bytes, total = entry.total))
        applyRecovery(entry, terminal = false)
        publish()
    }

    fun cancel(id: String) = synchronized(lock) {
        val entry = entries[id] ?: return@synchronized
        if (entry.state.active && !entry.state.cancelRequested) {
            entry.state = entry.state.copy(cancelRequested = true, pauseRequested = false)
            publish()
            entry.job?.cancel()
        } else if (!entry.state.active && entry.state.durable) {
            entry.forcedFailure = null
            entry.state = entry.state.copy(status = GlobalTransferStatus.QUEUED, failure = null,
                cancelRequested = true, pauseRequested = false, canRetry = false, canResume = false, canRestart = false, canPause = false)
            startEntry(entry, cleanupOnly = true)
        }
    }
    fun pause(id: String): Boolean = synchronized(lock) {
        val entry = entries[id] ?: return@synchronized false
        if (!entry.state.active || !entry.state.canPause || entry.state.cancelRequested || entry.state.pauseRequested ||
            entry.forcedFailure != null) return@synchronized false
        entry.state = entry.state.copy(pauseRequested = true)
        publish(); entry.job?.cancel()
        true
    }
    fun dismiss(id: String) = synchronized(lock) {
        if (entries[id]?.state?.active == false) {
            entries.remove(id)?.let { removed(it.state) }
            publish()
        }
    }
    fun failActive(reason: TransferFailure) = synchronized(lock) {
        entries.values.filter { it.state.active && !it.state.cancelRequested && !it.state.pauseRequested }
            .forEach { it.forcedFailure = it.forcedFailure ?: reason; it.job?.cancel() }
    }
    fun fail(ids: Set<String>, reason: TransferFailure) = synchronized(lock) {
        entries.values.filter { it.state.id in ids && it.state.active && !it.state.cancelRequested && !it.state.pauseRequested }
            .forEach { it.forcedFailure = it.forcedFailure ?: reason; it.job?.cancel() }
    }
    fun stopIfIdle(stop: () -> Unit): Boolean = synchronized(lock) {
        if (entries.values.any { it.state.active }) false else { stop(); true }
    }
    private fun publish() {
        val terminal = entries.values.filter { !it.state.active && !it.state.durable }
        terminal.take((terminal.size - maxRecent).coerceAtLeast(0)).forEach {
            entries.remove(it.state.id); removed(it.state)
        }
        _transfers.value = entries.values.map { it.state }
    }

    private fun applyRecovery(entry: Entry<R>, terminal: Boolean) {
        val info = entry.request?.let(recovery) ?: TransferRecovery()
        val canceled = entry.state.status == GlobalTransferStatus.CANCELED
        val failed = entry.state.status in listOf(GlobalTransferStatus.FAILED, GlobalTransferStatus.INTERRUPTED,
            GlobalTransferStatus.PAUSED, GlobalTransferStatus.RESTART_REQUIRED)
        entry.state = entry.state.copy(durable = info.durable, durableBytes = info.bytes,
            canPause = info.canPause && entry.state.active,
            canResume = info.canResume && !entry.state.active && entry.state.canRetry,
            canRestart = entry.state.canRetry, localComplete = info.localComplete, stage = info.stage,
            requiresDestination = info.requiresDestination ?: entry.state.requiresDestination,
            status = when {
                terminal && failed && info.restartRequired -> GlobalTransferStatus.RESTART_REQUIRED
                terminal && entry.state.status == GlobalTransferStatus.FAILED && info.durable -> GlobalTransferStatus.INTERRUPTED
                else -> entry.state.status
            },
            file = if (info.durable && !canceled && (terminal || info.stage == GlobalTransferStage.SAVING))
                entry.state.file.copy(bytes = info.bytes, total = info.total)
                else entry.state.file)
    }
}
