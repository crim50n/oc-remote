package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.HardwareSubmitTextField

@Composable
internal fun SessionRenameDialog(initialTitle: String, enabled: Boolean, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    RenameTitleDialog(
        initialTitle = initialTitle,
        title = stringResource(R.string.session_rename),
        fieldLabel = stringResource(R.string.session_rename_title),
        confirmLabel = stringResource(R.string.session_rename_button),
        onDismiss = onDismiss,
        onRename = onRename,
        enabled = enabled,
    )
}

/** A fixed heading and wrapping actions, with room to scroll the form and any error. */
@Composable
internal fun RenameTitleDialog(
    initialTitle: String,
    title: String,
    fieldLabel: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    enabled: Boolean = true,
    dismissEnabled: Boolean = true,
    error: String? = null,
    onReset: (() -> Unit)? = null,
) {
    // Do not replace edits when session metadata arrives while the dialog is open.
    var draft by remember { mutableStateOf(initialTitle) }
    val canRename = enabled && draft.isNotBlank()
    val submit = { if (canRename) onRename(draft) }
    val dismiss = { if (dismissEnabled) onDismiss() }
    AppSettingsDialog(
        title = title,
        onDismissRequest = dismiss,
        actions = {
            if (onReset != null) {
                AppSecondaryButton(onClick = onReset, enabled = enabled) {
                    Text(stringResource(R.string.persistent_title_reset))
                }
            }
            AppSecondaryButton(onClick = dismiss, enabled = dismissEnabled) { Text(stringResource(R.string.cancel)) }
            AppPrimaryButton(onClick = submit, enabled = canRename) { Text(confirmLabel) }
        },
    ) {
        if (onReset == null) {
            HardwareSubmitTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(fieldLabel) },
                enabled = enabled,
                submitEnabled = canRename,
                onSubmit = submit,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            // Terminal titles retain their separate Reset action and explicit Save.
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(fieldLabel) },
                enabled = enabled,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
    }
}
