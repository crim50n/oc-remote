package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.WorkspaceWorktree
import dev.minios.ocremote.domain.model.sameWorktreeDirectory
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.appSelectedItemColor

private val WorktreeFormDraftSaver = listSaver<WorktreeFormDraft, Any>(
    save = { listOf(it.selectionRevision, it.editRevision) + it.baseline.savedValues() +
        it.metadata.savedValues() + listOf(it.name, it.branch, it.from, it.parent) },
    restore = { values ->
        val strings = values.drop(2).map { it as String }
        WorktreeFormDraft(values[0] as Int, values[1] as Int,
            ProjectMetadataFields.restore(strings.take(5)), ProjectMetadataFields.restore(strings.drop(5).take(5)),
            strings[10], strings[11], strings[12], strings[13])
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorktreeDialog(
    state: WorktreeUiState, connected: Boolean,
    onDismiss: () -> Unit, onProject: (Project) -> Unit, onRefresh: () -> Unit,
    onCreate: (String, String, String, String) -> Unit, onRemove: (WorkspaceWorktree) -> Unit,
    onReset: (WorkspaceWorktree) -> Unit,
    onNewSession: (String) -> Unit, onMove: (String, Boolean) -> Unit,
    onUpdateProject: (String, String, String, String) -> Unit, onInitializeGit: () -> Unit,
    onIncludeArchived: (Boolean) -> Unit = {},
    onUpdateCanonicalProject: (String, String, String, String, String) -> Unit = { name, icon, color, start, _ ->
        onUpdateProject(name, icon, color, start)
    },
    onInitializeVcs: (String) -> Unit = { if (it == "git") onInitializeGit() },
    additionalFeatures: Boolean = false,
    onBeginProjectEdit: () -> Unit = {},
) {
    var projectMenu by remember { mutableStateOf(false) }
    var savedForm by rememberSaveable(stateSaver = WorktreeFormDraftSaver) { mutableStateOf(WorktreeFormDraft.from(state)) }
    val form = savedForm.reconcile(state)
    SideEffect { savedForm = form }
    val metadata = form.metadata
    var reset by remember(state.projectSelectionRevision) { mutableStateOf(false) }
    var removing by remember(state.projectSelectionRevision) { mutableStateOf<WorkspaceWorktree?>(null) }
    var moveChanges by remember(state.movingSession?.id) { mutableStateOf(false) }
    var editingProject by remember(state.projectSelectionRevision) { mutableStateOf(false) }
    var advancedProjectEdit by remember(state.projectSelectionRevision) { mutableStateOf(false) }
    var confirmInit by remember(state.projectSelectionRevision) { mutableStateOf(false) }
    var provider by rememberSaveable(state.projectSelectionRevision) { mutableStateOf("git") }
    val enabled = connected && !state.loading && !state.working
    val mutationsEnabled = enabled && !state.identityResolutionPending
    val saveMetadata = {
        if (mutationsEnabled) {
            if (state.v2 && advancedProjectEdit) onUpdateCanonicalProject(metadata.name, metadata.icon, metadata.color, metadata.start, metadata.canonical)
            else onUpdateProject(metadata.name, metadata.icon, metadata.color, metadata.start)
        }
    }
    val createWorktree = { if (mutationsEnabled) onCreate(form.name, form.branch, form.from, form.parent) }
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(if (state.movingSession != null) R.string.session_move else R.string.worktrees_title),
                    Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) { Icon(Lucide.X, stringResource(R.string.close)) }
            }
            if (removing != null) {
                Text(stringResource(if (reset) R.string.worktree_reset_confirm else R.string.worktree_remove_description))
                Text(removing!!.directory, style = MaterialTheme.typography.bodySmall)
                AppDialogActions(stringResource(R.string.cancel), stringResource(if (reset) R.string.worktree_reset else R.string.delete),
                    onDismiss = { removing = null }, onConfirm = { removing?.let { if (reset) onReset(it) else onRemove(it) }; removing = null },
                    confirmEnabled = mutationsEnabled, destructiveConfirm = true)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        TextButton(onClick = { projectMenu = true }, enabled = mutationsEnabled && state.projects.isNotEmpty()) {
                            Text(state.project?.displayName ?: stringResource(R.string.worktree_choose_project),
                                Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Icon(Lucide.ChevronDown, null)
                        }
                        AppDropdownMenu(projectMenu, { projectMenu = false }) {
                            state.projects.forEach { project ->
                                AppDropdownMenuItem(text = {
                                    Column {
                                        Text(project.displayName)
                                        if (project.isArchived) Text(stringResource(R.string.project_archived), style = MaterialTheme.typography.labelSmall)
                                    }
                                }, onClick = { projectMenu = false; onProject(project) })
                            }
                        }
                    }
                    IconButton(onClick = onRefresh, enabled = enabled) { Icon(Lucide.RefreshCw, stringResource(R.string.retry)) }
                }
                if (state.v2 && state.movingSession == null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(state.includeArchived, onIncludeArchived, enabled = enabled)
                    Text(stringResource(R.string.project_include_archived), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
                if (state.project?.isArchived == true) Text(stringResource(R.string.project_archived), style = MaterialTheme.typography.labelMedium)
                if (state.loading || state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (state.identityResolutionPending) {
                    Text(stringResource(R.string.project_vcs_init_refresh), style = MaterialTheme.typography.bodySmall)
                }
                if (state.moveQueued) Text(stringResource(if (state.v2) R.string.session_move_queued else R.string.session_move_complete), color = MaterialTheme.colorScheme.primary)
                if (state.movingSession != null && !state.v2) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(moveChanges, { moveChanges = it }, enabled = enabled && !state.moveQueued)
                    Text(stringResource(R.string.session_move_changes), style = MaterialTheme.typography.bodySmall)
                }
                if (!state.loading && state.projects.isEmpty()) Text(stringResource(R.string.worktree_no_projects))
                state.project?.let { project ->
                    if (state.movingSession == null) {
                        TextButton(onClick = {
                            if (!editingProject) {
                                advancedProjectEdit = additionalFeatures
                                onBeginProjectEdit()
                            }
                            editingProject = !editingProject
                        }, enabled = enabled) {
                            Text(stringResource(R.string.project_metadata_title))
                        }
                        if (editingProject) {
                            if (state.v2 && advancedProjectEdit) {
                                dev.minios.ocremote.ui.components.HardwareSubmitTextField(metadata.canonical, { savedForm = form.copy(metadata = metadata.copy(canonical = it)) }, Modifier.fillMaxWidth(), enabled = enabled,
                                    submitEnabled = mutationsEnabled, onSubmit = saveMetadata,
                                    label = { Text(stringResource(R.string.project_canonical)) },
                                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                                Text(stringResource(R.string.project_canonical_hint), style = MaterialTheme.typography.bodySmall)
                            }
                            dev.minios.ocremote.ui.components.HardwareSubmitTextField(metadata.name, { savedForm = form.copy(metadata = metadata.copy(name = it)) }, Modifier.fillMaxWidth(), enabled = enabled,
                                submitEnabled = mutationsEnabled, onSubmit = saveMetadata,
                                label = { Text(stringResource(R.string.project_metadata_name)) })
                            dev.minios.ocremote.ui.components.HardwareSubmitTextField(metadata.icon, { savedForm = form.copy(metadata = metadata.copy(icon = it)) }, Modifier.fillMaxWidth(), enabled = enabled,
                                submitEnabled = mutationsEnabled, onSubmit = saveMetadata,
                                label = { Text(stringResource(R.string.project_metadata_icon)) })
                            dev.minios.ocremote.ui.components.HardwareSubmitTextField(metadata.color, { savedForm = form.copy(metadata = metadata.copy(color = it)) }, Modifier.fillMaxWidth(), enabled = enabled,
                                submitEnabled = mutationsEnabled, onSubmit = saveMetadata,
                                label = { Text(stringResource(R.string.project_metadata_color)) })
                            OutlinedTextField(metadata.start, { savedForm = form.copy(metadata = metadata.copy(start = it)) }, Modifier.fillMaxWidth(), enabled = enabled,
                                label = { Text(stringResource(R.string.project_metadata_start)) })
                            Text(stringResource(R.string.project_metadata_start_hint), style = MaterialTheme.typography.bodySmall)
                            AppPrimaryButton(onClick = saveMetadata, enabled = mutationsEnabled) {
                                Text(stringResource(R.string.server_save))
                            }
                        }
                        if (state.initializedProvider != null && project.vcs.isNullOrBlank()) {
                            if (!state.identityResolutionPending) {
                                Text(stringResource(R.string.project_vcs_init_refresh), style = MaterialTheme.typography.bodySmall)
                            }
                        } else if (project.vcs.isNullOrBlank()) {
                            if (state.v2) {
                                Text(stringResource(R.string.project_vcs_init_provider), style = MaterialTheme.typography.labelLarge)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("git" to "Git", "hg" to "Mercurial (hg)").forEach { (id, label) ->
                                        FilterChip(selected = provider == id, onClick = { provider = id; confirmInit = false },
                                            enabled = enabled, label = { Text(label) },
                                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = appSelectedItemColor()),
                                            leadingIcon = if (provider == id) ({ Icon(Lucide.Check, null, Modifier.size(18.dp)) }) else null)
                                    }
                                }
                                Text(stringResource(R.string.project_vcs_init_hint), style = MaterialTheme.typography.bodySmall)
                            }
                            val selectedProvider = if (state.v2) provider else "git"
                            val providerName = if (selectedProvider == "hg") "Mercurial (hg)" else "Git"
                            val initLabel = if (state.v2) stringResource(R.string.project_vcs_init, providerName)
                                else stringResource(R.string.project_git_init)
                            if (confirmInit) {
                                val directory = state.operationDirectory ?: project.worktree.ifBlank { project.path }
                                Text(if (state.v2) stringResource(R.string.project_vcs_init_confirm, providerName, directory)
                                    else stringResource(R.string.project_git_init_confirm, directory))
                                AppDialogActions(stringResource(R.string.cancel), initLabel,
                                    onDismiss = { confirmInit = false }, onConfirm = {
                                        confirmInit = false
                                        onInitializeVcs(selectedProvider)
                                    }, confirmEnabled = mutationsEnabled)
                            } else TextButton(onClick = { confirmInit = true }, enabled = mutationsEnabled) {
                                Text(initLabel)
                            }
                        }
                        dev.minios.ocremote.ui.components.HardwareSubmitTextField(form.name, { savedForm = form.copy(name = it) }, Modifier.fillMaxWidth(),
                            submitEnabled = mutationsEnabled, onSubmit = createWorktree,
                            enabled = enabled, label = { Text(stringResource(R.string.worktree_name)) })
                        if (state.v2) {
                            dev.minios.ocremote.ui.components.HardwareSubmitTextField(form.branch, { savedForm = form.copy(branch = it) }, Modifier.fillMaxWidth(), enabled = enabled,
                                submitEnabled = mutationsEnabled, onSubmit = createWorktree,
                                label = { Text(stringResource(R.string.worktree_branch)) })
                            dev.minios.ocremote.ui.components.HardwareSubmitTextField(form.from, { savedForm = form.copy(from = it) }, Modifier.fillMaxWidth(), enabled = enabled,
                                submitEnabled = mutationsEnabled, onSubmit = createWorktree,
                                label = { Text(stringResource(R.string.worktree_from)) })
                            dev.minios.ocremote.ui.components.HardwareSubmitTextField(form.parent, { savedForm = form.copy(parent = it) }, Modifier.fillMaxWidth(), enabled = enabled,
                                submitEnabled = mutationsEnabled, onSubmit = createWorktree,
                                label = { Text(stringResource(R.string.worktree_parent)) })
                        }
                        AppPrimaryButton(onClick = createWorktree, enabled = mutationsEnabled) {
                            Icon(Lucide.Plus, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.worktree_create))
                        }
                    }
                    val root = project.worktree.ifBlank { project.path }
                    val entries = (if (root.isNotBlank()) listOf(WorkspaceWorktree(root)) else emptyList()) +
                        state.worktrees.filterNot { sameWorktreeDirectory(it.directory, root) }
                    entries.forEach { entry ->
                        val isRoot = sameWorktreeDirectory(entry.directory, root)
                        HorizontalDivider()
                        Text(if (isRoot) stringResource(R.string.worktree_root) else entry.name ?: entry.directory.substringAfterLast('/'),
                            style = MaterialTheme.typography.titleSmall)
                        Text(entry.directory, style = MaterialTheme.typography.bodySmall)
                        entry.branch?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            if (state.movingSession != null) {
                                TextButton(onClick = { onMove(entry.directory, moveChanges) }, enabled = mutationsEnabled && state.canMove && !state.moveQueued &&
                                    !sameWorktreeDirectory(entry.directory, state.movingSession.directory)) {
                                    Text(stringResource(R.string.session_move_here))
                                }
                            } else {
                                TextButton(onClick = { onNewSession(entry.directory) }, enabled = mutationsEnabled) { Text(stringResource(R.string.sessions_new)) }
                                if (!isRoot && !state.v2) TextButton(onClick = { reset = true; removing = entry }, enabled = mutationsEnabled) {
                                    Text(stringResource(R.string.worktree_reset))
                                }
                                if (!isRoot) IconButton(onClick = { reset = false; removing = entry }, enabled = mutationsEnabled) {
                                    Icon(Lucide.Trash2, stringResource(R.string.delete), tint = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
