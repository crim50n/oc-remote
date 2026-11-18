package dev.minios.ocremote.ui.screens.files

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkspacePatchDialog(viewModel: WorkspaceFilesViewModel, connected: Boolean) {
    val controller = viewModel.patchController
    val state by controller.state.collectAsState()
    var importTicket by rememberSaveable { mutableStateOf<Long?>(null) }
    var exportTicket by rememberSaveable { mutableStateOf<Long?>(null) }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ticket = importTicket
        importTicket = null
        if (uri != null && ticket != null) viewModel.importPatch(ticket, uri)
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-diff")) { uri ->
        val ticket = exportTicket
        exportTicket = null
        if (uri != null && ticket != null) viewModel.exportPatch(ticket, uri)
    }
    if (!state.visible) return
    val clipboard = LocalClipboardManager.current
    val enabled = connected && !state.busy && state.availability != FeatureAvailability.UNSUPPORTED
    AppDialog(onDismissRequest = controller::close, modifier = Modifier.fillMaxWidth().heightIn(max = 720.dp)) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.workspace_patch_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.workspace_patch_target, viewModel.patchDirectory, viewModel.patchWorkspace.orEmpty()),
                style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.workspace_patch_instructions), style = MaterialTheme.typography.bodySmall)
            if (!connected) Text(stringResource(R.string.workspace_patch_offline), color = MaterialTheme.colorScheme.error)
            state.availability?.takeIf { !it.allowsActions }?.let { ApiFeatureMessage(it) }
            state.error?.let { Text(stringResource(it.messageResource()), color = MaterialTheme.colorScheme.error) }
            if (state.applied) Text(stringResource(R.string.workspace_patch_applied))
            if (state.exported) Text(stringResource(R.string.workspace_file_saved))
            if (state.busy) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = controller::loadRaw, enabled = enabled) { Text(stringResource(R.string.workspace_patch_load)) }
                TextButton(onClick = {
                    controller.copyRaw()?.let { text ->
                        try { clipboard.setText(AnnotatedString(text)) } catch (_: Exception) { controller.copyFailed() }
                    }
                }, enabled = state.preview != null && !state.busy) { Text(stringResource(R.string.chat_copy)) }
                TextButton(onClick = {
                    controller.prepareExport()?.let { exportTicket = it; export.launch("workspace.patch") }
                }, enabled = enabled && state.preview != null) { Text(stringResource(R.string.workspace_patch_export)) }
            }
            state.preview?.let { preview ->
                if (preview.isEmpty()) Text(stringResource(R.string.workspace_patch_empty))
                else SelectionContainer {
                    Text(preview, Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
                if (state.previewTruncated) Text(stringResource(R.string.workspace_patch_truncated), style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = {
                controller.prepareImport()?.let { importTicket = it; import.launch(arrayOf("*/*")) }
            }, enabled = enabled) { Text(stringResource(R.string.workspace_patch_import)) }
            OutlinedTextField(state.draftPage, controller::editPage, enabled = !state.busy,
                label = { Text(stringResource(R.string.workspace_patch_draft)) },
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 10)
            if (state.draftLength > PATCH_PAGE_CHARS || state.draftOffset > 0) {
                Text(stringResource(R.string.workspace_patch_page, state.draftOffset, state.draftLength),
                    style = MaterialTheme.typography.bodySmall)
                FlowRow {
                    TextButton(onClick = controller::previousPage, enabled = !state.busy && state.draftOffset > 0) {
                        Text(stringResource(R.string.workspace_patch_previous))
                    }
                    TextButton(onClick = controller::nextPage, enabled = !state.busy && state.hasNextPage) {
                        Text(stringResource(R.string.workspace_patch_next))
                    }
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (state.busy) TextButton(onClick = controller::cancel) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = controller::close) { Text(stringResource(R.string.close)) }
                TextButton(onClick = controller::applyDraft,
                    enabled = enabled && state.draftLength > 0 && !state.applied) {
                    Text(stringResource(R.string.workspace_patch_apply))
                }
            }
        }
    }
}

private fun WorkspacePatchError.messageResource() = when (this) {
    WorkspacePatchError.SIZE -> R.string.workspace_patch_size
    WorkspacePatchError.PAGE_SIZE -> R.string.workspace_patch_page_size
    WorkspacePatchError.COPY_SIZE -> R.string.workspace_patch_copy_size
    WorkspacePatchError.FORMAT -> R.string.workspace_patch_format
    WorkspacePatchError.NON_GIT -> R.string.workspace_patch_non_git
    WorkspacePatchError.NOT_CLEAN -> R.string.workspace_patch_not_clean
    WorkspacePatchError.NOT_APPLIED -> R.string.workspace_patch_not_applied
    WorkspacePatchError.FAILED -> R.string.workspace_patch_failed
    WorkspacePatchError.CONNECTION_CHANGED -> R.string.workspace_patch_connection_changed
}
