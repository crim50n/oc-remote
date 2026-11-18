package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.readSessionImport
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import java.io.FilterInputStream
import java.io.InputStream

data class SessionImportUiState(
    val visible: Boolean = false,
    val directory: String = "",
    val working: Boolean = false,
    val bytes: Long = 0,
    val error: Boolean = false,
    val conflict: Boolean = false,
)

class SessionImportManager(private val scope: CoroutineScope, private val api: OpenCodeApi,
    private val conn: ServerConnection, private val connected: () -> Boolean, private val json: Json,
    private val openInput: (String) -> InputStream, private val onImported: (Session) -> Unit,
    private val canOpen: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(SessionImportUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    @Volatile private var generation = 0
    fun open(directory: String) {
        if (!_state.value.visible && !canOpen()) return
        if (!_state.value.working) _state.value = SessionImportUiState(visible = true, directory = directory)
    }
    fun close() { generation++; job?.cancel(); _state.update { it.copy(visible = false, working = false) } }
    fun setDirectory(directory: String) { if (!_state.value.working) _state.update { it.copy(directory = directory, error = false) } }
    fun import(uri: String) {
        val directory = _state.value.directory.trim()
        if (!connected() || !_state.value.visible || _state.value.working || directory.isBlank()) return
        val token = ++generation
        _state.update { it.copy(working = true, bytes = 0, error = false, conflict = false) }
        job = scope.launch {
            try {
                val transfer = withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    var count = 0L
                    openInput(uri).use { input ->
                        val counting = object : FilterInputStream(input) {
                            override fun read(): Int {
                                context.ensureActive()
                                return `in`.read().also { if (it >= 0) progress(1) }
                            }
                            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                                context.ensureActive()
                                return `in`.read(bytes, offset, length).also { if (it > 0) progress(it) }
                            }
                            private fun progress(size: Int) {
                                count += size
                                if (token == generation) _state.update { it.copy(bytes = count) }
                            }
                        }
                        readSessionImport(json, counting)
                    }
                }
                val session = api.importSession(conn, transfer, directory)
                if (token == generation) {
                    _state.update { it.copy(visible = false) }
                    onImported(session)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("SessionImport", "Session import failed", java.io.IOException(e.javaClass.simpleName))
                if (token == generation) _state.update { it.copy(error = true, conflict = e is OpenCodeHttpException && e.statusCode == 409) }
            } finally { if (token == generation) _state.update { it.copy(working = false) } }
        }
    }
}
