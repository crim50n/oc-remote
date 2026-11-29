package dev.minios.ocremote.ui.screens.sessions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import dev.minios.ocremote.ui.components.HardwareSubmitTextField
import dev.minios.ocremote.ui.components.LoadingIndicator
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.ui.components.SettingsModalClose
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.backIcon

private val WorktreeEditorSaver = listSaver<WorktreeEditorState, Any>(
    save = { editor ->
        val visit = editor.visit
        listOf(visit != null, visit?.openRevision ?: 0, visit?.projectSelectionRevision ?: 0,
            visit?.step?.name.orEmpty(), visit?.advancedCreate == true, visit?.advancedProjectEdit == true,
            visit?.provider.orEmpty(), visit?.confirmationDirectory.orEmpty()) + editor.drafts.savedValues()
    },
    restore = { values ->
        WorktreeEditorState(WorktreeDraftBook.restore(values.drop(8))).apply {
            if (values[0] as Boolean) {
                visit = WorktreeVisit(values[1] as Int, values[2] as Int, WorktreePage.valueOf(values[3] as String),
                    values[4] as Boolean, values[5] as Boolean, values[6] as String,
                    (values[7] as String).takeIf(String::isNotBlank))
            }
        }
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorktreeDialog(
    state: WorktreeUiState,
    connected: Boolean,
    onDismiss: () -> Unit,
    onProject: (Project) -> Unit,
    onRefresh: () -> Unit,
    onCreate: (String, String, String, String) -> Unit,
    onRemove: (WorkspaceWorktree) -> Unit,
    onReset: (WorkspaceWorktree) -> Unit,
    onNewSession: (String) -> Unit,
    onMove: (String, Boolean) -> Unit,
    onUpdateProject: (String, String, String, String) -> Unit,
    onInitializeGit: () -> Unit,
    onIncludeArchived: (Boolean) -> Unit = {},
    onUpdateCanonicalProject: (String, String, String, String, String) -> Unit = { name, icon, color, start, _ ->
        onUpdateProject(name, icon, color, start)
    },
    onInitializeVcs: (String) -> Unit = { if (it == "git") onInitializeGit() },
    additionalFeatures: Boolean = false,
    onBeginProjectEdit: () -> Unit = {},
    onRetryRead: () -> Unit = onRefresh,
    connecting: Boolean = false,
    onConnect: () -> Unit = {},
    asPage: Boolean = !LocalSettingsDesktopLayout.current && state.movingSession == null,
    editorState: WorktreeEditorState? = null,
    creatingSession: Boolean = false,
    sessionCreationFailed: Boolean = false,
    active: Boolean = true,
) {
    val editor = editorState ?: rememberSaveable(saver = WorktreeEditorSaver) { WorktreeEditorState() }
    val drafts = editor.drafts.reconcile(state)
    if (editorState == null) SideEffect { editor.reconcile(state) }
    if (!state.visible) return

    val latestState = rememberUpdatedState(state)
    val form = drafts.active ?: WorktreeFormDraft.from(state)
    val visit = editor.visitFor(state)
    val editCanonical = state.v2 && visit.advancedProjectEdit && additionalFeatures
    fun updateVisit(transform: (WorktreeVisit) -> WorktreeVisit) {
        editor.visit = transform(editor.visitFor(state))
    }
    val movingSession = state.movingSession
    val page = if (movingSession != null) WorktreePage.LIST else visit.step
    val confirmationDirectory = visit.confirmationDirectory
    val desktop = LocalSettingsDesktopLayout.current
    val inPage = asPage && movingSession == null
    var moveChanges by rememberSaveable(state.openRevision, movingSession?.id) { mutableStateOf(false) }
    val enabled = connected && !state.loading && !state.working && !creatingSession
    val mutationsEnabled = enabled && !state.identityResolutionPending && state.project != null
    val refreshEnabled = enabled && state.moveVerificationDirectory == null &&
        !state.identityResolutionPending && state.readError == null
    val navigateBack = { updateVisit { it.copy(step = WorktreePage.LIST) } }
    val edit = { draft: WorktreeFormDraft -> editor.updateDrafts(drafts.edit(draft)) }
    val metadata = form.metadata
    val selectedProvider = if (state.v2) visit.provider else "git"
    val providerName = if (selectedProvider == "hg") "Mercurial (hg)" else "Git"
    val initializeLabel = if (state.v2) stringResource(R.string.project_vcs_init, providerName)
        else stringResource(R.string.project_git_init)
    val pageAction = page.action
    val pageFailure = state.operationFailure?.takeIf { failure ->
        when (page) {
            WorktreePage.LIST -> true
            WorktreePage.REMOVE, WorktreePage.RESET -> failure.operation.action == pageAction &&
                confirmationDirectory?.let { sameWorktreeDirectory(failure.operation.directory, it) } == true
            else -> failure.operation.action == pageAction
        }
    }
    val title = when (page) {
        WorktreePage.LIST -> movingSession?.let { session ->
            stringResource(R.string.worktree_move_title, session.title?.takeIf(String::isNotBlank)
                ?: stringResource(R.string.session_untitled))
        } ?: stringResource(R.string.worktrees_title)
        WorktreePage.CREATE -> stringResource(R.string.worktree_create)
        WorktreePage.PROJECT -> stringResource(R.string.project_metadata_title)
        WorktreePage.INITIALIZE -> if (state.v2) stringResource(R.string.worktree_initialize_repository) else initializeLabel
        WorktreePage.REMOVE -> stringResource(R.string.delete)
        WorktreePage.RESET -> stringResource(R.string.worktree_reset)
    }
    val pageFocus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val closeOrBack = {
        if (inPage) {
            pageFocus.clearFocus()
            keyboard?.hide()
        }
        if (page == WorktreePage.LIST) onDismiss() else navigateBack()
    }
    WorktreeWindow(inPage, active = active, onBack = closeOrBack) {
        val focus = LocalFocusManager.current
        val create = {
            if (mutationsEnabled) {
                focus.clearFocus()
                onCreate(form.name, form.branch, form.from, form.parent)
            }
        }
        val saveMetadata = {
            if (mutationsEnabled) {
                focus.clearFocus()
                if (editCanonical) {
                    onUpdateCanonicalProject(metadata.name, metadata.icon, metadata.color, metadata.start, metadata.canonical)
                } else {
                    onUpdateProject(metadata.name, metadata.icon, metadata.color, metadata.start)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .padding(start = if (inPage || page != WorktreePage.LIST) 4.dp else 16.dp, end = 8.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inPage || page != WorktreePage.LIST) {
                IconButton(onClick = closeOrBack) { Icon(backIcon(), stringResource(R.string.back)) }
            }
            Text(
                title,
                Modifier.weight(1f).testTag("worktreeHeading").semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            if (inPage && page == WorktreePage.LIST && state.project != null) WorktreeRefreshButton(onRefresh, refreshEnabled)
            if (!inPage && desktop && page == WorktreePage.LIST) SettingsModalClose(onClose = onDismiss)
        }
        key(page, state.projectSelectionRevision) {
            Column(
                Modifier.weight(1f, fill = inPage).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (movingSession != null) {
                    val directory = state.currentDirectory?.takeIf(String::isNotBlank)
                    WorktreePath(if (directory != null) stringResource(R.string.worktree_move_source, directory)
                        else stringResource(R.string.worktree_move_source_unknown))
                }
                WorktreeStatus(state, page == WorktreePage.LIST, pageFailure, connected, connecting, enabled,
                    onConnect, onRetryRead)
                if (creatingSession) LoadingLine(Modifier.fillMaxWidth())
                if (sessionCreationFailed) {
                    Text(stringResource(R.string.chat_session_create_failed),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                }
                if (movingSession == null && drafts.alternatives.isNotEmpty() &&
                    (page == WorktreePage.LIST || page == WorktreePage.CREATE || page == WorktreePage.PROJECT)
                ) {
                    key(drafts.scope, state.openRevision, state.projectSelectionRevision) {
                        WorktreeDraftPicker(
                            draft = form,
                            alternatives = drafts.alternatives,
                            enabled = mutationsEnabled,
                            onChoose = { chosen ->
                                val latest = latestState.value
                                val current = editor.drafts.reconcile(latest)
                                if (current.scope == drafts.scope && current.openRevision == drafts.openRevision &&
                                    current.selectionRevision == drafts.selectionRevision
                                ) {
                                    val switched = current.useAlternative(chosen, latest)
                                    if (switched != current) {
                                        focus.clearFocus()
                                        editor.updateDrafts(switched)
                                    }
                                }
                            },
                        )
                    }
                }
                when (page) {
                    WorktreePage.LIST -> WorktreeList(
                        state, connected, enabled, mutationsEnabled, moveChanges, { moveChanges = it },
                        onProject, onRefresh.takeIf { !inPage && desktop }, refreshEnabled, onIncludeArchived, onMove, onNewSession,
                        onEditProject = {
                            onBeginProjectEdit()
                            updateVisit { it.copy(step = WorktreePage.PROJECT, advancedProjectEdit = additionalFeatures) }
                        },
                        onInitialize = { updateVisit { it.copy(step = WorktreePage.INITIALIZE) } },
                        onConfirmAction = { action, entry ->
                            val step = if (action == WorktreeAction.RESET) WorktreePage.RESET else WorktreePage.REMOVE
                            updateVisit { it.copy(step = step, confirmationDirectory = entry.directory) }
                        },
                    )
                    WorktreePage.CREATE -> {
                        WorktreePath(state.project?.worktree.orEmpty().ifBlank { state.project?.path.orEmpty() })
                        WorktreeCreateForm(
                            form, edit, state.v2, visit.advancedCreate,
                            { updateVisit { it.copy(advancedCreate = !it.advancedCreate) } },
                            enabled, mutationsEnabled, create,
                        )
                    }
                    WorktreePage.PROJECT -> WorktreeProjectForm(
                        metadata, { edit(form.copy(metadata = it)) }, editCanonical,
                        enabled, mutationsEnabled, saveMetadata,
                    )
                    WorktreePage.INITIALIZE -> {
                        if (state.v2) {
                            Text(stringResource(R.string.project_vcs_init_provider), style = MaterialTheme.typography.labelLarge)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("git" to "Git", "hg" to "Mercurial (hg)").forEach { (id, label) ->
                                    FilterChip(
                                        selected = visit.provider == id, onClick = { updateVisit { it.copy(provider = id) } },
                                        enabled = mutationsEnabled, label = { Text(label) },
                                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = appSelectedItemColor()),
                                        leadingIcon = if (visit.provider == id) ({ Icon(Lucide.Check, null, Modifier.size(18.dp)) }) else null,
                                    )
                                }
                            }
                            Text(stringResource(R.string.project_vcs_init_hint), style = MaterialTheme.typography.bodySmall)
                        }
                        val directory = state.operationDirectory ?: state.project?.let { it.worktree.ifBlank { it.path } }.orEmpty()
                        Text(if (state.v2) stringResource(R.string.project_vcs_init_confirm, providerName, directory)
                            else stringResource(R.string.project_git_init_confirm, directory))
                    }
                    WorktreePage.REMOVE, WorktreePage.RESET -> {
                        Text(stringResource(when {
                            page == WorktreePage.RESET -> R.string.worktree_reset_confirm
                            state.v2 -> R.string.worktree_remove_confirm_v2
                            else -> R.string.worktree_remove_confirm_v1
                        }))
                        WorktreePath(confirmationDirectory.orEmpty())
                    }
                }
            }
        }
        if (page == WorktreePage.LIST) {
            val createAvailable = movingSession == null && state.project != null
            val closeAvailable = !inPage && !desktop
            val refreshAvailable = closeAvailable && state.project != null
            if (createAvailable || closeAvailable || refreshAvailable) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(
                        horizontal = if (closeAvailable) 8.dp else 16.dp,
                        vertical = if (closeAvailable) 0.dp else 8.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    if (refreshAvailable) WorktreeRefreshButton(onRefresh, refreshEnabled)
                    if (closeAvailable) SettingsModalClose(onClose = onDismiss)
                    if (createAvailable) {
                        AppPrimaryButton(
                            onClick = { updateVisit { it.copy(step = WorktreePage.CREATE) } },
                            enabled = mutationsEnabled,
                        ) {
                            Icon(Lucide.Plus, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.worktree_create))
                        }
                    }
                }
            }
        } else {
            val label = when (page) {
                WorktreePage.CREATE -> stringResource(R.string.worktree_create)
                WorktreePage.PROJECT -> stringResource(R.string.server_save)
                WorktreePage.INITIALIZE -> initializeLabel
                WorktreePage.REMOVE -> stringResource(R.string.delete)
                WorktreePage.RESET -> stringResource(R.string.worktree_reset)
                WorktreePage.LIST -> error("List has no form confirmation")
            }
            val target = confirmationDirectory?.let { directory ->
                state.worktrees.firstOrNull { sameWorktreeDirectory(it.directory, directory) }
            }
            val root = state.project?.let { it.worktree.ifBlank { it.path } }.orEmpty()
            val canConfirm = mutationsEnabled && when (page) {
                WorktreePage.REMOVE, WorktreePage.RESET -> target != null && root.isNotBlank() &&
                    !sameWorktreeDirectory(target.directory, root) && (page != WorktreePage.RESET || !state.v2)
                WorktreePage.INITIALIZE -> state.initializedProvider == null && state.project?.vcs.isNullOrBlank()
                else -> true
            }
            AppDialogActions(
                dismissText = stringResource(R.string.cancel),
                confirmText = if (pageFailure != null) stringResource(R.string.retry) else label,
                onDismiss = closeOrBack,
                onConfirm = {
                    if (canConfirm) when (page) {
                        WorktreePage.CREATE -> create()
                        WorktreePage.PROJECT -> saveMetadata()
                        WorktreePage.INITIALIZE -> onInitializeVcs(selectedProvider)
                        WorktreePage.REMOVE -> target?.let(onRemove)
                        WorktreePage.RESET -> target?.let(onReset)
                        WorktreePage.LIST -> Unit
                    }
                },
                confirmEnabled = canConfirm,
                destructiveConfirm = page == WorktreePage.REMOVE || page == WorktreePage.RESET,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("worktreeFormActions"),
            )
        }
    }
}

@Composable
private fun WorktreeWindow(
    inPage: Boolean,
    active: Boolean,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (inPage) {
        BackHandler(enabled = active, onBack = onBack)
        Surface(Modifier.fillMaxSize().testTag("worktreePage"), color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
                content = content,
            )
        }
    } else {
        AppDialog(onDismissRequest = onBack) {
            ResizeFloatingDialogForIme()
            content()
        }
    }
}

@Composable
private fun WorktreeDraftPicker(
    draft: WorktreeFormDraft,
    alternatives: List<WorktreeFormDraft>,
    enabled: Boolean,
    onChoose: (WorktreeFormDraft) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, enabled = enabled) {
            Text(stringResource(R.string.artifact_local_drafts))
            Spacer(Modifier.width(4.dp))
            Icon(Lucide.ChevronDown, null, Modifier.size(16.dp))
        }
        AppDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            (listOf(draft) + alternatives).forEachIndexed { index, option ->
                val metadata = option.metadata
                val baseline = option.baseline
                val summary = listOfNotNull(
                    option.name.takeIf { it.isNotBlank() },
                    option.branch.takeIf { it.isNotBlank() },
                    option.from.takeIf { it.isNotBlank() },
                    option.parent.takeIf { it.isNotBlank() },
                    metadata.name.takeIf { it != baseline.name }?.ifBlank { "—" },
                    metadata.canonical.takeIf { it != baseline.canonical }?.ifBlank { "—" },
                    stringResource(R.string.project_metadata_icon).takeIf { metadata.icon != baseline.icon },
                    stringResource(R.string.project_metadata_color).takeIf { metadata.color != baseline.color },
                    stringResource(R.string.project_metadata_start).takeIf { metadata.start != baseline.start },
                ).distinct().joinToString(" · ")
                AppDropdownMenuItem(
                    text = {
                        Column {
                            Text("${stringResource(R.string.session_tabs_draft)} ${index + 1}")
                            if (summary.isNotEmpty()) {
                                Text(
                                    summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    onClick = { if (index > 0) onChoose(option) },
                    trailingIcon = if (index == 0) ({ Icon(Lucide.Check, null) }) else null,
                    enabled = enabled,
                )
            }
        }
    }
}

@Composable
private fun WorktreeStatus(
    state: WorktreeUiState,
    listPage: Boolean,
    failure: WorktreeOperationFailure?,
    connected: Boolean,
    connecting: Boolean,
    enabled: Boolean,
    onConnect: () -> Unit,
    onRetryRead: () -> Unit,
) {
    val announcement = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    val decorative = Modifier.clearAndSetSemantics {}
    if (!connected) {
        Text(stringResource(if (connecting) R.string.home_connecting else R.string.chat_server_disconnected),
            announcement, color = if (connecting) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
        if (!connecting) TextButton(onClick = onConnect) { Text(stringResource(R.string.connect)) }
    }
    val read = state.read
    val operation = state.operation
    if (operation != null || (connected && read != null)) {
        val label = when {
            state.identityResolutionPending -> stringResource(R.string.worktree_resolving_project)
            (operation?.action == WorktreeAction.SAVE_PROJECT || operation?.action == WorktreeAction.INITIALIZE) &&
                state.completedOperation != null -> stringResource(R.string.worktree_refreshing)
            operation != null -> stringResource(when (operation.action) {
                WorktreeAction.CREATE -> R.string.worktree_creating
                WorktreeAction.REMOVE -> R.string.worktree_removing
                WorktreeAction.RESET -> R.string.worktree_resetting
                WorktreeAction.MOVE -> if (state.moveVerificationDirectory != null) R.string.worktree_verifying_move
                    else R.string.worktree_moving
                WorktreeAction.SAVE_PROJECT -> R.string.worktree_saving_project
                WorktreeAction.INITIALIZE -> R.string.worktree_initializing
            })
            read == WorktreeRead.VERIFY_MOVE -> stringResource(R.string.worktree_verifying_move)
            read == WorktreeRead.LOAD -> stringResource(R.string.worktree_loading)
            else -> stringResource(R.string.worktree_refreshing)
        }
        val directory = operation?.directory ?: if (read == WorktreeRead.VERIFY_MOVE) state.moveVerificationDirectory
            else state.operationDirectory
        if (operation == null && read == WorktreeRead.LOAD && !state.identityResolutionPending) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LoadingIndicator(modifier = decorative)
                Text(label, announcement)
            }
        } else {
            LoadingLine(Modifier.fillMaxWidth().then(decorative))
            Text(label, announcement)
        }
        directory?.let { WorktreePath(it) }
    }
    state.completedOperation?.takeIf { listPage && !state.working && it.action != WorktreeAction.CREATE }?.let { completed ->
        val label = when (completed.action) {
            WorktreeAction.MOVE -> if (state.moveOutcome == WorktreeMoveOutcome.REQUESTED) R.string.session_move_queued
                else R.string.session_move_complete
            WorktreeAction.REMOVE -> R.string.worktree_removed
            WorktreeAction.RESET -> R.string.worktree_reset_done
            WorktreeAction.SAVE_PROJECT -> R.string.worktree_project_saved
            WorktreeAction.INITIALIZE -> R.string.worktree_repository_initialized
            WorktreeAction.CREATE -> R.string.worktree_created
        }
        Text(stringResource(label), announcement, color = MaterialTheme.colorScheme.primary)
        WorktreePath(completed.directory)
    }
    if (state.identityResolutionPending && !state.working && !state.loading) {
        Text(stringResource(R.string.project_vcs_init_refresh), announcement, style = MaterialTheme.typography.bodySmall)
    }
    if (state.initializedProvider != null && !state.identityResolutionPending && state.project?.vcs.isNullOrBlank() &&
        !state.loading && !state.working && state.readError == null
    ) {
        Text(stringResource(R.string.project_vcs_init_refresh), style = MaterialTheme.typography.bodySmall)
    }
    state.readError?.takeIf { connected && listPage }?.let { detail ->
        Text(stringResource(if (state.moveVerificationDirectory != null) R.string.worktree_move_verification_failed
            else R.string.worktree_load_failed), announcement, color = MaterialTheme.colorScheme.error)
        WorktreePath(detail)
        TextButton(onClick = onRetryRead, enabled = enabled) { Text(stringResource(R.string.retry)) }
    }
    if (failure != null) {
        val action = stringResource(when (failure.operation.action) {
            WorktreeAction.CREATE -> R.string.worktree_create
            WorktreeAction.REMOVE -> R.string.delete
            WorktreeAction.RESET -> R.string.worktree_reset
            WorktreeAction.MOVE -> R.string.session_move_here
            WorktreeAction.SAVE_PROJECT -> R.string.project_metadata_title
            WorktreeAction.INITIALIZE -> R.string.worktree_initialize_repository
        })
        Text(stringResource(R.string.worktree_action_failed, action), announcement, color = MaterialTheme.colorScheme.error)
        WorktreePath(failure.operation.directory)
        WorktreePath(failure.detail)
    }
}

@Composable
private fun WorktreeList(
    state: WorktreeUiState,
    connected: Boolean,
    enabled: Boolean,
    mutationsEnabled: Boolean,
    moveChanges: Boolean,
    onMoveChanges: (Boolean) -> Unit,
    onProject: (Project) -> Unit,
    onRefresh: (() -> Unit)?,
    refreshEnabled: Boolean,
    onIncludeArchived: (Boolean) -> Unit,
    onMove: (String, Boolean) -> Unit,
    onNewSession: (String) -> Unit,
    onEditProject: () -> Unit,
    onInitialize: () -> Unit,
    onConfirmAction: (WorktreeAction, WorkspaceWorktree) -> Unit,
) {
    val project = state.project
    val moving = state.movingSession != null
    if (project != null) {
        WorktreeProjectPicker(
            project, state.projects,
            pickerEnabled = mutationsEnabled && state.moveOutcome == null && state.moveVerificationDirectory == null,
            refreshEnabled = refreshEnabled,
            onProject, onRefresh,
            onEditProject = onEditProject.takeUnless { moving },
            onInitialize = onInitialize.takeIf {
                !moving && state.initializedProvider == null && project.vcs.isNullOrBlank()
            },
            v2 = state.v2,
        )
    }
    if (state.v2 && !moving && state.catalogLoaded) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(state.includeArchived, onIncludeArchived, enabled = enabled)
            Text(stringResource(R.string.project_include_archived), style = MaterialTheme.typography.bodySmall)
        }
    }
    val ready = connected && !state.loading && !state.working && state.entriesLoaded &&
        state.readError == null && !state.identityResolutionPending
    if (ready && state.projects.isEmpty()) Text(stringResource(when {
        !moving -> R.string.worktree_no_projects
        !state.canMove -> R.string.worktree_move_unavailable
        else -> R.string.worktree_no_move_destination
    }))
    if (project == null || (!state.entriesLoaded && state.readError == null)) return

    val canOfferMove = state.canMove && state.moveOutcome == null && state.moveVerificationDirectory == null
    if (moving && !state.v2 && canOfferMove && state.entries.any { !state.isCurrentDirectory(it.directory) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(moveChanges, onMoveChanges, enabled = mutationsEnabled)
            Text(stringResource(R.string.session_move_changes), style = MaterialTheme.typography.bodySmall)
        }
    }
    val root = project.worktree.ifBlank { project.path }
    state.entries.forEach { entry ->
        key(entry.directory) {
            WorktreeRow(
                entry = entry,
                isRoot = sameWorktreeDirectory(entry.directory, root),
                highlighted = entry.directory == state.createdDirectory,
                moving = moving,
                current = state.isCurrentDirectory(entry.directory),
                canOfferMove = canOfferMove,
                enabled = mutationsEnabled,
                v2 = state.v2,
                retryMove = state.operationFailure?.operation == WorktreeOperation(WorktreeAction.MOVE, entry.directory),
                onMove = { onMove(entry.directory, moveChanges) },
                onNewSession = { onNewSession(entry.directory) },
                onConfirmAction = { action -> onConfirmAction(action, entry) },
            )
        }
    }
    if (moving && ready && state.moveOutcome == null) {
        when {
            !state.canMove -> Text(stringResource(R.string.worktree_move_unavailable))
            canOfferMove && state.entries.none { !state.isCurrentDirectory(it.directory) } ->
                Text(stringResource(R.string.worktree_no_move_destination))
        }
    }
}

