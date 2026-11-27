package dev.minios.ocremote.ui.components

import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.GlobalFileTransferManager
import dev.minios.ocremote.data.repository.LocalDownload
import dev.minios.ocremote.data.repository.FileOpenAction
import dev.minios.ocremote.domain.model.GlobalFileTransfer
import dev.minios.ocremote.domain.model.GlobalTransferStage
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferFailure
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.screens.files.WorkspaceDownloadContract
import dev.minios.ocremote.ui.screens.files.WorkspaceDownloadDestination
import dev.minios.ocremote.ui.screens.files.DownloadedWorkspaceFile
import dev.minios.ocremote.ui.screens.files.workspaceLaunchIntent
import dev.minios.ocremote.ui.theme.baseThemeColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

val LocalOpenFileTransfers = staticCompositionLocalOf<() -> Unit> { {} }

/** Activity-root presentation: no screen owns the transfer lifetime or its recovery actions. */
@Composable
fun GlobalFileTransfers(
    manager: GlobalFileTransferManager,
    openRequested: Boolean,
    onOpenConsumed: () -> Unit,
    content: @Composable () -> Unit,
) {
    val transfers by manager.transfers.collectAsState()
    val downloads by manager.downloads.collectAsState()
    // External-edit associations still wake pending Open requests, but are never Downloads rows.
    val editedCopies by manager.edits.collectAsState()
    val openRequests by manager.openRequests.collectAsState()
    val localFilesReady by manager.localFilesReady.collectAsState()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val restoring by manager.isRestoring.collectAsState()
    val restoreFailed by manager.restoreFailure.collectAsState()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var destinationId by rememberSaveable { mutableStateOf<String?>(null) }
    var destinationRestart by rememberSaveable { mutableStateOf(false) }
    var confirmRestart by rememberSaveable { mutableStateOf<String?>(null) }
    var actionFailed by rememberSaveable { mutableStateOf(false) }
    var saveCopyId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    val removingIds = remember { mutableStateListOf<String>() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copyDestination = rememberLauncherForActivityResult(WorkspaceDownloadContract()) { uri ->
        val file = saveCopyId?.let(manager::localFile)
        saveCopyId = null
        if (uri != null && file != null) actionFailed = manager.saveLocalCopy(file, uri) == null
    }
    val destination = rememberLauncherForActivityResult(WorkspaceDownloadContract()) { uri ->
        val id = destinationId
        destinationId = null
        if (id != null && uri != null) {
            actionFailed = !(if (destinationRestart) manager.restart(id, uri) else manager.resume(id, uri))
        }
    }
    fun recover(item: GlobalFileTransfer, restart: Boolean) {
        actionFailed = false
        if (item.requiresDestination) {
            destinationId = item.id
            destinationRestart = restart
            destination.launch(WorkspaceDownloadDestination(item.file.name, item.file.mime ?: "application/octet-stream"))
        } else actionFailed = !(if (restart) manager.restart(item.id) else manager.resume(item.id))
    }
    fun openLocal(file: LocalDownload, action: FileOpenAction) = manager.requestOpen(file.id, action)
    LaunchedEffect(openRequests, transfers, downloads, editedCopies, lifecycleState, localFilesReady) {
        if (!lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@LaunchedEffect
        for (request in openRequests) {
            val file = manager.localFile(request.id)
            if (file == null) {
                if (localFilesReady && transfers.none { it.id == request.id }) {
                    manager.consumeOpen(request); actionFailed = true; expanded = true
                }
                continue
            }
            try {
                manager.dispatchOpen(request, prepare = {
                    val opened = if (request.action == FileOpenAction.EDIT) manager.prepareExternalEdit(request.id) else file
                    checkNotNull(opened) { "Original edit association is unavailable" }
                    check(manager.retainForSharing(Uri.parse(opened.uri))) { "Local copy is unavailable" }
                    val intent = workspaceLaunchIntent(context,
                        DownloadedWorkspaceFile(opened.uri, opened.mime, opened.name, opened.name),
                        request.action == FileOpenAction.SHARE).apply {
                        if (request.action == FileOpenAction.EDIT) addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                    if (request.action == FileOpenAction.SHARE) Intent.createChooser(intent, opened.name) else intent
                }, resumed = { lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) },
                    launch = { context.startActivity(it) })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // A real launch/preparation failure is visible and explicit retry stays in Downloads.
                // A lifecycle cancellation above leaves the request pending for the next root owner.
                manager.consumeOpen(request)
                Log.e("GlobalFileTransfers", "Unable to open transferred document", e)
                actionFailed = true; expanded = true
            }
        }
    }
    LaunchedEffect(expanded, lifecycleState) {
        if (expanded && lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) manager.refreshLocalFiles()
    }
    LaunchedEffect(openRequested) {
        if (openRequested) { expanded = true; onOpenConsumed() }
    }
    // Automatic editor write-back belongs to the editor, including its internal queue history.
    // Completed file results are presented only through the checked local catalogue, never twice.
    val visibleTransfers = transfers.filterNot { it.editorOnly || it.ownerId.startsWith("edit:") ||
        it.status == GlobalTransferStatus.COMPLETED && it.file.uri != null }
    val visibleDownloads = if (localFilesReady) downloads.filter { it.available && !it.editorOnly } else emptyList()
    val current = visibleTransfers.firstOrNull { it.status == GlobalTransferStatus.RUNNING }
        ?: visibleTransfers.firstOrNull { it.active }
    // Inactive entries and their recovery actions remain in Downloads, not a permanent bottom bar.
    val showProgress = current != null || restoring
    CompositionLocalProvider(LocalOpenFileTransfers provides { expanded = true }) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).then(if (showProgress) Modifier
                .consumeWindowInsets(WindowInsets.navigationBars)
                .consumeWindowInsets(WindowInsets.ime) else Modifier)) {
                content()
            }
            if (showProgress) Surface(
                modifier = Modifier.testTag("activeTransferBar"),
                color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding()) {
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = true }
                            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(if (current?.file?.kind == TransferKind.UPLOAD) Lucide.Upload else Lucide.Download,
                            null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(current?.file?.name ?: stringResource(R.string.transfer_preparing),
                            modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        current?.let {
                            val percent = it.progressPercent
                            Text(if (it.status == GlobalTransferStatus.RUNNING && percent != null) "$percent%" else transferStatusLabel(it),
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1)
                        }
                        Icon(Lucide.ChevronUp, stringResource(R.string.global_transfers_details), Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (current?.active == true || restoring) {
                        val percent = current?.progressPercent
                        if (percent == null) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth().height(2.dp))
                        else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
    if (expanded) AppDialog(onDismissRequest = { expanded = false }) {
        Column(Modifier.fillMaxWidth().heightIn(max = 640.dp).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.downloads_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = { expanded = false }) { Icon(Lucide.X, stringResource(R.string.close), Modifier.size(20.dp)) }
            }
            if (restoring || !localFilesReady) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (restoreFailed != null) Text(stringResource(R.string.global_transfers_restore_failed), color = MaterialTheme.colorScheme.error)
            if (actionFailed) Text(stringResource(R.string.global_transfers_action_failed), color = MaterialTheme.colorScheme.error)
            if (visibleTransfers.isEmpty() && visibleDownloads.isEmpty() && !restoring && localFilesReady)
                Text(stringResource(R.string.global_transfers_empty))
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(visibleTransfers, key = { "transfer:${it.id}" }) { item ->
                    TransferItem(item, onPause = { manager.pause(item.id) }, onCancel = { manager.cancel(item.id) },
                        onResume = { recover(item, false) },
                        onRestart = { if (item.file.kind == TransferKind.UPLOAD) confirmRestart = item.id else recover(item, true) },
                        onDismiss = { manager.dismiss(item.id) })
                }
                items(visibleDownloads, key = { "local:${it.id}" }) { file ->
                    DownloadItem(file, canDelete = manager.canDeleteLocalCopy(file), canRemove = manager.canRemoveFromList(file),
                        removing = file.id in removingIds,
                        onOpen = { openLocal(file, FileOpenAction.OPEN) },
                        onShare = { openLocal(file, FileOpenAction.SHARE) },
                        onSaveAs = { saveCopyId = file.id; copyDestination.launch(WorkspaceDownloadDestination(file.name, file.mime)) },
                        onDelete = { deleteId = file.id },
                        onRemove = {
                            if (file.id !in removingIds) {
                                removingIds.add(file.id)
                                actionFailed = false
                                scope.launch {
                                    try { actionFailed = !manager.removeFromList(file) }
                                    finally { removingIds.remove(file.id) }
                                }
                            }
                        })
                }
            }
        }
    }
    confirmRestart?.let { id ->
        AppDialog(onDismissRequest = { confirmRestart = null }) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.global_transfers_restart), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.global_transfers_upload_restart_warning))
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.global_transfers_restart),
                    onDismiss = { confirmRestart = null }, onConfirm = {
                        transfers.firstOrNull { it.id == id }?.let { recover(it, true) }
                        confirmRestart = null
                    })
            }
        }
    }
    deleteId?.let { id ->
        AppDialog(onDismissRequest = { deleteId = null }) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.downloads_delete_local), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.downloads_delete_warning))
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.downloads_delete_local),
                    onDismiss = { deleteId = null }, onConfirm = {
                        deleteId = null
                        scope.launch {
                            try { manager.localFile(id)?.let { actionFailed = !manager.deleteLocalCopy(it) } }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { Log.e("Downloads", "Could not delete local copy", e); actionFailed = true }
                        }
                    })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadItem(
    file: LocalDownload, canDelete: Boolean, canRemove: Boolean, removing: Boolean,
    onOpen: () -> Unit, onShare: () -> Unit, onSaveAs: () -> Unit, onDelete: () -> Unit, onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val metadata = buildList {
        file.sizeBytes?.let { add(Formatter.formatShortFileSize(context, it)) }
        file.completedAtMillis?.let {
            add(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                java.text.DateFormat.SHORT).format(java.util.Date(it)))
        }
    }.joinToString(" · ")
    Surface(Modifier.fillMaxWidth().testTag("downloadRow:${file.id}"), shape = AppCardShape, color = Color.Transparent,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(file.name, style = MaterialTheme.typography.titleSmall)
            Text(if (metadata.isNotEmpty()) metadata else stringResource(R.string.downloads_local_saved),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            FlowRow(
                modifier = if (canRemove) Modifier.fillMaxWidth() else Modifier,
                horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
            ) {
                TransferActionButton(stringResource(R.string.workspace_open_file), Lucide.ExternalLink, onClick = onOpen)
                TransferActionButton(stringResource(R.string.workspace_share_file), Lucide.Share2, onClick = onShare)
                TransferActionButton(stringResource(R.string.downloads_save_as), Lucide.Save, onClick = onSaveAs)
                if (canDelete) TransferActionButton(stringResource(R.string.downloads_delete_local), Lucide.Trash2,
                    destructive = true, onClick = onDelete)
                else if (canRemove) TextButton(onClick = onRemove, enabled = !removing) {
                    Text(stringResource(R.string.global_transfers_dismiss))
                }
            }
        }
    }
}

