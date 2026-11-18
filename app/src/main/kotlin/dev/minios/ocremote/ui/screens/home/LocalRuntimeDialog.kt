package dev.minios.ocremote.ui.screens.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.LocalRuntimeCommands
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.forwardChevronIcon

@Composable
internal fun LocalRuntimeDialog(
    state: LocalRuntimeControlState,
    message: String?,
    canCancelWait: Boolean = true,
    onSelect: (LocalServerChannel) -> Unit,
    onCheck: () -> Unit,
    onRun: (LocalRuntimeMaintenance, LocalRuntimeControlState, LocalServerChannel) -> Unit,
    onCopy: (String) -> Unit,
    onOpenTermux: () -> Unit,
    onExternalMaintenance: () -> Unit = {},
    onCancelWait: () -> Unit,
    onDismiss: () -> Unit,
    probeFailure: LocalRuntimeProbeFailure? = null,
    action: LocalRuntimeMaintenance? = null,
    messageIsError: Boolean = true,
    checkedAtMillis: Long? = null,
    availableBytes: Long? = null,
    residentBytes: Long? = null,
    onInformation: () -> Unit = {},
) {
    var requestedAction by remember(action) { mutableStateOf(action) }
    var showDetails by remember { mutableStateOf(false) }
    var target by remember(action, state.installed.channel) { mutableStateOf(
        if (action == LocalRuntimeMaintenance.UPGRADE_V2) {
            LocalServerChannel.V2
        } else state.installed.channel ?: state.selected
    ) }
    val waiting = state.busy || state.checking
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val operation = requestedAction
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(operation?.label() ?: R.string.local_runtime_more_actions, target.name),
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) {
                    Icon(Lucide.X, stringResource(R.string.close), Modifier.size(20.dp))
                }
            }
            if (operation == null) {
                val failureText = probeFailure?.let { stringResource(when (it) {
                    LocalRuntimeProbeFailure.PERMISSION_DENIED -> R.string.local_runtime_probe_permission
                    LocalRuntimeProbeFailure.TIMEOUT -> R.string.local_runtime_probe_timeout
                    LocalRuntimeProbeFailure.COMMAND_REJECTED -> R.string.local_runtime_probe_rejected
                    else -> R.string.local_runtime_control_unavailable
                }) }
                (message ?: failureText)?.let { outcome ->
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.local_runtime_last_action),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(outcome, style = MaterialTheme.typography.bodySmall,
                            color = if (messageIsError || failureText != null) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                LocalRuntimeActionRow(R.string.local_runtime_open_termux, Lucide.Terminal, onClick = onOpenTermux)
                LocalRuntimeActionRow(R.string.local_runtime_optional_launch_scripts, Lucide.Download) {
                    requestedAction = LocalRuntimeMaintenance.REFRESH_CONTROL
                }
                LocalRuntimeActionRow(R.string.local_runtime_technical_details, Lucide.Info,
                    trailing = if (showDetails) Lucide.ChevronUp else Lucide.ChevronDown) {
                    showDetails = !showDetails
                    if (showDetails) onInformation()
                }
                if (showDetails) {
                    Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalRuntimeInformation(state, availableBytes, checkedAtMillis, residentBytes)
                        AppSecondaryButton(onClick = onCheck, enabled = !waiting, outlined = true,
                            modifier = Modifier.fillMaxWidth()) {
                            Icon(Lucide.RefreshCw, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.local_runtime_check))
                        }
                    }
                }
            } else {
                if (operation == LocalRuntimeMaintenance.INSTALL) {
                    Text(stringResource(R.string.local_runtime_choose_branch), style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalServerChannel.entries.forEach { channel ->
                            FilterChip(selected = target == channel, onClick = { target = channel },
                                enabled = !waiting, label = { Text(channel.name) })
                        }
                    }
                }
                Text(stringResource(when (operation) {
                    LocalRuntimeMaintenance.INSTALL -> R.string.local_runtime_install_confirm
                    LocalRuntimeMaintenance.UPDATE -> R.string.local_runtime_update_confirm
                    LocalRuntimeMaintenance.UPGRADE_V2 -> R.string.local_runtime_switch_confirm
                    LocalRuntimeMaintenance.REFRESH_CONTROL -> R.string.local_runtime_upgrade_controls_confirm
                }, target.name), style = MaterialTheme.typography.bodyMedium)
                if (operation == LocalRuntimeMaintenance.UPGRADE_V2) {
                    Surface(shape = AppCardShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.local_runtime_upgrade_one_way),
                                style = MaterialTheme.typography.labelLarge)
                            Text(stringResource(R.string.local_runtime_upgrade_warning),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                val available = state.allows(operation)
                when {
                    waiting -> Unit
                    operation == LocalRuntimeMaintenance.UPGRADE_V2 && state.installed.channel == LocalServerChannel.V1 &&
                        state.installed.controllerReady && !state.installed.supportsV2Upgrade -> {
                        Text(stringResource(R.string.local_runtime_maintenance_needs_controls),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        AppSecondaryButton(onClick = { requestedAction = LocalRuntimeMaintenance.REFRESH_CONTROL }, outlined = true) {
                            Text(stringResource(R.string.local_runtime_optional_launch_scripts))
                        }
                    }
                    !available -> Text(stringResource(if (operation == LocalRuntimeMaintenance.UPGRADE_V2 &&
                        state.installed.channel == LocalServerChannel.V2) R.string.local_runtime_upgrade_already_v2
                        else R.string.local_runtime_maintenance_unavailable),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> {
                        AppDialogActions(
                            dismissText = stringResource(R.string.cancel),
                            confirmText = stringResource(when (operation) {
                                LocalRuntimeMaintenance.INSTALL -> R.string.local_runtime_copy_open
                                LocalRuntimeMaintenance.UPGRADE_V2 -> R.string.local_runtime_confirm_switch
                                else -> R.string.local_runtime_confirm_update
                            }),
                            onDismiss = onDismiss,
                            onConfirm = {
                                if (operation == LocalRuntimeMaintenance.INSTALL) {
                                    onSelect(target)
                                    onCopy(LocalRuntimeCommands.setup(target))
                                    onExternalMaintenance()
                                    onOpenTermux()
                                    onDismiss()
                                } else {
                                    onRun(operation, state, target)
                                    requestedAction = null
                                }
                            },
                        )
                    }
                }
            }
            if (waiting) {
                dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.local_runtime_working), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    if (canCancelWait) AppSecondaryButton(onClick = onCancelWait) {
                        Text(stringResource(R.string.local_runtime_cancel_wait))
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalRuntimeActionRow(
    label: Int,
    icon: ImageVector,
    trailing: ImageVector = forwardChevronIcon(),
    onClick: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clip(AppCardShape).clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 56.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Text(stringResource(label), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Icon(trailing, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LocalRuntimeInformation(state: LocalRuntimeControlState, availableBytes: Long?, checkedAtMillis: Long?,
    residentBytes: Long?) {
    val context = LocalContext.current
    val termuxVersion = remember(context) {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo("com.termux", 0).versionName
        }.getOrNull()
    }
    LocalRuntimeInfoRow(stringResource(R.string.local_runtime_info_version),
        state.installed.version?.let { version ->
            listOfNotNull(version, state.installed.channel?.name).joinToString(" · ")
        } ?: stringResource(R.string.local_runtime_version_unconfirmed))
    val status = when {
        state.runningVersion != null && state.runningVersion != state.installed.version ->
            stringResource(R.string.local_runtime_running_short, state.runningVersion)
        state.runningVersion != null -> stringResource(R.string.local_runtime_responding)
        state.processState in listOf("running", "owned") -> stringResource(R.string.home_local_status_running)
        state.processState == "stopped" -> stringResource(R.string.home_local_status_stopped)
        else -> stringResource(R.string.local_runtime_process_unconfirmed)
    }
    LocalRuntimeInfoRow(stringResource(R.string.local_runtime_info_status), status)
    LocalRuntimeInfoRow(stringResource(R.string.local_runtime_info_address), LocalServerManager.LOCAL_SERVER_URL)
    residentBytes?.takeIf { state.processState in listOf("owned", "running") }?.let {
        LocalRuntimeInfoRow(stringResource(R.string.local_runtime_info_memory),
            android.text.format.Formatter.formatShortFileSize(context, it))
    }
    termuxVersion?.let { LocalRuntimeInfoRow(stringResource(R.string.local_runtime_info_termux), it) }
    availableBytes?.let {
        LocalRuntimeInfoRow(stringResource(R.string.local_runtime_info_storage),
            android.text.format.Formatter.formatShortFileSize(context, it))
    }
    checkedAtMillis?.let {
        LocalRuntimeInfoRow(stringResource(R.string.local_runtime_info_checked),
            android.text.format.DateUtils.formatDateTime(context, it,
                android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME))
    }
}

@Composable
private fun LocalRuntimeInfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.42f))
        Text(value, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End,
            modifier = Modifier.weight(0.58f))
    }
}

private fun LocalRuntimeMaintenance.label(): Int = when (this) {
    LocalRuntimeMaintenance.INSTALL -> R.string.local_runtime_install
    LocalRuntimeMaintenance.UPDATE -> R.string.local_runtime_update
    LocalRuntimeMaintenance.UPGRADE_V2 -> R.string.local_runtime_switch
    LocalRuntimeMaintenance.REFRESH_CONTROL -> R.string.local_runtime_optional_launch_scripts
}
