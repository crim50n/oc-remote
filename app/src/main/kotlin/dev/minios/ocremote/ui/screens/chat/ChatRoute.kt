package dev.minios.ocremote.ui.screens.chat

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionBackgroundResult
import dev.minios.ocremote.domain.model.VoiceSessionLaunch
import dev.minios.ocremote.service.SessionNotificationCoordinator
import dev.minios.ocremote.ui.components.openMarkdownLink
import dev.minios.ocremote.ui.navigation.SessionTabAction
import dev.minios.ocremote.ui.navigation.SessionWebOpeningController
import dev.minios.ocremote.ui.navigation.serverViewModel
import dev.minios.ocremote.ui.navigation.sessionWebBrowserIntent
import dev.minios.ocremote.ui.screens.sessions.SessionDeleteDialog
import kotlinx.coroutines.launch

/** Navigation supplies an exact, eligible root session; the route supplies its observed read state. */
internal class ChatReadTracking(
    val session: Session,
    val isForeground: () -> Boolean,
    val currentEntryId: () -> String?,
    val isCurrentEntry: () -> Boolean,
    val markRead: suspend (Session) -> Unit,
)

/** Keep the optional effect in its own restart group, separate from the route's collectors. */
@Composable
private fun TrackChatRead(tracking: ChatReadTracking?, ready: Boolean) {
    if (tracking != null) {
        // These callbacks read navigation state; they are not composable.
        val foreground = tracking.isForeground()
        val entryId = tracking.currentEntryId()
        LaunchedEffect(foreground, entryId, ready, tracking.session.time) {
            if (!ready || !tracking.isForeground() || !tracking.isCurrentEntry()) return@LaunchedEffect
            withFrameNanos { }
            // Navigation can replace this entry before the outgoing composition is disposed.
            if (tracking.isForeground() && tracking.isCurrentEntry()) tracking.markRead(tracking.session)
        }
    }
}

private class ChatWebCallback {
    var open: ((String) -> Unit)? = null
}

/** Update only after a successful composition; a callback change must not reset the chooser. */
@Composable
private fun BindChatWebCallback(callback: ChatWebCallback, onOpen: (String) -> Unit) {
    SideEffect { callback.open = onOpen }
    DisposableEffect(callback) {
        onDispose { callback.open = null }
    }
}

/**
 * Binds the saved-server destination's ViewModel to presentation.
 *
 * The ViewModel still owns the persisted draft, outbox and terminal. This route owns the
 * platform handoffs and external actions; the screen owns selection, dialogs, scrolling
 * and terminal/chat layout. Direct UI fixtures can supply the same scoped ViewModel.
 */