@Composable
private fun transferStatusLabel(item: GlobalFileTransfer): String = stringResource(when {
    item.active && item.cancelRequested -> R.string.global_transfers_canceling
    item.active && item.pauseRequested -> R.string.global_transfers_pausing
    item.stage == GlobalTransferStage.SAVING && item.active -> R.string.transfer_saving
    item.localComplete && !item.active && (item.canResume || item.canRestart) -> R.string.global_transfers_ready_to_save
    item.status == GlobalTransferStatus.QUEUED -> R.string.global_transfers_queued
    item.status == GlobalTransferStatus.PAUSED -> R.string.global_transfers_paused
    item.status == GlobalTransferStatus.INTERRUPTED -> R.string.global_transfers_interrupted
    item.status == GlobalTransferStatus.RESTART_REQUIRED -> R.string.global_transfers_needs_restart
    item.status == GlobalTransferStatus.COMPLETED && item.file.kind == TransferKind.UPLOAD -> R.string.workspace_upload_complete
    item.status == GlobalTransferStatus.COMPLETED -> R.string.transfer_complete
    item.status == GlobalTransferStatus.CANCELED -> R.string.global_transfers_canceled
    item.status == GlobalTransferStatus.FAILED -> R.string.transfer_failed
    item.file.kind == TransferKind.UPLOAD -> R.string.transfer_uploading
    else -> R.string.transfer_downloading
})

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferItem(
    item: GlobalFileTransfer,
    onPause: () -> Unit, onCancel: () -> Unit, onResume: () -> Unit, onRestart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val dismissible = !item.active && (!item.durable || !item.canResume && !item.canRestart)
    var menuOpen by remember { mutableStateOf(false) }
    val statusIcon = when (item.status) {
        GlobalTransferStatus.COMPLETED -> Lucide.Check
        GlobalTransferStatus.CANCELED -> Lucide.X
        GlobalTransferStatus.PAUSED -> Lucide.Pause
        GlobalTransferStatus.FAILED, GlobalTransferStatus.INTERRUPTED, GlobalTransferStatus.RESTART_REQUIRED -> Lucide.CircleAlert
        else -> if (item.file.kind == TransferKind.UPLOAD) Lucide.Upload else Lucide.Download
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = AppCardShape,
        color = Color.Transparent,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isAmoledTheme()) 1f else 0.55f)),
    ) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(statusIcon, null, Modifier.size(24.dp),
                tint = if (item.active) MaterialTheme.colorScheme.primary else baseThemeColors().primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(item.file.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(transferStatusLabel(item), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (dismissible) Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options), Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainer,
                    tonalElevation = 0.dp,
                    border = appAmoledBorder(),
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.global_transfers_dismiss)) },
                        onClick = { menuOpen = false; onDismiss() },
                    )
                }
            }
        }
        Text(buildString {
            append(Formatter.formatShortFileSize(context, item.file.bytes))
            if (item.status != GlobalTransferStatus.COMPLETED) item.file.total?.let {
                append(" / "); append(Formatter.formatShortFileSize(context, it))
            }
        }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val percent = item.progressPercent
        if (item.status !in setOf(GlobalTransferStatus.COMPLETED, GlobalTransferStatus.CANCELED)) {
            if (item.active && percent == null) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            else if (percent != null) LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary)
        }
        val reason = when {
            item.cleanupIncomplete -> R.string.global_transfers_cleanup_warning
            item.failure == TransferFailure.CONNECTION_CHANGED -> R.string.global_transfers_matching_configuration
            item.failure == TransferFailure.CACHE_LIMIT -> R.string.global_transfers_cache_limit
            item.failure == TransferFailure.STORAGE_LIMIT -> R.string.global_transfers_storage_limit
            item.failure == TransferFailure.START_REJECTED -> R.string.global_transfers_not_started
            item.failure == TransferFailure.TIME_LIMIT -> R.string.global_transfers_time_limit
            item.status == GlobalTransferStatus.RESTART_REQUIRED -> R.string.global_transfers_restart_required
            item.requiresDestination -> R.string.global_transfers_new_destination
            item.remoteMutationUncertain -> R.string.global_transfers_upload_restart_warning
            else -> null
        }
        reason?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
        if (item.canPause && !item.pauseRequested && !item.cancelRequested) {
            TransferActionButton(stringResource(R.string.global_transfers_pause), Lucide.Pause, onClick = onPause)
        }
        if (item.canResume && !item.active) {
            TransferActionButton(stringResource(if (item.localComplete) R.string.global_transfers_save_local else R.string.global_transfers_resume),
                if (item.localComplete) Lucide.Save else Lucide.Play, onClick = onResume)
        }
        if (item.canRestart && !item.active && !item.localComplete) {
            val chooseDestination = item.failure == TransferFailure.CACHE_LIMIT && item.requiresDestination
            TransferActionButton(stringResource(if (chooseDestination) R.string.downloads_save_as else R.string.global_transfers_restart),
                if (chooseDestination) Lucide.Save else Lucide.RotateCcw, onClick = onRestart)
        }
        if (item.active || item.durable && (item.canResume || item.canRestart)) {
            TransferActionButton(stringResource(R.string.global_transfers_cancel), Lucide.X,
                enabled = !item.cancelRequested, destructive = true, onClick = onCancel)
        }
    }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransferActionButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp),
                tint = (if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    .copy(alpha = if (enabled) 1f else 0.38f))
        }
    }
}
