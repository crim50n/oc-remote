package dev.minios.ocremote.ui.screens.sessions

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog

@Composable
internal fun SessionImportDialog(state: SessionImportUiState, connected: Boolean, manager: SessionImportManager) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { manager.import(it.toString()) } }
    AppDialog(onDismissRequest = manager::close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.session_import_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.session_import_description), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(state.directory, manager::setDirectory, Modifier.fillMaxWidth(), enabled = !state.working && connected,
                label = { Text(stringResource(R.string.session_import_directory)) }, singleLine = true)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            if (state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.bytes > 0) Text(stringResource(R.string.session_import_bytes, state.bytes), style = MaterialTheme.typography.bodySmall)
            if (state.error) Text(stringResource(if (state.conflict) R.string.session_import_conflict else R.string.session_import_error), color = MaterialTheme.colorScheme.error)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = manager::close) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = { picker.launch(arrayOf("application/json", "text/plain")) },
                    enabled = connected && !state.working && state.directory.isNotBlank()) { Text(stringResource(R.string.session_import_choose)) }
            }
        }
    }
}
