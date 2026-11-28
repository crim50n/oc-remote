package dev.minios.ocremote.ui.screens.terminal

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.isAmoledTheme
import java.text.DateFormat
import java.util.Date

/** Secondary read-only diagnostics. All interactive terminal UI belongs to ChatScreen. */
@Composable
internal fun TerminalDiagnosticsDialog(state: PersistentTerminalUiState, manager: PersistentTerminalManager, connected: Boolean) {
    if (state.mode == PersistentPanel.TERMINALS) return
    val dismiss = { manager.setMode(PersistentPanel.TERMINALS) }
    AppDialog(onDismissRequest = dismiss) {
        TerminalDiagnosticsContent(state, connected, { manager.refresh() }, dismiss,
            manager::setLiveLog, manager::previousLog, manager::nextLog)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TerminalDiagnosticsContent(state: PersistentTerminalUiState, connected: Boolean,
    refresh: () -> Unit, close: () -> Unit, follow: (Boolean) -> Unit,
    previous: () -> Unit, next: () -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val actions: @Composable () -> Unit = {
        TextButton(onClick = refresh, enabled = connected && !state.loading) { Text(stringResource(R.string.usage_refresh)) }
        TextButton(onClick = close) { Text(stringResource(R.string.close)) }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(if (state.mode == PersistentPanel.HISTORY) R.string.persistent_history_snapshot else R.string.persistent_session_events),
            style = MaterialTheme.typography.titleMedium)
        if (state.loading) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
        if (state.error) Text(stringResource(R.string.persistent_error), color = MaterialTheme.colorScheme.error)
        if (state.mode == PersistentPanel.HISTORY) {
            Text(stringResource(R.string.persistent_history_description), style = MaterialTheme.typography.bodySmall)
            if (state.history == null && !state.loading) Text(stringResource(R.string.persistent_no_current), style = MaterialTheme.typography.bodySmall)
            TerminalText(state.history?.screen?.text.orEmpty(), Modifier.weight(1f))
        } else TerminalEventLog(state, connected, follow, previous, next, Modifier.weight(1f))
        if (desktop) {
            Row(Modifier.align(Alignment.End)) { actions() }
        } else {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
        }
    }
}

@Composable
private fun TerminalEventLog(state: PersistentTerminalUiState, connected: Boolean,
    follow: (Boolean) -> Unit, previous: () -> Unit, next: () -> Unit, modifier: Modifier,
) {
    var expanded by remember(state.logPage, state.session?.id) { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    LaunchedEffect(state.liveLog, state.log?.entries?.lastOrNull()?.sequence) {
        if (state.liveLog && !state.log?.entries.isNullOrEmpty()) listState.scrollToItem(state.log!!.entries.size)
    }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(when {
                state.liveLog && state.logFollowing -> R.string.session_log_live
                state.liveLog -> R.string.persistent_log_connecting
                else -> R.string.persistent_log_paused
            }), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            TextButton(onClick = { follow(!state.liveLog) }, enabled = !state.working && (state.liveLog || connected)) {
                Text(stringResource(if (state.liveLog) R.string.persistent_log_pause else R.string.session_log_follow))
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("persistentLogEntries"), state = listState, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Text(stringResource(R.string.persistent_log_description), style = MaterialTheme.typography.bodySmall) }
            if (state.log?.entries?.isEmpty() == true) item {
                Text(stringResource(R.string.session_log_empty))
                if (state.log.next != null && !state.loading) Text(stringResource(R.string.session_log_no_readable), style = MaterialTheme.typography.bodySmall)
            }
            items(state.log?.entries.orEmpty(), key = { it.sequence }) { entry ->
                Surface(color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shape = MaterialTheme.shapes.small) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable(role = Role.Button) { expanded = if (expanded == entry.id) null else entry.id }) {
                                Text(entry.type, style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(R.string.persistent_log_sequence, entry.sequence), style = MaterialTheme.typography.labelSmall)
                                if (entry.created > 0) Text(remember(entry.created) {
                                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(entry.created))
                                }, style = MaterialTheme.typography.labelSmall)
                            }
                            IconButton(onClick = { clipboard.setText(AnnotatedString(entry.details)) }) {
                                Icon(Lucide.Copy, stringResource(R.string.chat_copy))
                            }
                        }
                        Text(entry.details, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                            maxLines = if (expanded == entry.id) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable { expanded = if (expanded == entry.id) null else entry.id })
                        if (entry.truncated) Text(stringResource(R.string.persistent_truncated), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = previous, enabled = connected && !state.loading && !state.liveLog && state.logPage > 0) {
                Text(stringResource(R.string.workspace_previous_page))
            }
            TextButton(onClick = next, enabled = connected && !state.loading && !state.liveLog && state.log?.hasMore == true) {
                Text(stringResource(R.string.workspace_next_page))
            }
        }
    }
}

@Composable
private fun TerminalText(text: String, modifier: Modifier = Modifier) {
    val shown = text.takeLast(65_536)
    val clipboard = LocalClipboardManager.current
    Column(modifier.fillMaxWidth()) {
        if (text.length > shown.length) Text(stringResource(R.string.persistent_truncated), style = MaterialTheme.typography.bodySmall)
        Surface(modifier = Modifier.weight(1f).fillMaxWidth(),
            color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shape = MaterialTheme.shapes.small) {
            SelectionContainer {
                Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                    Text(shown, modifier = Modifier.padding(8.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), softWrap = false)
                }
            }
        }
        TextButton(onClick = { clipboard.setText(AnnotatedString(shown)) }) { Text(stringResource(R.string.chat_copy)) }
    }
}
