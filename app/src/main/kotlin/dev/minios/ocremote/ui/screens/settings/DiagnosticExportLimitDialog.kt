package dev.minios.ocremote.ui.screens.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiagnosticExportLimitDialog(current: Int, onSave: (Int) -> Unit, onDismiss: () -> Unit,
    saving: Boolean = false, failed: Boolean = false) {
    var input by rememberSaveable { mutableStateOf(current.toString()) }
    val value = DiagnosticLogRepository.parseExportEntryLimit(input)
    fun save() { if (!saving) value?.let(onSave) }
    AppDialog(onDismissRequest = { if (!saving) onDismiss() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.diagnostics_export_count), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DiagnosticLogRepository.EXPORT_ENTRY_LIMITS.forEach { preset ->
                    FilterChip(selected = value == preset, enabled = !saving, onClick = { input = preset.toString() }, label = { Text(preset.toString()) })
                }
            }
            OutlinedTextField(input, { input = it.take(12) }, Modifier.fillMaxWidth(), singleLine = true, enabled = !saving,
                label = { Text(stringResource(R.string.diagnostics_custom_count)) },
                isError = value == null,
                supportingText = { Text(stringResource(R.string.diagnostics_custom_count_hint, DiagnosticLogRepository.MAX_EXPORT_ENTRY_LIMIT)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save() }))
            if (saving) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (failed) Text(stringResource(R.string.diagnostics_count_save_failed), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
            AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_save),
                onDismiss = { if (!saving) onDismiss() }, onConfirm = ::save, confirmEnabled = value != null && !saving)
        }
    }
}
