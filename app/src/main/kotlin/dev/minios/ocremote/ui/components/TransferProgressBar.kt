package dev.minios.ocremote.ui.components

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.update.UpdateState
import dev.minios.ocremote.domain.model.FileTransfer
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase
import dev.minios.ocremote.ui.theme.baseThemeColors

@Composable
fun TransferProgressBar(
    uploading: Boolean = false,
    percent: Int? = null,
    bytes: Long = 0,
    name: String? = null,
    onCancel: (() -> Unit)? = null,
    labelOverride: String? = null,
) {
    val label = labelOverride ?: stringResource(if (uploading) R.string.transfer_uploading else R.string.transfer_downloading)
    val progress = percent?.coerceIn(0, 100)
    val amoled = isAmoledTheme()
    val statusColors = baseThemeColors()
    Surface(color = if (amoled) androidx.compose.ui.graphics.Color.Black else statusColors.primaryContainer,
        contentColor = if (amoled) MaterialTheme.colorScheme.onSurface else statusColors.onPrimaryContainer) {
        Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding()) {
            if (amoled) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp).heightIn(min = 52.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(if (uploading) Lucide.Upload else Lucide.Download, null, Modifier.size(22.dp))
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(if (progress == null) label else stringResource(R.string.transfer_percent, label, progress),
                        style = MaterialTheme.typography.labelLarge)
                    if (name != null) Text(name, style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(Formatter.formatShortFileSize(LocalContext.current, bytes), style = MaterialTheme.typography.labelMedium)
                if (onCancel != null) IconButton(onClick = onCancel) {
                    Icon(Lucide.X, stringResource(R.string.cancel), Modifier.size(20.dp))
                }
            }
            if (progress == null) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth().height(3.dp))
            else LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp),
                color = statusColors.primary)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FileTransferBar(
    transfer: FileTransfer,
    onCancel: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onOpen: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onInstall: (() -> Unit)? = null,
) {
    if (transfer.active) {
        TransferProgressBar(uploading = transfer.kind == TransferKind.UPLOAD,
            percent = transfer.percent, bytes = transfer.bytes, name = transfer.name,
            onCancel = onCancel, labelOverride = stringResource(when {
                transfer.phase == TransferPhase.PREPARING -> R.string.transfer_preparing
                transfer.kind == TransferKind.SAVE -> R.string.transfer_saving
                transfer.kind == TransferKind.EXPORT -> R.string.menu_export_session
                transfer.kind == TransferKind.UPLOAD -> R.string.transfer_uploading
                else -> R.string.transfer_downloading
            }))
        return
    }
    val failed = transfer.phase == TransferPhase.FAILED
    val amoled = isAmoledTheme()
    Surface(color = if (amoled) androidx.compose.ui.graphics.Color.Black else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding()) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(if (failed) Lucide.CircleAlert else Lucide.Check, null,
                    tint = if (failed) MaterialTheme.colorScheme.error else baseThemeColors().primary)
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(stringResource(if (failed) R.string.transfer_failed else R.string.transfer_complete),
                        style = MaterialTheme.typography.labelLarge)
                    Text(transfer.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                if (onDismiss != null) IconButton(onClick = onDismiss) {
                    Icon(Lucide.X, stringResource(R.string.close))
                }
            }
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                if (failed && onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                if (!failed) {
                    if (onShare != null) TextButton(onClick = onShare) { Text(stringResource(R.string.workspace_share_file)) }
                    if (onOpen != null) TextButton(onClick = onOpen) { Text(stringResource(R.string.workspace_open_file)) }
                    if (onInstall != null) TextButton(onClick = onInstall) { Text(stringResource(R.string.update_install_short)) }
                }
            }
        }
    }
}

@Composable
fun UpdateTransferBar(state: UpdateState, onRetry: (() -> Unit)? = null, onInstall: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null, onDismiss: (() -> Unit)? = null) {
    when (state) {
        is UpdateState.Downloading -> TransferProgressBar(percent = state.progressPercent, bytes = state.bytes,
            onCancel = onCancel, labelOverride = if (state.bytes == 0L) stringResource(R.string.transfer_preparing) else null)
        is UpdateState.ReadyToInstall -> FileTransferBar(FileTransfer("OC Remote ${state.release.versionName}",
            TransferKind.DOWNLOAD, TransferPhase.COMPLETED), onInstall = onInstall)
        is UpdateState.Error -> if (state.release != null) FileTransferBar(FileTransfer("OC Remote ${state.release.versionName}",
            TransferKind.DOWNLOAD, TransferPhase.FAILED), onRetry = onRetry, onDismiss = onDismiss)
        else -> Unit
    }
}
