package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.promptQuotes
import dev.minios.ocremote.data.api.quotedDisplayText
import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout

/** Local recovery is important, but it must not reserve a scrolling panel above the composer. */
@Composable
internal fun UncertainPromptBar(
    records: List<PendingPromptRecord>,
    onCopy: (String) -> Unit, onDiscard: (String) -> Unit,
) {
    if (records.isEmpty()) return
    // A reused composition in another chat must not carry an open recovery dialog to that chat.
    val owner = records.first().let { it.serverId to it.sessionId }
    var reviewing by rememberSaveable(owner) { mutableStateOf(false) }
    val title = stringResource(R.string.chat_delivery_uncertain_count, records.size)
    Surface(
        onClick = { reviewing = true },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Lucide.CircleAlert, null, Modifier.size(20.dp))
            Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(Lucide.ChevronRight, null, Modifier.size(20.dp))
        }
    }
    if (reviewing) {
        AppSettingsDialogLayout(
            title = title,
            onDismissRequest = { reviewing = false },
            actions = {
                AppSecondaryButton(onClick = { reviewing = false }) { Text(stringResource(R.string.close)) }
            },
        ) {
            // The warning and long messages scroll together on a small/landscape screen.
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Text(stringResource(R.string.chat_delivery_uncertain),
                    style = MaterialTheme.typography.bodyMedium) }
                items(records, key = { it.messageId }) { record ->
                    var menu by remember(record.messageId) { mutableStateOf(false) }
                    Surface(shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.Top) {
                            Text(pendingPromptPreview(record)
                                .ifBlank { stringResource(R.string.chat_inbox_attachments) },
                                modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                                style = MaterialTheme.typography.bodySmall)
                            Box {
                                IconButton(onClick = { menu = true }) {
                                    Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options))
                                }
                                AppDropdownMenu(menu, { menu = false }) {
                                    AppDropdownMenuItem(
                                        text = { Text(stringResource(R.string.chat_pending_copy)) },
                                        onClick = { menu = false; onCopy(record.messageId); reviewing = false },
                                    )
                                    AppDropdownMenuItem(
                                        text = { Text(stringResource(R.string.chat_pending_discard)) },
                                        onClick = { menu = false; onDiscard(record.messageId) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun pendingPromptPreview(record: PendingPromptRecord): String {
    val text = record.parts.mapNotNull { it.text }.joinToString("\n")
    val metadata = record.metadata
    return (metadata.quotedDisplayText() ?: text).ifBlank {
        metadata.promptQuotes().joinToString("\n\n") { it.text }
    }
}

@Composable
internal fun PendingInboxStatus(
    delivery: PendingInboxDelivery,
    working: Boolean,
    connected: Boolean,
    onAction: (cancel: Boolean) -> Unit,
) {
    val enabled = connected && !working
    // Close on disconnect, action start, or a delivery change made from another client.
    var menu by remember(delivery, enabled) { mutableStateOf(false) }
    val label = stringResource(
        if (delivery == PendingInboxDelivery.STEER) R.string.chat_inbox_current_run else R.string.chat_inbox_queue,
    )
    Box {
        Box(
            modifier = Modifier.clickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = stringResource(R.string.more_options),
                onClick = { menu = true },
            ).sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                    if (working) {
                        dev.minios.ocremote.ui.components.LoadingIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    } else if (enabled) {
                        Icon(Lucide.ChevronDown, null, Modifier.size(14.dp))
                    }
                }
            }
        }
        AppDropdownMenu(menu && enabled, { menu = false }) {
            AppDropdownMenuItem(
                text = {
                    Text(stringResource(
                        if (delivery == PendingInboxDelivery.STEER) R.string.chat_inbox_move_to_queue
                        else R.string.chat_inbox_send_to_current_run,
                    ))
                },
                leadingIcon = { Icon(Lucide.ArrowRight, null) },
                enabled = enabled,
                onClick = { menu = false; if (enabled) onAction(false) },
            )
            AppDropdownMenuItem(
                text = { Text(stringResource(R.string.chat_inbox_cancel)) },
                leadingIcon = { Icon(Lucide.X, null) },
                enabled = enabled,
                onClick = { menu = false; if (enabled) onAction(true) },
            )
        }
    }
}
