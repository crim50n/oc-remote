package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ForkDialog(
    state: ForkUiState,
    controller: ForkController,
    connected: Boolean,
    onOpenSaved: (String) -> Unit = {},
    onOpen: () -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val actions: @Composable (Modifier) -> Unit = { modifier ->
        FlowRow(
            modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            AppSecondaryButton(controller::close) { Text(stringResource(R.string.close)) }
            if (state.created != null) {
                AppPrimaryButton(onOpen, modifier = Modifier.testTag("fork-open"), enabled = !state.contextChanged) {
                    Text(stringResource(R.string.fork_picker_open))
                }
            } else {
                AppPrimaryButton(
                    controller::submit,
                    modifier = Modifier.testTag("fork-create"),
                    enabled = connected && state.canCreate,
                ) {
                    Text(stringResource(R.string.fork_picker_create))
                }
            }
        }
    }
    AppDialog(controller::close) {
        if (!desktop) ResizeFloatingDialogForIme()
        val body = if (desktop) Modifier else Modifier.weight(1f, fill = false)
        LazyColumn(
            body.fillMaxWidth(),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(stringResource(R.string.fork_picker_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.fork_picker_boundary), style = MaterialTheme.typography.bodySmall)
            }
            item {
                SelectionContainer {
                    Column {
                        Text(state.target?.sessionId.orEmpty(), style = MaterialTheme.typography.labelMedium)
                        Text(state.target?.directory.orEmpty(), style = MaterialTheme.typography.bodySmall)
                        state.target?.workspaceId?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            items(state.savedForks.filter { it.id != state.created?.id }, key = { "saved-${it.id}" }) { saved ->
                Column {
                    Text(stringResource(R.string.fork_picker_created), style = MaterialTheme.typography.labelLarge)
                    SelectionContainer { Text(saved.id, Modifier.testTag("fork-saved-${saved.id}")) }
                    AppSecondaryButton({ onOpenSaved(saved.id) }, enabled = !state.contextChanged) {
                        Text(stringResource(R.string.fork_picker_open))
                    }
                }
            }
            if (state.created != null) {
                item {
                    Text(stringResource(R.string.fork_picker_created), style = MaterialTheme.typography.titleMedium)
                    SelectionContainer { Text(state.created.id, Modifier.testTag("fork-created-id")) }
                    if (state.openError) Text(stringResource(R.string.fork_picker_open_error), color = MaterialTheme.colorScheme.error)
                }
            } else {
                item {
                    OutlinedTextField(state.query, controller::setQuery, Modifier.fillMaxWidth().testTag("fork-search"),
                        label = { Text(stringResource(R.string.fork_picker_search)) }, singleLine = true,
                        enabled = !state.busy && !state.contextChanged && !state.uncertain)
                    Text(stringResource(if (state.nextCursor != null) R.string.fork_picker_search_loaded
                        else R.string.fork_picker_search_scope), style = MaterialTheme.typography.bodySmall)
                }
                if (state.matches.isEmpty() && !state.loading && !state.contextChanged) item {
                    Text(stringResource(R.string.fork_picker_empty))
                }
                items(state.matches, key = { it.id }) { source ->
                    val enabled = !state.busy && !state.contextChanged && !state.uncertain && connected
                    Surface(onClick = { controller.select(source.id) }, enabled = enabled,
                        modifier = Modifier.testTag("fork-source-${source.id}"),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, if (state.selectedId == source.id) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant)) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = state.selectedId == source.id, onClick = null, enabled = enabled)
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                Text(source.text, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                    .format(Date(source.message.info.time.created)), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                if (state.loading) item { dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth()) }
                if (state.historyError) item {
                    Text(stringResource(R.string.fork_picker_history_error), color = MaterialTheme.colorScheme.error)
                }
                if (state.nextCursor != null || state.historyError) item {
                    AppSecondaryButton(controller::loadOlder,
                        modifier = Modifier.testTag("fork-load-older"),
                        enabled = connected && !state.loading && !state.busy && !state.contextChanged && !state.uncertain) {
                        Text(stringResource(if (state.historyError) R.string.retry else R.string.fork_picker_load_older))
                    }
                }
            }
            item {
                if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
                if (state.contextChanged) Text(stringResource(R.string.fork_picker_context_changed), color = MaterialTheme.colorScheme.error)
                if (state.uncertain) Text(stringResource(R.string.fork_picker_uncertain), color = MaterialTheme.colorScheme.error)
                if (state.rejected) Text(stringResource(R.string.fork_picker_rejected), color = MaterialTheme.colorScheme.error)
                if (state.recoveryUnavailable) Text(stringResource(R.string.chat_fork_failed), color = MaterialTheme.colorScheme.error)
                if (state.openError && state.created == null) Text(stringResource(R.string.fork_picker_open_error), color = MaterialTheme.colorScheme.error)
                if (state.busy) {
                    dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    Text(stringResource(R.string.fork_picker_creating))
                }
                Text(stringResource(R.string.fork_picker_draft_hint), style = MaterialTheme.typography.bodySmall)
            }
            if (desktop) item { actions(Modifier) }
        }
        if (!desktop) {
            HorizontalDivider()
            actions(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }
}
