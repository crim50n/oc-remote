package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.FileTransfer
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.OutputStream

/** Owns one SAF write for the lifetime of its screen ViewModel. */
class DocumentTransferController(
    private val scope: CoroutineScope,
    private val reportError: (String, Exception) -> Unit = { message, error -> Log.e("DocumentTransfer", message, error) },
    private val openOutput: (String) -> OutputStream,
) {
    private val _state = MutableStateFlow<FileTransfer?>(null)
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var retryAction: (() -> Unit)? = null

    @Synchronized
    fun start(name: String, kind: TransferKind, destination: String, mime: String,
        write: suspend (OutputStream, (Long, Long?) -> Unit) -> Unit,
    ) {
        if (job != null) return
        val initial = FileTransfer(name, kind)
        _state.value = initial
        retryAction = { start(name, kind, destination, mime, write) }
        job = scope.launch(Dispatchers.IO) {
            var opened = false
            try {
                val output = openOutput(destination)
                opened = true
                val transferContext = currentCoroutineContext()
                output.use {
                    write(it) { bytes, total ->
                        transferContext.ensureActive()
                        _state.value = initial.copy(phase = TransferPhase.RUNNING, bytes = bytes, total = total)
                    }
                }
                currentCoroutineContext().ensureActive()
                synchronized(this@DocumentTransferController) {
                    retryAction = null
                    job = null
                    _state.value = (_state.value ?: initial).copy(phase = TransferPhase.COMPLETED,
                        uri = destination, mime = mime)
                }
            } catch (e: CancellationException) {
                if (opened) clearPartial(destination)
                synchronized(this@DocumentTransferController) {
                    _state.value = null
                    retryAction = null
                    job = null
                }
                throw e
            } catch (e: Exception) {
                reportError("Document write failed", e)
                if (opened) clearPartial(destination)
                synchronized(this@DocumentTransferController) {
                    job = null
                    _state.value = (_state.value ?: initial).copy(phase = TransferPhase.FAILED)
                }
            }
        }
        val launched = requireNotNull(job)
        launched.invokeOnCompletion { error ->
            if (error is CancellationException) synchronized(this) {
                if (job === launched) { job = null; retryAction = null; _state.value = null }
            }
        }
    }

    private fun clearPartial(uri: String) {
        // Keep the selected document URI valid for retry, but never leave partial JSON/image data.
        try { openOutput(uri).close() }
        catch (e: Exception) { reportError("Could not clear partial document", e) }
    }

    @Synchronized fun retry() { if (job == null) retryAction?.invoke() }
    @Synchronized fun cancel() { job?.cancel() }
    @Synchronized fun dismiss() { if (job == null) { _state.value = null; retryAction = null } }
}