@Composable
private fun WorktreeProjectPicker(
    project: Project,
    projects: List<Project>,
    pickerEnabled: Boolean,
    refreshEnabled: Boolean,
    onProject: (Project) -> Unit,
    onRefresh: (() -> Unit)?,
    onEditProject: (() -> Unit)?,
    onInitialize: (() -> Unit)?,
    v2: Boolean,
) {
    var projectMenu by remember { mutableStateOf(false) }
    var actionsMenu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (projects.size == 1) {
            Text(project.displayName, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        } else {
            Box(Modifier.weight(1f)) {
                TextButton(onClick = { projectMenu = true }, enabled = pickerEnabled) {
                    Text(project.displayName, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Icon(Lucide.ChevronDown, null)
                }
                AppDropdownMenu(projectMenu, { projectMenu = false }) {
                    projects.forEach { item ->
                        AppDropdownMenuItem(text = {
                            Column {
                                Text(item.displayName)
                                WorktreePath(item.worktree.ifBlank { item.path })
                                if (item.isArchived) Text(stringResource(R.string.project_archived),
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }, onClick = {
                            projectMenu = false
                            if (pickerEnabled && item.id != project.id) onProject(item)
                        }, enabled = pickerEnabled)
                    }
                }
            }
        }
        if (onRefresh != null) WorktreeRefreshButton(onRefresh, refreshEnabled)
        if (onEditProject != null || onInitialize != null) {
            Box {
                IconButton(onClick = { actionsMenu = true }, enabled = pickerEnabled) {
                    Icon(Lucide.EllipsisVertical, stringResource(R.string.worktree_project_actions))
                }
                AppDropdownMenu(actionsMenu, { actionsMenu = false }) {
                    onEditProject?.let {
                        AppDropdownMenuItem(text = { Text(stringResource(R.string.project_metadata_title)) },
                            onClick = { actionsMenu = false; it() }, enabled = pickerEnabled)
                    }
                    onInitialize?.let {
                        AppDropdownMenuItem(text = { Text(stringResource(if (v2) R.string.worktree_initialize_repository
                            else R.string.project_git_init)) }, onClick = { actionsMenu = false; it() }, enabled = pickerEnabled)
                    }
                }
            }
        }
    }
    if (project.isArchived) Text(stringResource(R.string.project_archived), style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun WorktreeRefreshButton(onRefresh: () -> Unit, enabled: Boolean) {
    IconButton(onClick = onRefresh, enabled = enabled) {
        Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorktreeRow(
    entry: WorkspaceWorktree,
    isRoot: Boolean,
    highlighted: Boolean,
    moving: Boolean,
    current: Boolean,
    canOfferMove: Boolean,
    enabled: Boolean,
    v2: Boolean,
    retryMove: Boolean,
    onMove: () -> Unit,
    onNewSession: () -> Unit,
    onConfirmAction: (WorktreeAction) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    HorizontalDivider()
    Surface(color = if (highlighted) appSelectedItemColor() else androidx.compose.ui.graphics.Color.Transparent,
        shape = MaterialTheme.shapes.small) {
        Column(Modifier.fillMaxWidth().padding(horizontal = if (highlighted) 8.dp else 0.dp, vertical = 4.dp)) {
            val fallbackName = entry.directory.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
            Text(if (isRoot) stringResource(R.string.worktree_root) else entry.name?.takeIf(String::isNotBlank) ?: fallbackName,
                style = MaterialTheme.typography.titleSmall)
            WorktreePath(entry.directory)
            entry.branch?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            if (highlighted) Text(stringResource(R.string.worktree_created), Modifier.semantics {
                liveRegion = LiveRegionMode.Polite
            }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (current) Text(stringResource(R.string.worktree_current), style = MaterialTheme.typography.labelMedium)
            if (moving && !current && canOfferMove || !moving) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (moving) {
                        TextButton(onClick = onMove, enabled = enabled) {
                            Text(stringResource(if (retryMove) R.string.retry else R.string.session_move_here))
                        }
                    } else {
                        TextButton(onClick = onNewSession, enabled = enabled) { Text(stringResource(R.string.sessions_new)) }
                        if (!isRoot) Box {
                            IconButton(onClick = { menu = true }, enabled = enabled) {
                                Icon(Lucide.EllipsisVertical, stringResource(R.string.worktree_row_actions,
                                    entry.name?.takeIf(String::isNotBlank) ?: fallbackName))
                            }
                            AppDropdownMenu(menu, { menu = false }) {
                                if (!v2) AppDropdownMenuItem(text = { Text(stringResource(R.string.worktree_reset)) },
                                    onClick = { menu = false; onConfirmAction(WorktreeAction.RESET) }, enabled = enabled)
                                AppDropdownMenuItem(text = { Text(stringResource(R.string.delete)) },
                                    onClick = { menu = false; onConfirmAction(WorktreeAction.REMOVE) }, enabled = enabled)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorktreeCreateForm(
    form: WorktreeFormDraft,
    onEdit: (WorktreeFormDraft) -> Unit,
    v2: Boolean,
    advanced: Boolean,
    onToggleAdvanced: () -> Unit,
    enabled: Boolean,
    submitEnabled: Boolean,
    onSubmit: () -> Unit,
) {
    HardwareSubmitTextField(
        form.name, { onEdit(form.copy(name = it)) }, Modifier.fillMaxWidth().testTag("worktreeCreateName"),
        enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
        label = { Text(stringResource(R.string.worktree_name)) },
    )
    if (v2) {
        TextButton(onClick = onToggleAdvanced) {
            Text(stringResource(if (advanced) R.string.schedule_advanced_hide else R.string.schedule_advanced_show))
        }
        if (advanced) {
            HardwareSubmitTextField(form.branch, { onEdit(form.copy(branch = it)) }, Modifier.fillMaxWidth(),
                enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
                label = { Text(stringResource(R.string.worktree_branch)) })
            HardwareSubmitTextField(form.from, { onEdit(form.copy(from = it)) }, Modifier.fillMaxWidth(),
                enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
                label = { Text(stringResource(R.string.worktree_from)) })
            HardwareSubmitTextField(form.parent, { onEdit(form.copy(parent = it)) }, Modifier.fillMaxWidth(),
                enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
                label = { Text(stringResource(R.string.worktree_parent)) })
        }
    }
}

@Composable
private fun WorktreeProjectForm(
    metadata: ProjectMetadataFields,
    onEdit: (ProjectMetadataFields) -> Unit,
    editCanonical: Boolean,
    enabled: Boolean,
    submitEnabled: Boolean,
    onSubmit: () -> Unit,
) {
    if (editCanonical) {
        HardwareSubmitTextField(metadata.canonical, { onEdit(metadata.copy(canonical = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
            label = { Text(stringResource(R.string.project_canonical)) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
        Text(stringResource(R.string.project_canonical_hint), style = MaterialTheme.typography.bodySmall)
    }
    HardwareSubmitTextField(metadata.name, { onEdit(metadata.copy(name = it)) }, Modifier.fillMaxWidth(),
        enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
        label = { Text(stringResource(R.string.project_metadata_name)) })
    HardwareSubmitTextField(metadata.icon, { onEdit(metadata.copy(icon = it)) }, Modifier.fillMaxWidth(),
        enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
        label = { Text(stringResource(R.string.project_metadata_icon)) })
    HardwareSubmitTextField(metadata.color, { onEdit(metadata.copy(color = it)) }, Modifier.fillMaxWidth(),
        enabled = enabled, submitEnabled = submitEnabled, onSubmit = onSubmit,
        label = { Text(stringResource(R.string.project_metadata_color)) })
    OutlinedTextField(metadata.start, { onEdit(metadata.copy(start = it)) }, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text(stringResource(R.string.project_metadata_start)) })
    Text(stringResource(R.string.project_metadata_start_hint), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun WorktreePath(value: String) {
    if (value.isNotBlank()) Text(value, style = MaterialTheme.typography.bodySmall)
}
