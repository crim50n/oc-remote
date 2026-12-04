package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.BackgroundCommandsApi
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/**
 * Active-screen-only observer. SSE signals are hints to re-read authoritative state; polling
 * recovers missed ephemeral events and works while the parent session itself is idle.
 */
internal class BackgroundCommandsController(
    private val scope: CoroutineScope,
    private val backend: BackgroundCommandsBackend,
    private val ownerLocationRevision: (String) -> Long = { 0L },
    private val isCurrent: (BackgroundCommandsBinding) -> Boolean = { true },
) : BackgroundCommandPageActions {
    private val mutable = MutableStateFlow(BackgroundCommandsState())
    val state = mutable.asStateFlow()
    private var binding: BackgroundCommandsBinding? = null
    private var lastBinding: BackgroundCommandsBinding? = null
    private var generation = 0L
    private var worker: Job? = null
    private var detail: Job? = null
    private var cancellationSupport: Job? = null
    private var cancellation: Job? = null
    private var dispatchedCancellation: BackgroundCommandKey? = null
    private var selectionVersion = 0L
    private var detailVersion = 0L
    private data class DetailRequest(val generation: Long, val selected: BackgroundCommandKey, val cursor: Long)
    private var detailRequest: DetailRequest? = null
    private var nextChild = 0
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun bind(value: BackgroundCommandsBinding?, signals: Flow<Unit> = emptyFlow()) {
        if (binding == value) return
        binding = value
        val token = ++generation
        detailVersion++
        worker?.cancel()
        detail?.cancel()
        cancellationSupport?.cancel()
        cancellationSupport = null
        val dispatched = dispatchedCancellation
        dispatchedCancellation = null
        cancellation?.cancel()
        if (dispatched != null) mutable.update {
            it.copy(cancellationStatuses = it.cancellationStatuses +
                (dispatched to BackgroundCommandCancellationStatus.UNCONFIRMED))
        }
        while (wake.tryReceive().isSuccess) Unit
        if (value == null) {
            mutable.update { it.copy(connected = false, refreshing = false, detailLoading = false,
                items = it.items.map { item -> item.copy(observed = false, ownerDirectory = null) }, output = null,
                cancellationSupported = null, cancelConfirmation = null,
                cancellationStatuses = it.cancellationStatuses.filterValues { status ->
                    status != BackgroundCommandCancellationStatus.SUBMITTING
                }) }
            return
        }
        // A new connection/screen epoch retires requests, but does not change which session the
        // viewer is for. Keep the passive panel and require fresh observations before acting.
        if (lastBinding?.copy(connectionRevision = value.connectionRevision, screenRevision = value.screenRevision) != value)
            mutable.value = BackgroundCommandsState()
        lastBinding = value
        nextChild = 0
        mutable.update { it.copy(connected = true, supported = null, refreshFailed = false,
            items = it.items.map { item -> item.copy(observed = false, ownerDirectory = null) },
            refreshing = false, detailLoading = false, output = null,
            cancellationSupported = null, cancelConfirmation = null,
            cancellationStatuses = it.cancellationStatuses.filterValues { status ->
                status != BackgroundCommandCancellationStatus.SUBMITTING
            }) }
        if (mutable.value.open) loadCancellationSupport()
        worker = scope.launch {
            launch { signals.collect { wake.trySend(Unit) } }
            while (isActive) {
                try {
                    withTimeout(12_000) { reconcile(value, token) }
                } catch (e: TimeoutCancellationException) {
                    if (current(value, token)) mutable.update { it.copy(refreshing = false, refreshFailed = true,
                        items = it.items.map { item -> item.copy(observed = false) }) }
                    Log.e("BackgroundCommands", "Background command reconciliation timed out", e)
                }
                withTimeoutOrNull(if (mutable.value.open) 5_000L else 15_000L) { wake.receive() }
                // Coalesce ephemeral shell events instead of issuing one request per frame.
                delay(250)
            }
        }
    }

    private fun current(value: BackgroundCommandsBinding, token: Long) =
        binding == value && generation == token && isCurrent(value)

    private suspend fun reconcile(value: BackgroundCommandsBinding, token: Long) {
        if (!current(value, token)) return
        mutable.update { it.copy(refreshing = true) }
        try {
            val jobs = backend.list(value)
            if (!current(value, token)) return
            val owners = jobs?.mapTo(mutableSetOf(value.parentSessionId)) { it.sessionId }
            if (owners != null) {
                val oldOwners = mutable.value.items.map { it.job.sessionId }.toSet() - owners
                if (oldOwners.isNotEmpty()) owners += backend.retainedOwners(value, oldOwners)
                if (!current(value, token)) return
            }
            mutable.update { state ->
                val items = if (jobs == null) state.items.map { item -> item.copy(observed = false) }
                    else {
                        // Keep retired jobs only while their owner still has verified membership
                        // in this snapshot (the displayed session itself is always in scope).
                        mergeBackgroundCommands(state.items.filter { it.job.sessionId in requireNotNull(owners) }, jobs)
                    }
                val keys = items.mapTo(mutableSetOf()) { it.job.key }
                state.copy(supported = jobs != null, refreshFailed = false, items = items,
                    cancellationStatuses = state.cancellationStatuses.filter { (key, status) ->
                        key in keys || status == BackgroundCommandCancellationStatus.SUBMITTING
                    })
            }
            if (jobs == null) return
            val candidates = mutable.value.items.filter {
                it.status in setOf(BackgroundCommandStatus.RUNNING, BackgroundCommandStatus.UNKNOWN,
                    BackgroundCommandStatus.COMPLETED)
            }
            // Resolve a bounded round-robin subset; shell exit code, not the Job completion
            // status, distinguishes failed commands from successful ones.
            val selected = mutable.value.selected
            val prioritized = candidates.firstOrNull { it.job.key == selected }
            val rotating = candidates.filter { it.job.key != selected }
            nextChild = if (rotating.isEmpty()) 0 else nextChild % rotating.size
            val rotated = rotating.drop(nextChild) + rotating.take(nextChild)
            val reads = prioritized?.let { listOf(it) }.orEmpty() +
                rotated.take(if (prioritized == null) 8 else 7)
            for (item in reads) {
                // The selected slot does not consume a position in the rotating pool.
                // Keep the cursor bounded when candidates/selection change between passes.
                if (item.job.key != selected && rotating.isNotEmpty())
                    nextChild = (nextChild + 1) % rotating.size
                try {
                    val target = backend.resolve(value, item.job)
                    if (!current(value, token)) return
                    mutable.update { state -> state.copy(items = state.items.map {
                        if (it.job.sameRunAs(item.job)) it.copy(shell = target.shell, ownerDirectory = target.directory)
                        else it
                    }) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    Log.e("BackgroundCommands", "Background shell status unavailable", e)
                    if (current(value, token)) mutable.update { state -> state.copy(items = state.items.map {
                        if (it.job.sameRunAs(item.job)) it.copy(ownerDirectory = null) else it
                    }) }
                }
            }
            if (mutable.value.open && mutable.value.selected != null) loadOutput(automatic = true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("BackgroundCommands", "Unable to refresh background commands", e)
            if (current(value, token)) mutable.update { it.copy(refreshFailed = true,
                items = it.items.map { item -> item.copy(observed = false) }) }
        } finally {
            if (current(value, token)) mutable.update { it.copy(refreshing = false) }
        }
    }

    fun open() { mutable.update { it.copy(open = true) }; refresh() }

    fun openRunning(key: BackgroundCommandKey): Boolean = openCommand(key, requireRunning = true)

    override fun openCommand(key: BackgroundCommandKey, requireRunning: Boolean): Boolean {
        val value = binding ?: return false
        val state = mutable.value
        val items = if (requireRunning) state.runningItems else state.overviewItems
        if (state.open || !current(value, generation) || !state.connected || state.supported != true ||
            items.none { it.job.key == key }
        ) return false
        mutable.update { it.copy(open = true) }
        select(key)
        wake.trySend(Unit)
        loadCancellationSupport()
        return true
    }

    fun close() {
        selectionVersion++
        detailVersion++
        detail?.cancel()
        mutable.update { it.copy(open = false, selected = null, output = null, detailLoading = false,
            cancelConfirmation = null) }
    }

    override fun close(key: BackgroundCommandKey) {
        if (mutable.value.selected == key) close()
    }
    fun refresh() {
        wake.trySend(Unit)
        if (mutable.value.open) loadCancellationSupport()
        if (mutable.value.selected != null) loadOutput()
    }
    fun select(key: BackgroundCommandKey?) {
        selectionVersion++
        detailVersion++
        detail?.cancel()
        mutable.update { it.copy(selected = key, output = null, outputStart = 0, previousCursors = emptyList(),
            outputUnavailable = false, detailLoading = false, cancelConfirmation = null) }
        if (key != null) loadOutput()
    }

    private fun loadCancellationSupport() {
        val value = binding ?: return
        val token = generation
        if (!current(value, token) || mutable.value.cancellationSupported != null ||
            cancellationSupport?.isActive == true
        ) return
        cancellationSupport = scope.launch {
            try {
                val supported = withTimeout(5_000) { backend.supportsCancellation(value) }
                if (current(value, token)) mutable.update { it.copy(cancellationSupported = supported) }
            } catch (e: TimeoutCancellationException) {
                Log.e("BackgroundCommands", "Background job capability read timed out", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("BackgroundCommands", "Background job capability unavailable", e)
            }
        }
    }

    override fun requestCancel(shown: BackgroundCommandItem) {
        val value = binding ?: return
        val state = mutable.value
        val key = shown.job.key
        if (!current(value, generation) || !state.canCancel(key)) return
        val item = state.verifiedRunning(key) ?: return
        val directory = item.ownerDirectory ?: return
        if (!item.job.sameRunAs(shown.job) || directory != shown.ownerDirectory) return
        mutable.update { it.copy(cancelConfirmation = BackgroundCommandCancellationTarget(
            item.job, directory, ownerLocationRevision(item.job.sessionId),
        )) }
    }

    override fun dismissCancel(target: BackgroundCommandCancellationTarget) {
        mutable.update { if (it.cancelConfirmation === target) it.copy(cancelConfirmation = null) else it }
    }

    override fun dismissConfirmation(key: BackgroundCommandKey): Boolean {
        val target = mutable.value.cancelConfirmation?.takeIf { it.job.key == key } ?: return false
        dismissCancel(target)
        return true
    }

    override fun confirmCancel(target: BackgroundCommandCancellationTarget) {
        val value = binding ?: return
        val token = generation
        val selection = selectionVersion
        val key = target.job.key
        fun currentSelection(): Boolean {
            val state = mutable.value
            val item = state.verifiedRunning(key)
            return current(value, token) && selectionVersion == selection && state.open && state.selected == key &&
                state.connected && state.supported == true && state.cancellationSupported == true &&
                item != null && item.job.sameRunAs(target.job) && item.ownerDirectory == target.ownerDirectory &&
                ownerLocationRevision(target.job.sessionId) == target.ownerLocationRevision
        }
        val state = mutable.value
        if (state.cancelConfirmation !== target) return
        if (!state.canCancel(key) || !currentSelection()) {
            dismissCancel(target)
            return
        }
        mutable.update { it.copy(cancelConfirmation = null, cancellationStatuses = it.cancellationStatuses +
            (key to BackgroundCommandCancellationStatus.SUBMITTING)) }
        cancellation = scope.launch {
            var dispatched = false
            fun failure() = if (dispatched) BackgroundCommandCancellationStatus.UNCONFIRMED
                else BackgroundCommandCancellationStatus.NOT_VERIFIED
            val status = try {
                when (withTimeout(12_000) {
                    if (!currentSelection()) return@withTimeout BackgroundCommandsApi.CancelResult.NOT_VERIFIED
                    backend.cancel(value, target) {
                        if (!currentSelection()) false else {
                            dispatched = true
                            dispatchedCancellation = key
                            true
                        }
                    }
                }) {
                    BackgroundCommandsApi.CancelResult.ACKNOWLEDGED -> BackgroundCommandCancellationStatus.REQUESTED
                    BackgroundCommandsApi.CancelResult.NOT_VERIFIED -> BackgroundCommandCancellationStatus.NOT_VERIFIED
                    BackgroundCommandsApi.CancelResult.UNSUPPORTED -> BackgroundCommandCancellationStatus.UNSUPPORTED
                    BackgroundCommandsApi.CancelResult.REJECTED -> BackgroundCommandCancellationStatus.REJECTED
                }
            } catch (e: TimeoutCancellationException) {
                Log.e("BackgroundCommands", "Background job cancellation timed out", e)
                failure()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("BackgroundCommands", "Unable to cancel background job", e)
                failure()
            }
            if (!current(value, token)) return@launch
            dispatchedCancellation = null
            mutable.update { it.copy(cancellationStatuses = it.cancellationStatuses + (key to status),
                cancellationSupported = if (status == BackgroundCommandCancellationStatus.UNSUPPORTED) false
                    else it.cancellationSupported) }
            // An acknowledgement may be a no-op if the job already finished. Only the observed
            // job/shell data updates the actual execution status, not this request result.
            wake.trySend(Unit)
        }
    }
    override fun nextPage() {
        val old = mutable.value
        val output = old.output ?: return
        if (output.cursor <= old.outputStart || output.cursor >= output.size) return
        mutable.update { it.copy(outputStart = output.cursor, previousCursors = (it.previousCursors + it.outputStart).takeLast(128),
            output = null) }
        loadOutput()
    }
    override fun previousPage() {
        val old = mutable.value
        val cursor = old.previousCursors.lastOrNull() ?: return
        mutable.update { it.copy(outputStart = cursor, previousCursors = it.previousCursors.dropLast(1), output = null) }
        loadOutput()
    }

    private fun loadOutput(automatic: Boolean = false) {
        val value = binding ?: return
        val token = generation
        val selected = mutable.value.selected ?: return
        val job = mutable.value.overviewItems.firstOrNull { it.job.key == selected }?.job ?: return
        val cursor = mutable.value.outputStart
        val identity = DetailRequest(token, selected, cursor)
        // Periodic/SSE reconciliation may be faster than a healthy bounded output read.
        // Only deliberate retry or a changed target/page may replace that in-flight request.
        if (automatic && detail?.isActive == true && detailRequest == identity) return
        val request = ++detailVersion
        detail?.cancel()
        detailRequest = identity
        fun valid() = detailVersion == request && current(value, token) && mutable.value.open &&
            mutable.value.selected == selected && mutable.value.outputStart == cursor &&
            mutable.value.overviewItems.any { it.job.key == selected }
        if (!valid()) return
        detail = scope.launch {
            mutable.update { it.copy(detailLoading = true, outputUnavailable = false) }
            try {
                withTimeout(12_000) {
                    val target = backend.resolve(value, job)
                    if (!valid()) return@withTimeout
                    val output = backend.output(value, target, cursor)
                    if (!valid()) return@withTimeout
                    mutable.update { state -> state.copy(output = output, items = state.items.map {
                        if (it.job.sameRunAs(job)) it.copy(shell = target.shell, ownerDirectory = target.directory) else it
                    }) }
                }
            } catch (e: TimeoutCancellationException) {
                if (valid()) mutable.update { it.copy(outputUnavailable = true, output = null) }
                Log.e("BackgroundCommands", "Background shell output timed out", e)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("BackgroundCommands", "Background shell output unavailable", e)
                if (valid()) mutable.update { it.copy(outputUnavailable = true, output = null) }
            } finally {
                if (valid()) mutable.update { it.copy(detailLoading = false) }
            }
        }
    }
}
