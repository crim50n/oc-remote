package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/** Captured when the user starts a create, before its server call. */
internal data class SessionCreationRequest(val ownerEntryId: String, val generation: Long, val shareDeliveryId: String?)

internal data class SessionCreationResult(val sessionId: String, val request: SessionCreationRequest?)

/** Only the currently shown presentation may consume an owner's retained navigation result. */
@Composable
internal fun ObserveCreatedSession(viewModel: SessionListViewModel, onCreated: (SessionCreationResult) -> Boolean) {
    val handle by rememberUpdatedState(onCreated)
    LaunchedEffect(viewModel) {
        viewModel.createdSessions.map { it.firstOrNull() }.filterNotNull().collect { result ->
            if (handle(result)) viewModel.acknowledgeSessionNavigation(result)
        }
    }
}

@Composable
internal fun SessionListWorktrees(
    viewModel: SessionListViewModel,
    state: WorktreeUiState,
    connected: Boolean,
    connecting: Boolean,
    asPage: Boolean,
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
    active: Boolean = true,
    creationRequest: () -> SessionCreationRequest? = { null },
) {
    val additionalFeatures by viewModel.additionalApiFeatures.collectAsState()
    val creation by viewModel.worktreeSessionCreation.collectAsState()
    val worktrees = viewModel.worktrees
    WorktreeDialog(
        state = state,
        connected = connected,
        onDismiss = onDismiss,
        onProject = worktrees::select,
        onRefresh = { worktrees.refresh(discover = state.v2) },
        onCreate = worktrees::create,
        onRemove = worktrees::remove,
        onReset = worktrees::reset,
        onNewSession = { viewModel.createWorktreeSession(it, creationRequest()) },
        onMove = worktrees::move,
        onUpdateProject = { name, icon, color, start -> worktrees.updateProject(name, icon, color, start) },
        onInitializeGit = worktrees::initializeGit,
        onIncludeArchived = worktrees::includeArchived,
        onUpdateCanonicalProject = worktrees::updateProject,
        onInitializeVcs = worktrees::initializeVcs,
        additionalFeatures = additionalFeatures,
        onBeginProjectEdit = worktrees::beginProjectEdit,
        onRetryRead = worktrees::retryRead,
        connecting = connecting,
        onConnect = onConnect,
        asPage = asPage,
        editorState = viewModel.worktreeEditor,
        creatingSession = creation.inProgress && state.movingSession == null,
        sessionCreationFailed = creation.failed && creation.openRevision == state.openRevision && state.movingSession == null,
        active = active,
    )
}
