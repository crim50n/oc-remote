package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionDeleteDialog(
    title: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    enabled: Boolean = true,
    deleting: Boolean = false,
    failed: Boolean = false,
) {
    AppDialog(onDismissRequest = { if (!deleting) onDismiss() }, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val heading = stringResource(R.string.session_delete)
            Text(heading, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.session_delete_confirm, title ?: stringResource(R.string.session_untitled)))
            if (failed) {
                Text(
                    stringResource(R.string.worktree_action_failed, heading),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                AppSecondaryButton(onClick = onDismiss, enabled = !deleting) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(onClick = onConfirm, enabled = enabled && !deleting, destructive = true) {
                    Text(stringResource(R.string.delete))
                }
            }
        }
    }
}
