package dev.minios.ocremote.ui.screens.files

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.HardwareSubmitTextField

/** Shared explicit whole-file destination/overwrite confirmation for Workspace and Downloads. */
@Composable
fun WorkspaceUploadDestinationFields(
    path: String,
    onPathChange: (String) -> Unit,
    canSubmit: Boolean,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        HardwareSubmitTextField(path, onPathChange, label = { Text(stringResource(R.string.workspace_destination_path)) },
            modifier = Modifier.fillMaxWidth(), submitEnabled = canSubmit, onSubmit = onSubmit)
        Text(stringResource(R.string.workspace_upload_overwrite), style = MaterialTheme.typography.bodySmall)
        AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.workspace_upload_file),
            onDismiss = onDismiss, onConfirm = onSubmit, confirmEnabled = canSubmit)
    }
}
