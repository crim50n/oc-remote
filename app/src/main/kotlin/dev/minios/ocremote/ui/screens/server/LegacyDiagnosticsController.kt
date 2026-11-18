package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.LegacyFormatterStatus
import dev.minios.ocremote.domain.model.LegacyLspStatus
import dev.minios.ocremote.domain.model.LegacyToolSchema
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

enum class DiagnosticSection { TOOL_IDS, TOOL_SCHEMAS, LSP, FORMATTERS }

data class LegacyDiagnosticsUiState(
    val visible: Boolean = false,
    val directory: String = "",
    val workspaceId: String = "",
    val provider: String = "",
    val model: String = "",
    val section: DiagnosticSection = DiagnosticSection.TOOL_IDS,
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: Boolean = false,
    val availability: FeatureAvailability = FeatureAvailability.UNKNOWN,
    val toolIds: List<String> = emptyList(),
    val tools: List<LegacyToolSchema> = emptyList(),
    val lsp: List<LegacyLspStatus> = emptyList(),
    val formatters: List<LegacyFormatterStatus> = emptyList(),
    val selectedTool: Int? = null,
) {
    val canRead: Boolean get() = section != DiagnosticSection.TOOL_SCHEMAS ||
        (provider.isNotBlank() && model.isNotBlank())
}

/** All methods and state publication are confined to the owning ViewModel's main scope. */
class LegacyDiagnosticsController(
    private val scope: CoroutineScope,
    private val api: OpenCodeApi,
    private val conn: ServerConnection,
    private val connected: () -> Boolean,
    private val configurationRevision: () -> Long = { 0L },
    private val canOpen: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(LegacyDiagnosticsUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0L

    fun open() {
        if (!_state.value.visible && !canOpen()) return
        _state.update { it.copy(visible = true) }
        if (!_state.value.loaded && !_state.value.error && _state.value.availability == FeatureAvailability.UNKNOWN) refresh()
    }

    fun close() {
        cancel()
        _state.update { it.copy(visible = false) }
    }

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        _state.update { it.copy(loading = false) }
    }

    fun connectionChanged(available: Boolean) {
        if (!available) cancel()
        else if (_state.value.visible) refresh()
    }

    fun setDirectory(value: String) { if (value.length <= 4096) changeContext { it.copy(directory = value) } }
    fun setWorkspace(value: String) { if (value.length <= 1024) changeContext { it.copy(workspaceId = value) } }
    fun setProvider(value: String) { if (value.length <= 1024) changeContext { it.copy(provider = value) } }
    fun setModel(value: String) { if (value.length <= 1024) changeContext { it.copy(model = value) } }

    private fun changeContext(change: (LegacyDiagnosticsUiState) -> LegacyDiagnosticsUiState) {
        val next = change(_state.value)
        if (next == _state.value) return
        cancel()
        _state.value = next.copy(loading = false, loaded = false, error = false,
            availability = FeatureAvailability.UNKNOWN, toolIds = emptyList(), tools = emptyList(),
            lsp = emptyList(), formatters = emptyList(), selectedTool = null)
    }

    fun setSection(section: DiagnosticSection) {
        if (section == _state.value.section) return
        changeContext { it.copy(section = section) }
        refresh()
    }

    fun selectTool(index: Int?) {
        if (index == null || index in _state.value.tools.indices) _state.update { it.copy(selectedTool = index) }
    }

    fun refresh() {
        val snapshot = _state.value
        if (!snapshot.visible || !snapshot.canRead || !connected()) return
        cancel()
        val request = generation
        val revision = configurationRevision()
        _state.update { it.copy(loading = true) }
        fun current() = request == generation && connected() && revision == configurationRevision()
        job = scope.launch {
            try {
                val directory = snapshot.directory.trim().ifEmpty { null }
                val workspace = snapshot.workspaceId.trim().ifEmpty { null }
                val result = when (snapshot.section) {
                    DiagnosticSection.TOOL_IDS -> snapshot.copy(toolIds = api.diagnosticToolIds(conn, directory, workspace))
                    DiagnosticSection.TOOL_SCHEMAS -> snapshot.copy(tools = api.diagnosticToolSchemas(conn, directory, workspace,
                        snapshot.provider.trim(), snapshot.model.trim()), selectedTool = null)
                    DiagnosticSection.LSP -> snapshot.copy(lsp = api.diagnosticLsp(conn, directory, workspace))
                    DiagnosticSection.FORMATTERS -> snapshot.copy(formatters = api.diagnosticFormatters(conn, directory, workspace))
                }
                coroutineContext.ensureActive()
                if (current()) _state.value = result.copy(loading = false, loaded = true, error = false,
                    availability = FeatureAvailability.AVAILABLE)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) {
                    // Ktor/serialization exceptions may contain credentials, schema or response text.
                    Log.e("LegacyDiagnostics", "Diagnostics read failed", IllegalStateException(e.javaClass.simpleName))
                    _state.update { it.copy(error = true, availability = apiFailureAvailability(e) ?: FeatureAvailability.UNKNOWN) }
                }
            } finally {
                if (request == generation) _state.update { it.copy(loading = false) }
            }
        }
    }
}
