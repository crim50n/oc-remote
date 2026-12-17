package dev.minios.ocremote.ui.screens.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.repository.ChatViewSnapshot
import dev.minios.ocremote.data.repository.DraftQuote
import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.domain.model.WebOpeningPreference
import dev.minios.ocremote.ui.components.AppHapticConfig
import dev.minios.ocremote.ui.navigation.SessionWebOpeningState
import dev.minios.ocremote.ui.screens.guiplugin.GuiPluginController
import dev.minios.ocremote.ui.screens.server.GenerationUiState
import dev.minios.ocremote.ui.screens.server.ServerExtensionsController
import dev.minios.ocremote.ui.screens.server.ServerExtensionsUiState
import dev.minios.ocremote.ui.screens.sessions.ArtifactManager
import dev.minios.ocremote.ui.screens.sessions.ArtifactUiState
import dev.minios.ocremote.ui.screens.sessions.ScheduleManager
import dev.minios.ocremote.ui.screens.sessions.ScheduleUiState
import dev.minios.ocremote.ui.screens.sessions.SessionDetailsManager
import dev.minios.ocremote.ui.screens.sessions.SessionDetailsUiState
import dev.minios.ocremote.ui.screens.terminal.PersistentTerminalManager
import dev.minios.ocremote.ui.screens.terminal.PersistentTerminalUiState
import kotlinx.coroutines.flow.Flow

internal data class ChatPresentationState(
    val conversation: ChatUiState,
    val historyLoaded: Boolean,
    val historyError: String? = null,
    val sessionId: String,
    val workspaceKey: String,
    val serverName: String,
    val restoredView: ChatViewSnapshot?,
    val supportsV2: Boolean,
    val supportsPersistentTerminals: Boolean,
    val additionalApiFeatures: Boolean,
    val showAdditionalMenuActions: Boolean,
    val preferences: ChatPreferences,
    val composer: ChatComposerState,
    val inboxActions: Set<String>,
    val terminal: ChatTerminalState,
    val dialogs: ChatDialogState,
)

internal data class ChatPreferences(
    val chatFontSize: String,
    val codeWordWrap: Boolean,
    val confirmBeforeSend: Boolean,
    val dictationToggleMode: Boolean,
    val compactMessages: Boolean,
    val collapseTools: Boolean,
    val hideToolDetails: Boolean,
    val expandReasoning: Boolean,
    val showTurnDividers: Boolean,
    val haptics: AppHapticConfig,
    val keepScreenOn: Boolean,
    val compressImages: Boolean,
    val desktopFullWidth: Boolean,
    val readingAutoHide: Boolean,
    val readingHideStatus: Boolean,
    val readingHideNavigation: Boolean,
)

@Composable
internal fun collectChatPreferences(viewModel: ChatViewModel, compressImages: Boolean): ChatPreferences = ChatPreferences(
    chatFontSize = viewModel.chatFontSize.collectAsState().value,
    codeWordWrap = viewModel.codeWordWrap.collectAsState().value,
    confirmBeforeSend = viewModel.confirmBeforeSend.collectAsState().value,
    dictationToggleMode = viewModel.dictationToggleMode.collectAsState().value,
    compactMessages = viewModel.compactMessages.collectAsState().value,
    collapseTools = viewModel.collapseTools.collectAsState().value,
    hideToolDetails = viewModel.hideToolDetails.collectAsState().value,
    expandReasoning = viewModel.expandReasoning.collectAsState().value,
    showTurnDividers = viewModel.showTurnDividers.collectAsState().value,
    haptics = AppHapticConfig(
        enabled = viewModel.hapticFeedback.collectAsState().value,
        durationMillis = viewModel.hapticDurationMillis.collectAsState().value,
        amplitude = viewModel.hapticAmplitude.collectAsState().value,
    ),
    keepScreenOn = viewModel.keepScreenOn.collectAsState().value,
    compressImages = compressImages,
    desktopFullWidth = viewModel.desktopFullWidthChat.collectAsState().value,
    readingAutoHide = viewModel.readingAutoHide.collectAsState().value,
    readingHideStatus = viewModel.readingHideStatus.collectAsState().value,
    readingHideNavigation = viewModel.readingHideNavigation.collectAsState().value,
)

internal data class ChatComposerState(
    val savedText: String,
    val quotes: List<DraftQuote>,
    val fileSearchResults: List<String>,
    val confirmedFilePaths: Set<String>,
    val uncertainPrompts: List<PendingPromptRecord>,
)

internal class ChatComposerActions(
    val revertedDrafts: Flow<RevertedDraftPayload>,
    val currentDraftText: () -> String,
    val updateDraftText: (String) -> Unit,
    val addDraftQuote: (String) -> Unit,
    val removeDraftQuote: (String) -> Unit,
    val commentOnDraftQuote: (String, String?) -> Unit,
    val clearDraft: () -> Unit,
    val confirmPath: (String) -> Unit,
    val clearConfirmedPaths: () -> Unit,
    val searchFiles: (String) -> Unit,
    val clearFileSearch: () -> Unit,
    val getSessionDirectory: () -> String?,
    val send: (String, List<PromptPart>, List<PromptPart>) -> ChatComposerSendResult,
    val stop: () -> Unit,
    val runShell: (String, (Boolean) -> Unit) -> Unit,
    val executeCommand: (String, (Boolean) -> Unit) -> Unit,
    val selectAgent: (String) -> Unit,
    val selectModel: (String, String) -> Unit,
    val selectVariant: (String, String, String?) -> Unit,
    val copyPending: (String) -> Unit,
    val dismissPending: (String) -> Unit,
)

