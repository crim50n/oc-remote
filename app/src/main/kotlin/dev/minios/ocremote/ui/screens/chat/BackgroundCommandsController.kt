package dev.minios.ocremote.ui.screens.chat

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
    private val isCurrent: (BackgroundCommandsBinding) -> Boolean = { true },
) {
    private val mutable = MutableStateFlow(BackgroundCommandsState())
    val state = mutable.asStateFlow()
    private var binding: BackgroundCommandsBinding? = null
    private var lastBinding: BackgroundCommandsBinding? = null
    private var generation = 0L
    private var worker: Job? = null
    private var detail: Job? = null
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
        while (wake.tryReceive().isSuccess) Unit
        if (value == null) {
            mutable.update { it.copy(connected = false, refreshing = false, detailLoading = false,
                items = it.items.map { item -> item.copy(observed = false) }, output = null) }
            return
        }
        if (lastBinding != value) mutable.value = BackgroundCommandsState()
        lastBinding = value
        nextChild = 0
        mutable.update { it.copy(connected = true, supported = null, refreshFailed = false) }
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
            mutable.update { it.copy(supported = jobs != null, refreshFailed = false,
                items = if (jobs == null) it.items.map { item -> item.copy(observed = false) }
                    else mergeBackgroundCommands(it.items, jobs)) }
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
                        if (it.job.key == item.job.key) it.copy(shell = target.shell) else it
                    }) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.e("BackgroundCommands", "Background shell status unavailable", e) }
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
    fun close() {
        detailVersion++
        detail?.cancel()
        mutable.update { it.copy(open = false, selected = null, output = null, detailLoading = false) }
    }
    fun refresh() { wake.trySend(Unit); if (mutable.value.selected != null) loadOutput() }
    fun select(key: BackgroundCommandKey?) {
        detailVersion++
        detail?.cancel()
        mutable.update { it.copy(selected = key, output = null, outputStart = 0, previousCursors = emptyList(),
            outputUnavailable = false, detailLoading = false) }
        if (key != null) loadOutput()
    }
    fun nextPage() {
        val old = mutable.value
        val output = old.output ?: return
        if (output.cursor <= old.outputStart || output.cursor >= output.size) return
        mutable.update { it.copy(outputStart = output.cursor, previousCursors = (it.previousCursors + it.outputStart).takeLast(128),
            output = null) }
        loadOutput()
    }
    fun previousPage() {
        val old = mutable.value
        val cursor = old.previousCursors.lastOrNull() ?: return
        mutable.update { it.copy(outputStart = cursor, previousCursors = it.previousCursors.dropLast(1), output = null) }
        loadOutput()
    }

    private fun loadOutput(automatic: Boolean = false) {
        val value = binding ?: return
        val token = generation
        val selected = mutable.value.selected ?: return
        val job = mutable.value.items.firstOrNull { it.job.key == selected }?.job ?: return
        val cursor = mutable.value.outputStart
        val identity = DetailRequest(token, selected, cursor)
        // Periodic/SSE reconciliation may be faster than a healthy bounded output read.
        // Only deliberate retry or a changed target/page may replace that in-flight request.
        if (automatic && detail?.isActive == true && detailRequest == identity) return
        val request = ++detailVersion
        detail?.cancel()
        detailRequest = identity
        fun valid() = detailVersion == request && current(value, token) && mutable.value.open &&
            mutable.value.selected == selected && mutable.value.outputStart == cursor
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
                        if (it.job.key == selected) it.copy(shell = target.shell) else it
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