@Composable
internal fun ChatRoute(
    tabsOverlayVisible: Boolean = false,
    desktopTabsVisible: Boolean = false,
    onTerminalFocusChange: (Boolean) -> Unit = {},
    requestedTabAction: SessionTabAction? = null,
    onTabActionHandled: () -> Unit = {},
    onOpenAppSettings: () -> Unit = {},
    onOpenServers: () -> Unit = {},
    onOpenAbout: () -> Unit = {},
    onAddServer: () -> Unit = {},
    openTabCount: Int = 0,
    onOpenTabs: () -> Unit = {},
    onNavigateBack: () -> Unit,
    isActiveEntry: Boolean = true,
    isCurrentEntry: () -> Boolean = { true },
    onSessionDeleted: () -> Unit = onNavigateBack,
    onNavigateToSession: (String) -> Unit = {},
    onOpenFork: (String) -> Boolean = { false },
    onNavigateToChildSession: (String) -> Unit = {},
    onOpenInWebView: (String) -> Unit = {},
    onOpenWorkspace: (String, String?) -> Unit = { _, _ -> },
    onOpenMcp: (String, Long) -> Boolean = { _, _ -> false },
    onOpenServerFile: (String, String, String?) -> Unit = { _, _, _ -> },
    onManageModels: () -> Unit = {},
    onVoiceControl: (VoiceSessionLaunch) -> Unit = {},
    voiceAssistantAvailable: Boolean = false,
    share: ChatSharedAttachmentDelivery? = null,
    readTracking: ChatReadTracking? = null,
    startInTerminalMode: Boolean = false,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: ChatViewModel = serverViewModel(ChatViewModel.Factory::create),
) {
    key(viewModel.serverId, viewModel.sessionId) {
        val conversation by viewModel.uiState.collectAsState()
        val historyLoaded by viewModel.historyLoaded.collectAsState()
        val historyError by viewModel.historyError.collectAsState()
        val draftUris by viewModel.draftAttachmentUris.collectAsState()
        val optimization = ChatImageOptimization(
            viewModel.compressImageAttachments.collectAsState().value,
            viewModel.imageAttachmentMaxLongSide.collectAsState().value,
            viewModel.imageAttachmentWebpQuality.collectAsState().value,
        )
        val snackbar = remember { SnackbarHostState() }
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val clipboard = LocalClipboardManager.current
        fun notice(message: String) { scope.launch { snackbar.showSnackbar(message) } }
        val deletion by viewModel.sessionDeletion.state.collectAsState()
        // Keep the outgoing chat stable for the existing NavHost pop animation even if
        // the scoped cache (or SSE) clears the deleted title and messages before it starts.
        var deleteOutgoingFrame by remember(viewModel) { mutableStateOf<ChatUiState?>(null) }
        val renderedConversation = if ((deletion.deleting || deletion.deleted) && !conversation.sessionLoaded) {
            deleteOutgoingFrame ?: conversation
        } else conversation
        LaunchedEffect(deletion.deleted, isActiveEntry) {
            if (deletion.deleted && isActiveEntry && isCurrentEntry()) onSessionDeleted()
        }

        val attachments = rememberChatAttachmentInput(viewModel, draftUris, conversation.messages, optimization, share, snackbar)
        val documents = rememberChatDocumentActions(viewModel, isServerConnected)
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle, viewModel) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> viewModel.setScreenActive(true)
                    Lifecycle.Event.ON_STOP -> viewModel.setScreenActive(false)
                    Lifecycle.Event.ON_RESUME -> SessionNotificationCoordinator.activate(context, viewModel.serverId, viewModel.sessionId)
                    Lifecycle.Event.ON_PAUSE -> SessionNotificationCoordinator.deactivate(viewModel.serverId, viewModel.sessionId)
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            viewModel.setScreenActive(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            onDispose {
                lifecycle.removeObserver(observer)
                viewModel.setScreenActive(false)
                SessionNotificationCoordinator.deactivate(viewModel.serverId, viewModel.sessionId)
            }
        }
        LaunchedEffect(conversation.error, historyError) {
            val error = historyError ?: conversation.error
            if (error != null && conversation.messages.isNotEmpty()) snackbar.showSnackbar(error, duration = SnackbarDuration.Short)
        }
        LaunchedEffect(conversation.sessionTitle) {
            if (conversation.sessionLoaded) viewModel.saveWorkspaceTitle(conversation.sessionTitle)
        }
        TrackChatRead(
            readTracking,
            !deletion.deleting && !deletion.deleted && isServerConnected &&
                historyLoaded && conversation.sessionLoaded && !conversation.isLoading &&
                conversation.error == null && historyError == null,
        )

        val webCallback = remember(viewModel, context, scope) { ChatWebCallback() }
        BindChatWebCallback(webCallback, onOpenInWebView)
        val web = remember(webCallback) {
            SessionWebOpeningController(
                scope = scope,
                currentTarget = viewModel::currentSessionWebOpeningTarget,
                readPreference = viewModel::readWebOpeningPreference,
                savePreference = viewModel::saveWebOpeningPreference,
                openInApp = { webCallback.open?.invoke(it.path) },
                openExternal = { context.startActivity(sessionWebBrowserIntent(it)) },
                onFailure = { notice(context.getString(R.string.web_opening_failed)) },
            )
        }
        val externalUriHandler = LocalUriHandler.current
        val currentOpenServerFile by rememberUpdatedState(onOpenServerFile)
        val markdownLinks = remember(externalUriHandler, viewModel, scope, context) {
            object : UriHandler {
                override fun openUri(uri: String) {
                    openMarkdownLink(
                        uri,
                        openWorkspace = { file ->
                            scope.launch {
                                val location = viewModel.resolvedSessionContext()
                                if (location != null) currentOpenServerFile(location.first, file, location.second)
                                else notice(context.getString(R.string.workspace_context_unavailable))
                            }
                        },
                        openExternal = externalUriHandler::openUri,
                    )
                }
            }
        }
        val currentOpenFork by rememberUpdatedState(onOpenFork)
        val currentOpenSession by rememberUpdatedState(onNavigateToSession)
        val currentOpenWorkspace by rememberUpdatedState(onOpenWorkspace)
        val fork by viewModel.forks.state.collectAsState()
        LaunchedEffect(viewModel, fork.autoOpenPending) {
            if (fork.autoOpenPending) viewModel.forks.openCreated(currentOpenFork)
        }
        val additionalApiFeatures by viewModel.additionalApiFeatures.collectAsState()
        val preferences = collectChatPreferences(viewModel, optimization.enabled)
        val state = ChatPresentationState(
            conversation = renderedConversation,
            historyLoaded = historyLoaded,
            historyError = historyError,
            sessionId = viewModel.sessionId,
            workspaceKey = viewModel.workspaceKey,
            serverName = viewModel.serverName,
            // A pushed chat keeps this ViewModel on the back stack, but not its composition.
            restoredView = remember(viewModel) { viewModel.restoredView },
            supportsV2 = viewModel.supportsV2Features,
            supportsPersistentTerminals = viewModel.supportsPersistentTerminals,
            additionalApiFeatures = additionalApiFeatures,
            showAdditionalMenuActions = additionalApiFeatures && viewModel.hasKnownProtocol,
            preferences = preferences,
            composer = ChatComposerState(
                savedText = viewModel.draftText.collectAsState().value,
                quotes = viewModel.draftQuotes.collectAsState().value,
                fileSearchResults = viewModel.fileSearchResults.collectAsState().value,
                confirmedFilePaths = viewModel.confirmedFilePaths.collectAsState().value,
                uncertainPrompts = viewModel.uncertainPrompts.collectAsState().value,
            ),
            inboxActions = viewModel.inboxActions.collectAsState().value,
            terminal = collectChatTerminalState(viewModel),
            dialogs = ChatDialogState(
                backgroundCommands = viewModel.backgroundCommands.state.collectAsState().value,
                menu = viewModel.sessionMenu.state.collectAsState().value,
                copy = viewModel.sessionCopy.collectAsState().value,
                schedule = viewModel.schedules.state.collectAsState().value,
                artifact = viewModel.artifacts.state.collectAsState().value,
                details = viewModel.sessionDetails.state.collectAsState().value,
                sideQuestion = viewModel.sideQuestions.state.collectAsState().value,
                sideQuestionTarget = viewModel.sideQuestions.target.collectAsState().value,
                fork = fork,
                extensions = viewModel.extensions.state.collectAsState().value,
                webOpening = web.state.collectAsState().value,
                sessionDeletionActive = deletion.confirmation != null || deletion.deleted,
            ),
        )
        fun createSession() {
            viewModel.createNewSession { session ->
                if (session != null) currentOpenSession(session.id)
                else notice(context.getString(R.string.chat_session_create_failed))
            }
        }
        fun copyText(text: String) {
            if (text.isNotBlank()) {
                clipboard.setText(AnnotatedString(text))
                notice(context.getString(R.string.chat_copied_clipboard))
            }
        }
        fun performSessionAction(action: SessionMenuAction) {
            when (action) {
                SessionMenuAction.COPY_ID -> {
                    val result = copySessionValue(action, viewModel.currentSessionCopyState()) {
                        clipboard.setText(AnnotatedString(it))
                    }
                    notice(context.getString(when (result) {
                        SessionCopyResult.COPIED -> R.string.chat_copied_clipboard
                        SessionCopyResult.FAILED, SessionCopyResult.UNAVAILABLE -> R.string.session_copy_failed
                    }))
                }
                SessionMenuAction.CAPABILITIES -> viewModel.sessionMenu.contextChanged()
                SessionMenuAction.SCHEDULES -> viewModel.openSchedules()
                SessionMenuAction.ARTIFACTS -> viewModel.openArtifacts()
                SessionMenuAction.SESSION_DETAILS -> viewModel.openSessionDetails()
                SessionMenuAction.BACKGROUND_WORK -> Unit // ChatScreen owns the canonical presentation.
                SessionMenuAction.GENERATE_CONTEXT -> viewModel.openContextGeneration()
                SessionMenuAction.BACKGROUND -> viewModel.backgroundSession { result ->
                    notice(context.getString(when (result) {
                        SessionBackgroundResult.REQUESTED -> R.string.session_background_requested
                        SessionBackgroundResult.NO_ACTIVE_TASK -> R.string.session_background_none
                        SessionBackgroundResult.UNSUPPORTED -> R.string.session_background_unsupported
                        null -> R.string.session_background_failed
                    }))
                }
                SessionMenuAction.EXTENSIONS -> viewModel.openExtensions()
                SessionMenuAction.MCP -> if (isCurrentEntry()) {
                    viewModel.sessionMenu.contextChanged()
                    val target = viewModel.sessionMenu.state.value.target
                    // The observed session directory is authoritative unless a separate workspace must be routed.
                    if (target == null || !target.connected || !target.workspaceId.isNullOrBlank() ||
                        !onOpenMcp(target.directory, target.locationRevision)
                    ) {
                        notice(context.getString(R.string.workspace_context_unavailable))
                    }
                }
                SessionMenuAction.COMPRESS_IMAGES -> viewModel.setCompressImageAttachments(!optimization.enabled)
                SessionMenuAction.FILES -> {
                    scope.launch {
                        val location = viewModel.resolvedSessionContext()
                        if (location != null) currentOpenWorkspace(location.first, location.second)
                        else notice(context.getString(R.string.workspace_context_unavailable))
                    }
                }
                SessionMenuAction.WEB -> if (viewModel.currentSessionWebOpeningTarget() != null) web.request()
                    else notice(context.getString(R.string.session_link_unavailable))
                SessionMenuAction.RELOAD -> viewModel.reloadSession()
                SessionMenuAction.DELETE -> if (isCurrentEntry() && !viewModel.sessionDeletion.request()) {
                    notice(context.getString(R.string.worktree_action_failed, context.getString(R.string.session_delete)))
                }
                SessionMenuAction.NEW -> createSession()
                SessionMenuAction.FORK -> viewModel.openForkPicker()
                SessionMenuAction.COMPACT -> viewModel.compactSession {
                    notice(context.getString(if (it) R.string.chat_session_compacted else R.string.chat_session_compact_failed))
                }
                SessionMenuAction.REVIEW -> viewModel.executeCommand("review") {
                    notice(context.getString(if (it) R.string.chat_command_executed else R.string.chat_command_failed, "review"))
                }
                SessionMenuAction.EXPORT -> documents.exportSession(conversation.sessionTitle)
                SessionMenuAction.FULL_WIDTH -> viewModel.setDesktopFullWidthChat(!preferences.desktopFullWidth)
                SessionMenuAction.SETTINGS -> onOpenAppSettings()
                SessionMenuAction.SERVERS -> onOpenServers()
                SessionMenuAction.ABOUT -> onOpenAbout()
                SessionMenuAction.ADD_SERVER -> onAddServer()
                // Presentation-only actions are applied by the renderer.
                SessionMenuAction.TERMINAL, SessionMenuAction.GUI_PROTOTYPE, SessionMenuAction.RENAME -> Unit
            }
        }
        val sessionActions = ChatSessionActions(
            perform = ::performSessionAction,
            canOpen = { action ->
                when {
                    action.isAdditionalApiAction() &&
                        (!viewModel.additionalApiFeatures.value || !viewModel.hasKnownProtocol) -> false
                    action == SessionMenuAction.SCHEDULES -> viewModel.sessionMenu.canOpen(ApiFeature.SCHEDULES)
                    action == SessionMenuAction.ARTIFACTS -> viewModel.sessionMenu.canOpen(ApiFeature.ARTIFACTS)
                    action == SessionMenuAction.DELETE -> isCurrentEntry() && !deletion.deleting && !deletion.deleted
                    else -> true
                }
            },
            canLaunchVoice = voiceAssistantAvailable && state.dialogs.menu.target?.isVoiceReasoning != true,
            launchVoice = {
                viewModel.sessionMenu.contextChanged()
                viewModel.sessionMenu.state.value.target.voiceSessionLaunch(viewModel.serverId, viewModel.sessionId)?.let(onVoiceControl)
            },
            openFork = { viewModel.forks.openCreated(currentOpenFork) },
            openSavedFork = { viewModel.forks.openSaved(it, currentOpenFork) },
            manageModels = onManageModels,
            rename = viewModel::renameSession,
        )

        var renderedReply by remember(viewModel) { mutableStateOf<RenderedAssistantReply?>(null) }
        val terminal by viewModel.replyTerminalEvidence.collectAsState(initial = null)
        val replyConnected by viewModel.replyConnection.collectAsState(initial = false)
        val canReadReplies = isServerConnected && replyConnected && isActiveEntry && !deletion.deleting && !deletion.deleted &&
            historyLoaded && conversation.sessionLoaded && !conversation.isLoading &&
            conversation.error == null && historyError == null
        val currentReadEntry by rememberUpdatedState(isCurrentEntry)
        LaunchedEffect(lifecycle, viewModel, canReadReplies, renderedReply, terminal) {
            val reply = renderedReply ?: return@LaunchedEffect
            if (!canReadReplies) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                withFrameNanos { }
                if (currentReadEntry()) viewModel.markRenderedReplyRead(reply, terminal)
            }
        }
        ChatScreen(
            state = state,
            attachments = attachments,
            documents = documents,
            snackbarHostState = snackbar,
            markdownLinks = markdownLinks,
            composer = ChatComposerActions(
                revertedDrafts = viewModel.revertedDraftEvent,
                currentDraftText = { viewModel.draftText.value },
                updateDraftText = viewModel::updateDraftText,
                addDraftQuote = { if (isActiveEntry && isCurrentEntry()) viewModel.addDraftQuote(it) },
                removeDraftQuote = viewModel::removeDraftQuote,
                commentOnDraftQuote = viewModel::commentOnDraftQuote,
                clearDraft = viewModel::clearDraft,
                confirmPath = viewModel::confirmFilePath,
                clearConfirmedPaths = viewModel::clearConfirmedPaths,
                searchFiles = viewModel::searchFilesForMention,
                clearFileSearch = viewModel::clearFileSearch,
                getSessionDirectory = viewModel::getSessionDirectory,
                send = viewModel::sendComposerMessage,
                stop = viewModel::abortSession,
                runShell = viewModel::runShellCommand,
                executeCommand = { command, result -> viewModel.executeCommand(command, onResult = result) },
                selectAgent = viewModel::selectAgent,
                selectModel = viewModel::selectModel,
                selectVariant = viewModel::selectVariant,
                copyPending = viewModel::copyPendingToDraft,
                dismissPending = viewModel::dismissPendingCopy,
            ),
            history = ChatHistoryActions(
                reload = viewModel::reloadSession,
                retry = viewModel::retryLoading,
                loadOlder = viewModel::loadOlderMessages,
                saveView = viewModel::saveView,
                revert = viewModel::revertMessage,
                undo = viewModel::undoMessage,
                redo = viewModel::redoMessage,
                updateInbox = viewModel::updateInboxItem,
                replyToPermission = viewModel::replyToPermission,
                replyToQuestion = viewModel::replyToQuestion,
                rejectQuestion = viewModel::rejectQuestion,
                copyText = ::copyText,
            ),
            session = sessionActions,
            terminal = ChatTerminalActions(
                viewModel.terminal, viewModel.persistentTerminals, viewModel::shouldShowTerminalPanelHint,
                viewModel::openTerminalSession, viewModel::closeTerminalSession, viewModel::createTerminalTab,
                viewModel::recoverTerminalTab, viewModel::sendTerminalInput, viewModel::sendTerminalTabInput,
            ),
            dialogs = ChatDialogActions(
                viewModel.backgroundCommands, viewModel.sessionMenu, viewModel.schedules, viewModel.artifacts,
                viewModel.sessionDetails, viewModel.sideQuestions, viewModel.forks, viewModel.guiPlugins,
                viewModel.extensions, web::choose, web::dismiss, viewModel::refreshBackgroundWork,
            ),
            tabsOverlayVisible = tabsOverlayVisible,
            desktopTabsVisible = desktopTabsVisible,
            onTerminalFocusChange = onTerminalFocusChange,
            requestedTabAction = requestedTabAction,
            onTabActionHandled = onTabActionHandled,
            openTabCount = openTabCount,
            onOpenTabs = onOpenTabs,
            onNavigateBack = onNavigateBack,
            onNavigateToChildSession = onNavigateToChildSession,
            startInTerminalMode = startInTerminalMode,
            isServerConnected = isServerConnected,
            isServerConnecting = isServerConnecting,
            onConnectServer = onConnectServer,
            onAssistantReplyRendered = { renderedReply = it },
        )
        if (isActiveEntry) deletion.confirmation?.let { confirmation ->
            SessionDeleteDialog(
                title = confirmation.target.session.title,
                enabled = isServerConnected,
                deleting = deletion.deleting,
                failed = deletion.failed,
                onDismiss = {
                    viewModel.sessionDeletion.dismiss(confirmation)
                    if (!viewModel.sessionDeletion.state.value.deleting) deleteOutgoingFrame = null
                },
                onConfirm = {
                    if (!viewModel.sessionDeletion.state.value.deleting && conversation.sessionLoaded) {
                        deleteOutgoingFrame = conversation
                    }
                    viewModel.sessionDeletion.confirm(confirmation, isCurrentEntry)
                },
            )
        }
    }
}