internal enum class ChatComposerSendResult { REJECTED, SCHEDULED, WAITING_FOR_QUOTE_ACCEPTANCE }

internal class ChatHistoryActions(
    val reload: () -> Unit,
    val retry: () -> Unit,
    val loadOlder: () -> Unit,
    val saveView: (ChatViewSnapshot) -> Unit,
    val revert: (String, (Boolean) -> Unit) -> Unit,
    val undo: ((Boolean) -> Unit) -> Unit,
    val redo: ((Boolean) -> Unit) -> Unit,
    val updateInbox: (String, PendingInboxDelivery, Boolean, (Boolean) -> Unit) -> Unit,
    val replyToPermission: (String, String, String, (Boolean) -> Unit) -> Unit,
    val replyToQuestion: (String, String, List<List<String>>, (Boolean) -> Unit) -> Unit,
    val rejectQuestion: (String, String, (Boolean) -> Unit) -> Unit,
    val copyText: (String) -> Unit,
)

internal class ChatSessionActions(
    val perform: (SessionMenuAction) -> Unit,
    val canOpen: (SessionMenuAction) -> Boolean,
    val canLaunchVoice: Boolean,
    val launchVoice: () -> Unit,
    val openFork: () -> Unit,
    val openSavedFork: (String) -> Unit,
    val manageModels: () -> Unit,
    val rename: (String, (Boolean) -> Unit) -> Unit,
)

internal data class ChatTerminalState(
    val version: Long,
    val connected: Boolean,
    val tabs: List<TerminalTabUi>,
    val activeId: String?,
    val fontSizeSp: Float,
    val isPersistent: Boolean,
    val persistent: PersistentTerminalUiState,
    val openPhase: TerminalOpenPhase,
    val error: Boolean,
    val contextRevision: Long,
    val scopeReady: Boolean?,
)

@Composable
internal fun collectChatTerminalState(viewModel: ChatViewModel): ChatTerminalState = ChatTerminalState(
    version = viewModel.terminalVersion.collectAsState().value,
    connected = viewModel.terminalConnected.collectAsState().value,
    tabs = viewModel.terminalTabs.collectAsState().value,
    activeId = viewModel.activeTerminalTabId.collectAsState().value,
    fontSizeSp = viewModel.terminalFontSizeSp.collectAsState().value,
    isPersistent = viewModel.terminal.isPersistent.collectAsState().value,
    persistent = viewModel.persistentTerminals.state.collectAsState().value,
    openPhase = viewModel.terminal.openPhase.collectAsState().value,
    error = viewModel.terminal.error.collectAsState().value,
    contextRevision = viewModel.terminal.contextRevision.collectAsState().value,
    scopeReady = viewModel.terminalScopeReady.collectAsState().value,
)

/** Context-checked commands remain on the existing terminal owner. */
internal class ChatTerminalActions(
    val controller: UnifiedTerminalController,
    val persistent: PersistentTerminalManager,
    val shouldShowHint: suspend () -> Boolean,
    val open: ((Boolean) -> Unit) -> Unit,
    val close: () -> Unit,
    val create: (TerminalKind?, (Boolean) -> Unit) -> Unit,
    val recover: (String, (Boolean) -> Unit) -> Unit,
    val send: (String) -> Unit,
    val sendTo: (String, String) -> Unit,
)

internal data class ChatDialogState(
    val backgroundCommands: BackgroundCommandsState,
    val menu: SessionMenuCapabilities,
    val copy: SessionCopyState,
    val schedule: ScheduleUiState,
    val artifact: ArtifactUiState,
    val details: SessionDetailsUiState,
    val sideQuestion: GenerationUiState,
    val sideQuestionTarget: SideQuestionTarget?,
    val fork: ForkUiState,
    val extensions: ServerExtensionsUiState,
    val webOpening: SessionWebOpeningState,
    val sessionDeletionActive: Boolean = false,
)

/** Existing feature dialogs keep their own controllers; ChatScreen does not observe those flows. */
internal class ChatDialogActions(
    val backgroundCommands: BackgroundCommandsController,
    val menu: SessionMenuState,
    val schedules: ScheduleManager,
    val artifacts: ArtifactManager,
    val sessionDetails: SessionDetailsManager,
    val sideQuestions: SideQuestionController,
    val forks: ForkController,
    val guiPlugins: GuiPluginController,
    val extensions: ServerExtensionsController,
    val chooseWeb: (WebOpeningPreference, Boolean) -> Unit,
    val dismissWeb: () -> Unit,
    val refreshBackgroundWork: () -> Unit,
)
