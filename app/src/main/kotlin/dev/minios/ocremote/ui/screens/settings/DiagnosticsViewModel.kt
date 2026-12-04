package dev.minios.ocremote.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.repository.DiagnosticLogEntry
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.logging.AppLogger
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DiagnosticsExport(
    val entries: List<DiagnosticLogEntry>,
    val totalEntryCount: Int,
    val text: String,
)

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val repository: DiagnosticLogRepository,
) : ViewModel() {
    val entries: StateFlow<List<DiagnosticLogEntry>> = repository.entries.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList(),
    )
    val logLevel: StateFlow<String> = repository.logLevel.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        DiagnosticLogRepository.LOG_OFF,
    )
    private val _exportEntryLimit = MutableStateFlow(DiagnosticLogRepository.DEFAULT_EXPORT_ENTRY_LIMIT)
    val exportEntryLimit = _exportEntryLimit.asStateFlow()
    private val _exportLimitSaving = MutableStateFlow(false)
    val exportLimitSaving = _exportLimitSaving.asStateFlow()
    private val _exportLimitError = MutableStateFlow(false)
    val exportLimitError = _exportLimitError.asStateFlow()

    init { viewModelScope.launch { repository.exportEntryLimit.collect { _exportEntryLimit.value = it } } }

    suspend fun export(limit: Int): DiagnosticsExport {
        AppLogger.flush()
        val allEntries = entries.value
        val exportedEntries = allEntries.takeLast(limit.coerceIn(1, DiagnosticLogRepository.MAX_EXPORT_ENTRY_LIMIT))
        return DiagnosticsExport(
            entries = exportedEntries,
            totalEntryCount = allEntries.size,
            text = DiagnosticLogRepository.export(exportedEntries, exportedEntries.size),
        )
    }

    fun droppedEntryCount(): Long = AppLogger.droppedEntryCount()

    fun clear() {
        viewModelScope.launch { repository.clear() }
    }

    fun setLogLevel(level: String) {
        viewModelScope.launch { repository.setLogLevel(level) }
    }

    fun setExportEntryLimit(limit: Int, onSaved: () -> Unit = {}) {
        if (_exportLimitSaving.value || limit !in 1..DiagnosticLogRepository.MAX_EXPORT_ENTRY_LIMIT) return
        _exportLimitSaving.value = true
        _exportLimitError.value = false
        viewModelScope.launch {
            try {
                repository.setExportEntryLimit(limit)
                _exportEntryLimit.value = limit
                onSaved()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _exportLimitError.value = true
                android.util.Log.e("DiagnosticsViewModel", "Could not save diagnostic export count", error)
            } finally { _exportLimitSaving.value = false }
        }
    }
}
