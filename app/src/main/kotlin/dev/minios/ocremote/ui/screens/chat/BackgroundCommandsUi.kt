package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.BorderStroke
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.R
import com.composables.icons.lucide.*

/** Localized by the chat's resource owner; no server prose supplies UI labels. */
internal data class BackgroundCommandsStrings(
    val title: String,
    val runningCount: (Int) -> String,
    val running: String,
    val completed: String,
    val succeeded: String,
    val failed: String,
    val cancelled: String,
    val unknown: String,
    val unavailable: String,
    val refreshFailed: String,
    val outputUnavailable: String,
    val outputPosition: (Long, Long) -> String,
    val empty: String,
    val refresh: String,
    val back: String,
    val close: String,
    val previous: String,
    val next: String,
    val scopeDescription: String,
) {
    fun status(value: BackgroundCommandStatus) = when (value) {
        BackgroundCommandStatus.RUNNING -> running
        BackgroundCommandStatus.COMPLETED -> completed
        BackgroundCommandStatus.SUCCEEDED -> succeeded
        BackgroundCommandStatus.FAILED -> failed
        BackgroundCommandStatus.CANCELLED -> cancelled
        BackgroundCommandStatus.UNKNOWN -> unknown
    }
}

/** One compact command badge; no count or animation is inferred from stale/disconnected jobs. */
@Composable
internal fun BackgroundCommandsActivityRow(state: BackgroundCommandsState, strings: BackgroundCommandsStrings,
    onOpen: () -> Unit) {
    if (state.runningCount <= 0) return
    WorkActivityBadge(
        text = strings.runningCount(state.runningCount),
        description = strings.title + ": " + if (state.runningCount > 0) "${state.runningCount} · ${strings.running}" else strings.unknown,
        icon = Lucide.Terminal, active = state.runningCount > 0,
        modifier = Modifier.testTag("background-commands-activity"), onClick = onOpen)
}

