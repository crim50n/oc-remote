package dev.minios.ocremote.ui.screens.files

import dev.minios.ocremote.data.api.PatchFormatException
import dev.minios.ocremote.data.api.PatchSizeException
import dev.minios.ocremote.data.api.VcsApplyException
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.data.api.readWorkspacePatch
import dev.minios.ocremote.data.api.requirePatchSize
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.InputStream
import java.io.OutputStream

internal const val PATCH_PAGE_CHARS = 16_384
internal const val PATCH_COPY_BYTES = 64 * 1024
enum class WorkspacePatchError { SIZE, PAGE_SIZE, COPY_SIZE, FORMAT, NON_GIT, NOT_CLEAN, NOT_APPLIED, FAILED, CONNECTION_CHANGED }

data class WorkspacePatchUiState(
    val visible: Boolean = false,
    val busy: Boolean = false,
    val preview: String? = null,
    val previewTruncated: Boolean = false,
    val draftPage: String = "",
    val draftOffset: Int = 0,
    val draftLength: Int = 0,
    val draftHasContent: Boolean = false,
    val hasNextPage: Boolean = false,
    val error: WorkspacePatchError? = null,
    val availability: FeatureAvailability? = null,
    val applied: Boolean = false,
    val exported: Boolean = false,
)

/** Main-scope controller. Full bounded text stays outside Compose; the editor uses bounded pages. */
class WorkspacePatchController(
    private val scope: CoroutineScope,
    private val connected: () -> Boolean,
    private val configurationRevision: () -> Long,
    private val load: suspend () -> String,
    private val apply: suspend (String) -> Boolean,
    private val refresh: () -> Unit,
    private val canOpen: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(WorkspacePatchUiState())
    val state = _state.asStateFlow()
    private var raw: String? = null
    private var draft = ""
    private var pageEnd = 0
    private var job: Job? = null
    @Volatile private var generation = 0L
    private var selection = 0L
    private var importTicket: Pair<Long, Long>? = null
    private var exportTicket: Triple<Long, Long, String>? = null

    fun open() {
        if (!_state.value.visible && !canOpen()) return
        _state.update { it.copy(visible = true) }
    }
    fun close() {
        cancel()
        importTicket = null
        exportTicket = null
        _state.update { it.copy(visible = false) }
    }

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        _state.update { it.copy(busy = false) }
    }

    fun connectionChanged() { cancel() }

    fun editPage(text: String) {
        if (_state.value.busy) return
        if (text.length > PATCH_PAGE_CHARS) { fail(WorkspacePatchError.PAGE_SIZE); return }
        val offset = _state.value.draftOffset
        val next = draft.substring(0, offset) + text + draft.substring(pageEnd)
        try { requirePatchSize(next) } catch (_: PatchSizeException) { fail(WorkspacePatchError.SIZE); return }
        draft = next
        showPage(offset)
        _state.update { it.copy(error = null, applied = false) }
    }

    fun nextPage() { if (!_state.value.busy && pageEnd < draft.length) showPage(pageEnd) }
    fun previousPage() { if (!_state.value.busy) showPage((_state.value.draftOffset - PATCH_PAGE_CHARS).coerceAtLeast(0)) }

    private fun showPage(requestedOffset: Int = 0) {
        var start = requestedOffset.coerceIn(0, draft.length)
        if (start > 0 && start < draft.length && draft[start].isLowSurrogate() && draft[start - 1].isHighSurrogate()) start--
        pageEnd = minOf(start + PATCH_PAGE_CHARS, draft.length)
        if (pageEnd < draft.length && pageEnd > start && draft[pageEnd - 1].isHighSurrogate()) pageEnd--
        _state.update { it.copy(draftPage = draft.substring(start, pageEnd), draftOffset = start,
            draftLength = draft.length, draftHasContent = draft.isNotBlank(), hasNextPage = pageEnd < draft.length) }
    }

    fun loadRaw() = operation {
        val result = load()
        requirePatchSize(result)
        publish {
            raw = result
            _state.update { it.copy(preview = result.take(PATCH_PAGE_CHARS),
                previewTruncated = result.length > PATCH_PAGE_CHARS) }
        }
    }

    /** Picker tickets capture revision before Android opens a deferred SAF source. */
    fun prepareImport(): Long? {
        if (!ready()) return null
        return (++selection).also { importTicket = it to configurationRevision() }
    }

    fun importPatch(ticket: Long, open: () -> InputStream) {
        val pending = importTicket?.takeIf { it.first == ticket } ?: return
        importTicket = null
        operation(pending.second) {
            val text = withContext(Dispatchers.IO) {
                open().use { input ->
                    ensureCurrent()
                    readWorkspacePatch(input)
                }
            }
            publish { draft = text; showPage(); _state.update { it.copy(applied = false) } }
        }
    }

    fun prepareExport(): Long? {
        val text = raw ?: return null
        if (!ready()) return null
        return (++selection).also { exportTicket = Triple(it, configurationRevision(), text) }
    }

    fun exportPatch(ticket: Long, open: () -> OutputStream) {
        val pending = exportTicket?.takeIf { it.first == ticket } ?: return
        exportTicket = null
        operation(pending.second) {
            withContext(Dispatchers.IO) {
                var opened = false
                try {
                    open().use { output ->
                        opened = true
                        ensureCurrent()
                        val bytes = pending.third.toByteArray(Charsets.UTF_8)
                        var offset = 0
                        while (offset < bytes.size) {
                            ensureCurrent()
                            val count = minOf(16_384, bytes.size - offset)
                            output.write(bytes, offset, count)
                            offset += count
                        }
                    }
                    ensureCurrent()
                } catch (e: Exception) {
                    if (opened) try { open().close() } catch (_: Exception) {
                        Log.e("WorkspacePatch", "Could not clear partial patch export", IllegalStateException("Document write failed"))
                    }
                    throw e
                }
            }
            publish { _state.update { it.copy(exported = true) } }
        }
    }

    fun copyRaw(): String? {
        val text = raw ?: return null
        if (text.toByteArray(Charsets.UTF_8).size > PATCH_COPY_BYTES) { fail(WorkspacePatchError.COPY_SIZE); return null }
        return text
    }

    fun copyFailed() { fail(WorkspacePatchError.FAILED) }

    fun applyDraft() {
        if (!_state.value.draftHasContent || _state.value.applied) return
        val snapshot = draft
        operation {
            ensureCurrent()
            if (!apply(snapshot)) {
                publish { fail(WorkspacePatchError.NOT_APPLIED) }
            } else publish {
                // Acknowledgement and refresh are separate: no automatic retry of a mutation.
                raw = null
                _state.update { it.copy(applied = true, preview = null, previewTruncated = false) }
                refresh()
            }
        }
    }

    private fun ready() = _state.value.visible && !_state.value.busy && connected() &&
        _state.value.availability != FeatureAvailability.UNSUPPORTED

    private inner class Operation(val request: Long, val revision: Long) {
        fun current() = request == generation && connected() && revision == configurationRevision()
        suspend fun ensureCurrent() {
            currentCoroutineContext().ensureActive()
            if (!current()) throw ConnectionChangedException()
        }
        suspend fun publish(block: () -> Unit) { ensureCurrent(); block() }
    }

    private fun operation(revision: Long = configurationRevision(), block: suspend Operation.() -> Unit) {
        if (!ready()) return
        if (revision != configurationRevision()) { fail(WorkspacePatchError.CONNECTION_CHANGED); return }
        val operation = Operation(++generation, revision)
        _state.update { it.copy(busy = true, error = null, availability = null, exported = false) }
        job = scope.launch {
            try { operation.ensureCurrent(); operation.block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (operation.request == generation) {
                    // Neither throwable messages nor causes are safe: they may contain patch text.
                    Log.e("WorkspacePatch", "Patch operation failed", IllegalStateException(e.javaClass.simpleName))
                    if (!operation.current()) fail(WorkspacePatchError.CONNECTION_CHANGED)
                    else {
                        val error = when (e) {
                            is PatchSizeException -> WorkspacePatchError.SIZE
                            is PatchFormatException -> WorkspacePatchError.FORMAT
                            is VcsApplyException -> if (e.reason == "non-git") WorkspacePatchError.NON_GIT else WorkspacePatchError.NOT_CLEAN
                            else -> WorkspacePatchError.FAILED
                        }
                        _state.update { it.copy(error = error, availability = apiFailureAvailability(e)) }
                    }
                }
            } finally {
                if (operation.request == generation) _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun fail(error: WorkspacePatchError) { _state.update { it.copy(error = error) } }
    private class ConnectionChangedException : IllegalStateException("Connection changed")
}