@Composable
internal fun BackgroundActivityDialog(
    title: String,
    closeDescription: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    headerModifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier,
    backDescription: String = "",
    onBack: (() -> Unit)? = null,
    refreshDescription: String = "",
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val actions: @Composable () -> Unit = {
        if (onRefresh != null) {
            IconButton(onClick = onRefresh, enabled = refreshEnabled) {
                Icon(Lucide.RefreshCw, contentDescription = refreshDescription)
            }
        }
        IconButton(onClick = onClose) {
            Icon(Lucide.X, contentDescription = closeDescription)
        }
    }
    AppDialog(onDismissRequest = onClose, modifier = modifier.fillMaxWidth().heightIn(max = 600.dp)) {
        Row(
            headerModifier.fillMaxWidth().heightIn(min = 48.dp)
                .padding(start = if (onBack == null) 20.dp else 4.dp, end = 4.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) IconButton(onClick = onBack) {
                Icon(backIcon(), contentDescription = backDescription)
            }
            Text(title, titleModifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (desktop) actions()
        }
        content()
        if (!desktop) Row(
            Modifier.fillMaxWidth().padding(end = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) { actions() }
    }
}

@Composable
internal fun BackgroundCommandsDialog(state: BackgroundCommandsState, strings: BackgroundCommandsStrings,
    controller: BackgroundCommandsController) {
    if (!state.open) return
    val selected = state.items.firstOrNull { it.job.key == state.selected }
    val cancellationStatus = selected?.let { state.cancellationStatuses[it.job.key] }
    val listState = rememberLazyListState()
    LaunchedEffect(state.selected, state.outputStart) { listState.scrollToItem(0) }
    BackgroundActivityDialog(
        title = strings.title, closeDescription = strings.close, onClose = controller::close,
        modifier = Modifier.testTag("background-commands-dialog"),
        headerModifier = Modifier.testTag("background-commands-header"),
        backDescription = strings.back, onBack = if (selected != null) ({ controller.select(null) }) else null,
        refreshDescription = strings.refresh, onRefresh = controller::refresh,
        refreshEnabled = state.connected && !state.refreshing && !state.detailLoading,
    ) {
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("background-commands-list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (selected == null) item {
                Text(strings.scopeDescription, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.refreshing || state.detailLoading || cancellationStatus == BackgroundCommandCancellationStatus.SUBMITTING)
                item { dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth()) }
            if (!state.connected) item { Text(strings.unknown, style = MaterialTheme.typography.bodySmall) }
            if (state.supported == false) item { Text(strings.unavailable, style = MaterialTheme.typography.bodySmall) }
            if (state.refreshFailed) item { Text(strings.refreshFailed, color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall) }
            if (selected == null) {
                if (state.supported == true && state.items.isEmpty() && !state.refreshing) item {
                    Text(strings.empty, Modifier.padding(8.dp), style = MaterialTheme.typography.bodyMedium)
                }
                items(state.items.sortedByDescending { it.job.started }, key = { it.job.key.saveableKey }) { item ->
                    Surface(onClick = { controller.select(item.job.key) }, shape = AppPickerItemShape,
                        color = androidx.compose.ui.graphics.Color.Transparent,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            item.job.title?.takeIf { it != item.job.command }?.let {
                                Text(it, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(item.job.command, style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (item.status == BackgroundCommandStatus.RUNNING) WorkActivityPulse()
                                Text(strings.status(item.status), style = MaterialTheme.typography.labelSmall,
                                    color = if (item.status == BackgroundCommandStatus.FAILED) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.weight(1f))
                                Icon(Lucide.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            } else {
                item {
                    Surface(shape = AppPickerItemShape,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)) {
                        SelectionContainer {
                            Text(selected.job.command, Modifier.fillMaxWidth().padding(12.dp),
                                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                item {
                    Surface(shape = AppPickerItemShape,
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)) {
                        Text(strings.status(selected.status), Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected.status == BackgroundCommandStatus.FAILED) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                val notice = when (cancellationStatus) {
                    BackgroundCommandCancellationStatus.REQUESTED -> R.string.background_commands_cancel_requested
                    BackgroundCommandCancellationStatus.UNCONFIRMED,
                    BackgroundCommandCancellationStatus.REJECTED -> R.string.background_commands_cancel_unconfirmed
                    BackgroundCommandCancellationStatus.NOT_VERIFIED -> R.string.background_commands_cancel_unverified
                    BackgroundCommandCancellationStatus.UNSUPPORTED -> R.string.background_commands_cancel_unsupported
                    else -> null
                }
                if (notice != null && (selected.status in setOf(BackgroundCommandStatus.RUNNING, BackgroundCommandStatus.UNKNOWN) ||
                        cancellationStatus == BackgroundCommandCancellationStatus.UNSUPPORTED ||
                        cancellationStatus == BackgroundCommandCancellationStatus.NOT_VERIFIED)
                ) item { Text(stringResource(notice), style = MaterialTheme.typography.bodySmall) }
                if (state.outputUnavailable) item { Text(strings.outputUnavailable, style = MaterialTheme.typography.bodySmall) }
                state.output?.let { output ->
                    item { Text(strings.outputPosition(output.cursor, output.size), style = MaterialTheme.typography.labelSmall) }
                    item {
                        Surface(shape = AppPickerItemShape,
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)) {
                            SelectionContainer {
                                Text(output.output, Modifier.fillMaxWidth().padding(12.dp),
                                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
        val confirm = state.cancelConfirmation
        if (selected != null && confirm != null) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text(stringResource(R.string.background_commands_cancel_confirm), style = MaterialTheme.typography.labelLarge)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { controller.dismissCancel(confirm) }) { Text(strings.back) }
                    TextButton(onClick = { controller.confirmCancel(confirm) },
                        enabled = state.canCancel(selected.job.key),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text(stringResource(R.string.background_commands_cancel_job))
                    }
                }
            }
        }
        if (selected != null && confirm == null) {
            val hasPrevious = state.previousCursors.isNotEmpty()
            val hasNext = state.output?.let { it.cursor > state.outputStart && it.cursor < it.size } == true
            val canCancel = state.canCancel(selected.job.key)
            if (hasPrevious || hasNext || canCancel) Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasPrevious || hasNext) {
                    IconButton(onClick = controller::previousPage,
                        enabled = state.connected && !state.detailLoading && hasPrevious) {
                        Icon(Lucide.ChevronLeft, contentDescription = strings.previous)
                    }
                    IconButton(onClick = controller::nextPage,
                        enabled = state.connected && !state.detailLoading && hasNext) {
                        Icon(Lucide.ChevronRight, contentDescription = strings.next)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (canCancel) {
                    TextButton(onClick = { controller.requestCancel(selected) },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text(stringResource(R.string.background_commands_cancel_job))
                    }
                }
            }
        }
    }
}
