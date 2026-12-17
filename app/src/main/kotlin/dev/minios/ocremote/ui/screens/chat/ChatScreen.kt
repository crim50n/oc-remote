package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.readableContentWidth
import dev.minios.ocremote.ui.components.chatPanelBackground

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.forwardIcon
import dev.minios.ocremote.ui.components.mirrorForRtl
import dev.minios.ocremote.ui.screens.server.hideInAppScreenshots
import dev.minios.ocremote.ui.components.undoIcon

import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.progressSemantics

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale

import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.ui.theme.CodeTypography
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job

import android.content.res.Configuration
import android.media.AudioManager
import android.util.Base64
import dev.minios.ocremote.logging.AppLogger as Log
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import dev.minios.ocremote.data.repository.ChatViewSnapshot
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import dev.minios.ocremote.BuildConfig
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppHaptics
import dev.minios.ocremote.ui.components.AppHapticConfig
import dev.minios.ocremote.ui.components.AppLoadingEdge
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appPopupBorder
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.appPopupContainerColor
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.rememberActivityPhase
import dev.minios.ocremote.ui.components.rememberVisibleWindowSize
import dev.minios.ocremote.ui.screens.sessions.SessionRenameDialog


/**
 * Chat Screen - conversation view with native markdown rendering.
 * Shows messages with streaming text rendered via mikepenz markdown renderer.
 */

// ============ Chat Settings via CompositionLocal ============

/** Chat font size setting: "small", "medium", "large". */
val LocalChatFontSize = compositionLocalOf { "medium" }

/** Whether code blocks use word wrap instead of horizontal scroll. */
val LocalCodeWordWrap = compositionLocalOf { false }

/** Whether compact message spacing is enabled. */
val LocalCompactMessages = compositionLocalOf { false }

/** Whether tool cards are collapsed by default. */
val LocalCollapseTools = compositionLocalOf { false }

/** When enabled, tool cards render only lightweight headers without expandable output. */
val LocalHideToolDetails = compositionLocalOf { false }

val LocalExpandReasoning = compositionLocalOf { false }

val LocalShowTurnDividers = compositionLocalOf { true }

/** Whether haptic feedback is enabled. */
val LocalHapticFeedbackEnabled = compositionLocalOf { AppHapticConfig() }

/** Image save request callback available to image preview composables. */
val LocalImageSaveRequest = compositionLocalOf<(ByteArray, String, String?) -> Unit> { { _, _, _ -> } }
private val LocalMediaImageLoader = compositionLocalOf<suspend (String) -> String?> { { null } }
internal val LocalMediaSaveRequest = compositionLocalOf<(Part.File) -> Unit> { { } }
private val LocalMediaConnected = compositionLocalOf { false }

/**
 * Perform a light haptic tick if haptic feedback is enabled.
 * Call from composable context or from a click lambda that has access to a View.
 */
internal fun performHaptic(view: android.view.View, config: AppHapticConfig) {
    AppHaptics.perform(view, config)
}

/** Format a token count to a human-readable string (e.g., 1.2k, 45.3k, 1.2M). */
internal fun formatTokenCount(count: Int): String {
    return when {
        count >= 1_000_000 -> String.format("%.1fM", count / 1_000_000.0)
        count >= 1_000 -> String.format("%.1fk", count / 1_000.0)
        else -> count.toString()
    }
}

/**
 * Splits raw input text into a list of [PromptPart] objects.
 * Text around confirmed @file mentions becomes type="text" parts,
 * and each @file mention becomes a type="file" part with a file:// URL.
 */
private fun buildPromptParts(
    text: String,
    confirmedPaths: Set<String>,
    sessionDirectory: String?
): List<PromptPart> {
    if (confirmedPaths.isEmpty()) {
        val trimmed = text.trim()
        return if (trimmed.isEmpty()) emptyList()
        else listOf(PromptPart(type = "text", text = trimmed))
    }

    // Find all confirmed @path mentions with their positions
    data class Mention(val start: Int, val end: Int, val path: String)
    val mentions = mutableListOf<Mention>()

    for (path in confirmedPaths) {
        val needle = "@$path"
        var searchFrom = 0
        while (true) {
            val idx = text.indexOf(needle, searchFrom)
            if (idx == -1) break
            val endIdx = idx + needle.length
            // Boundary check: next char must be whitespace, end-of-string, or @
            if (endIdx < text.length) {
                val next = text[endIdx]
                if (!next.isWhitespace() && next != '@') {
                    searchFrom = endIdx
                    continue
                }
            }
            mentions.add(Mention(idx, endIdx, path))
            searchFrom = endIdx
        }
    }

    if (mentions.isEmpty()) {
        val trimmed = text.trim()
        return if (trimmed.isEmpty()) emptyList()
        else listOf(PromptPart(type = "text", text = trimmed))
    }

    // Sort by position
    mentions.sortBy { it.start }

    val parts = mutableListOf<PromptPart>()
    var cursor = 0

    for (mention in mentions) {
        // Add text before this mention
        if (mention.start > cursor) {
            val segment = text.substring(cursor, mention.start).trim()
            if (segment.isNotEmpty()) {
                parts.add(PromptPart(type = "text", text = segment))
            }
        }
        // Add file part
        val isDir = mention.path.endsWith("/")
        val absPath = if (sessionDirectory != null) "$sessionDirectory/${mention.path}" else mention.path
        val displayName = mention.path.trimEnd('/').substringAfterLast('/')
        parts.add(
            PromptPart(
                type = "file",
                path = mention.path,
                mime = if (isDir) "application/x-directory" else "text/plain",
                url = "file:///$absPath",
                filename = displayName
            )
        )
        cursor = mention.end
    }

    // Trailing text
    if (cursor < text.length) {
        val segment = text.substring(cursor).trim()
        if (segment.isNotEmpty()) {
            parts.add(PromptPart(type = "text", text = segment))
        }
    }

    return parts
}

internal fun resolveCachedMessageImage(url: String, appCacheDirectory: java.io.File): java.io.File? {
    if (!url.startsWith("file:", ignoreCase = true)) return null
    return try {
        val imageCacheDirectory = java.io.File(appCacheDirectory, "message-images").canonicalFile
        java.io.File(java.net.URI(url)).canonicalFile.takeIf {
            it.parentFile == imageCacheDirectory && it.isFile
        }
    } catch (_: Exception) {
        null
    }
}

private fun decodePartFileBytes(file: Part.File, appCacheDirectory: java.io.File): ByteArray? {
    val url = file.url ?: return null
    if (url.startsWith("file:", ignoreCase = true)) {
        return try {
            resolveCachedMessageImage(url, appCacheDirectory)?.readBytes()
        } catch (_: Exception) {
            null
        }
    }
    val encoded = if (url.contains(',')) url.substringAfter(',') else url
    if (encoded.isBlank()) return null
    return try {
        Base64.decode(encoded, Base64.DEFAULT)
    } catch (_: Exception) {
        null
    }
}

private fun partFileImageModel(file: Part.File, appCacheDirectory: java.io.File): Any? {
    val url = file.url ?: return null
    if (url.startsWith("media:")) return null
    if (url.startsWith("file:", ignoreCase = true)) {
        return resolveCachedMessageImage(url, appCacheDirectory)
    }
    return decodePartFileBytes(file, appCacheDirectory)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ChatScreen(
    state: ChatPresentationState,
    attachments: ChatAttachmentInput,
    documents: ChatDocumentActions,
    snackbarHostState: SnackbarHostState,
    markdownLinks: androidx.compose.ui.platform.UriHandler,
    composer: ChatComposerActions,
    history: ChatHistoryActions,
    session: ChatSessionActions,
    terminal: ChatTerminalActions,
    dialogs: ChatDialogActions,
    tabsOverlayVisible: Boolean,
    desktopTabsVisible: Boolean,
    onTerminalFocusChange: (Boolean) -> Unit,
    requestedTabAction: dev.minios.ocremote.ui.navigation.SessionTabAction?,
    onTabActionHandled: () -> Unit,
    openTabCount: Int,
    onOpenTabs: () -> Unit,
    onNavigateBack: () -> Unit,
    onNavigateToChildSession: (String) -> Unit,
    startInTerminalMode: Boolean,
    isServerConnected: Boolean,
    isServerConnecting: Boolean,
    onConnectServer: () -> Unit,
    onAssistantReplyRendered: (RenderedAssistantReply?) -> Unit,
) {
    val chatHistoryHandoff = rememberChatHistoryHandoff(state.workspaceKey)
    val uiState = state.conversation
    val timeline = chatHistoryHandoff.frozen?.conversation ?: uiState
    val backgroundCommands = state.dialogs.backgroundCommands
    val menuCapabilities = state.dialogs.menu
    val backgroundWork = remember(state.workspaceKey, menuCapabilities.target?.configurationRevision,
        menuCapabilities.target?.locationRevision) { BackgroundWorkPanelState() }
    val navigateChildSession = rememberChildSessionNavigation(
        backgroundWork, uiState.activeBackgroundSubagents, onNavigateToChildSession,
    )
    val additionalApiFeatures = state.additionalApiFeatures
    val historyLoaded = state.historyLoaded
    val chatTurns = remember(timeline.messages) { groupChatTurns(timeline.messages) }
    val hasHistoryError = state.historyError != null || uiState.error != null
    val coldHistory = state.sessionId.isNotBlank() && uiState.messages.isEmpty() && !historyLoaded
    val loadingHistory = isServerConnected && uiState.isLoading && state.historyError == null
    val connecting = !isServerConnected && isServerConnecting
    val showHistorySkeleton = coldHistory && (connecting || loadingHistory)
    val showTitleSkeleton = !uiState.sessionLoaded && (connecting || loadingHistory)
    val refreshingHistory = loadingHistory && (uiState.messages.isNotEmpty() || historyLoaded)
    var inputText by remember(state.workspaceKey) {
        mutableStateOf(TextFieldValue(state.composer.savedText, TextRange(state.composer.savedText.length)))
    }
    var composerDraftRevision by remember { mutableIntStateOf(0) }
    // Listen for revert events that should restore text to the input field
    LaunchedEffect(composer.revertedDrafts) {
        composer.revertedDrafts.collect {
            // A share may have appended to the draft since a recovery event was queued.
            val text = composer.currentDraftText()
            composerDraftRevision++
            inputText = TextFieldValue(text, TextRange(text.length))
        }
    }
    val sharedDraft = attachments.sharedDraft
    // Partial acknowledgements update the pending content without restarting this delivery.
    LaunchedEffect(state.workspaceKey, sharedDraft?.id) {
        sharedDraft?.importIntoDraft?.invoke { text ->
            composerDraftRevision++
            inputText = TextFieldValue(text, TextRange(text.length))
        }
    }
    val listState = rememberLazyListState()
    var showModelPicker by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showGuiPrototype by remember(state.workspaceKey) { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showSessionCapabilities by remember(state.workspaceKey) { mutableStateOf(false) }
    var showAttachmentOptions by remember { mutableStateOf(false) }
    var showSubagentContextDetails by remember { mutableStateOf(false) }
    var isTerminalMode by rememberSaveable { mutableStateOf(startInTerminalMode || state.restoredView?.terminal == true) }
    val emptyHistoryResolved = historyLoaded && !uiState.isLoading && uiState.messages.isEmpty()
    val historyAvailable = !isTerminalMode && !hasHistoryError && (connecting || isServerConnected)
    val showEmptyHistoryExit = PrepareChatHistoryHandoff(
        handoff = chatHistoryHandoff,
        showGeneric = historyAvailable && showHistorySkeleton,
        hasMessages = uiState.messages.isNotEmpty(),
        abandon = !historyAvailable || (!isServerConnected && emptyHistoryResolved),
        resolvedEmpty = emptyHistoryResolved,
    )
    val showColdHistory = historyAvailable && !emptyHistoryResolved && !chatHistoryHandoff.exitingEmpty
    val haveDrawnSkeleton = chatHistoryHandoff.sourceGeometry != null
    val historyReveal = chatHistoryHandoff.takeIf {
        showColdHistory && isServerConnected && it.armed && haveDrawnSkeleton && uiState.messages.isNotEmpty()
    }
    val showHistoryOverlay = showColdHistory && (showHistorySkeleton || (chatHistoryHandoff.armed && haveDrawnSkeleton))
    val latestReply = remember(timeline.messages) { timeline.messages.latestRenderedAssistantReply() }
    SideEffect {
        onAssistantReplyRendered(latestReply.takeIf {
            isServerConnected && !isTerminalMode && !tabsOverlayVisible && !showHistorySkeleton &&
                !showHistoryOverlay && timeline === uiState
        })
    }
    // The timeline reclaims the banner inset on connection. The cold drawing layer
    // starts behind the banner, so its exit uncovers placeholders already in place.
    var bannerHeightPx by remember(state.workspaceKey, desktopTabsVisible) { mutableIntStateOf(0) }
    val keepBannerSpace = !isServerConnected
    val bannerSpace by animateFloatAsState(
        targetValue = if (keepBannerSpace) 1f else 0f,
        animationSpec = tween(300),
        label = "chat banner inset",
    )
    val bannerInset = with(LocalDensity.current) { (bannerHeightPx * bannerSpace).toDp() }
    val bannerVisibility by animateFloatAsState(
        targetValue = if (isServerConnected) 0f else 1f,
        animationSpec = tween(220),
        label = "chat banner exit",
    )
    var lastBannerConnecting by remember(state.workspaceKey) { mutableStateOf(isServerConnecting) }
    SideEffect { if (!isServerConnected) lastBannerConnecting = isServerConnecting }
    val connectionBanner: @Composable (Modifier) -> Unit = { background ->
        if (!isServerConnected) {
            ServerConnectionBanner(
                connecting = isServerConnecting,
                onConnect = onConnectServer,
                modifier = background.testTag("chat-connection-banner").onSizeChanged { bannerHeightPx = it.height },
                containerColor = Color.Transparent,
            )
        } else if (bannerInset > 0.dp) {
            // Keep layout reservation separate from drawing: exit under the toolbar,
            // without pulling the waiting skeleton along or leaving a live Connect action.
            Box(Modifier.fillMaxWidth().height(bannerInset).clipToBounds()) {
                if (bannerVisibility > 0f) {
                    ServerConnectionBanner(
                        connecting = lastBannerConnecting,
                        canConnect = false,
                        onConnect = {},
                        modifier = Modifier.wrapContentHeight(Alignment.Top, unbounded = true)
                            .graphicsLayer {
                                translationY = -(1f - bannerVisibility) * bannerHeightPx
                                alpha = bannerVisibility
                            }.clearAndSetSemantics {}.then(background),
                        containerColor = Color.Transparent,
                    )
                }
            }
        }
    }
    val skeletonPhase = rememberActivityPhase((showHistoryOverlay && chatHistoryHandoff.frozen == null) || showTitleSkeleton)
    var terminalDocked by rememberSaveable { mutableStateOf(state.restoredView?.terminalDocked ?: false) }
    var terminalPaneFraction by rememberSaveable { mutableFloatStateOf((state.restoredView?.terminalPaneFraction ?: 0.45f).coerceIn(0.25f, 0.65f)) }
    var terminalInputFocused by remember { mutableStateOf(false) }
    val hardwareKeyboard = LocalConfiguration.current.keyboard == android.content.res.Configuration.KEYBOARD_QWERTY &&
        LocalConfiguration.current.hardKeyboardHidden != android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES
    val desktopTerminalControls = desktopTabsVisible || hardwareKeyboard
    val showDockedTerminal = desktopTabsVisible && terminalDocked && !isTerminalMode
    var terminalExtraKeysOverride by rememberSaveable { mutableStateOf(state.restoredView?.terminalExtraKeys) }
    val desktopExtraKeys = terminalExtraKeysOverride ?: !hardwareKeyboard
    var desktopTerminalPicker by remember { mutableStateOf(false) }
    val terminalViewports = remember { mutableMapOf<String, TerminalViewportState>() }
    var workspaceWidthPx by remember { mutableIntStateOf(1) }
    val terminalFocusCallback by rememberUpdatedState(onTerminalFocusChange)
    LaunchedEffect(terminalInputFocused) { terminalFocusCallback(terminalInputFocused) }
    DisposableEffect(Unit) {
        onDispose { terminalFocusCallback(false) }
    }
    var terminalCtrlLatched by rememberSaveable { mutableStateOf(false) }
    var terminalAltLatched by rememberSaveable { mutableStateOf(false) }
    var terminalVirtualCtrlDown by remember { mutableStateOf(false) }
    var terminalVirtualFnDown by remember { mutableStateOf(false) }
    LaunchedEffect(hardwareKeyboard) {
        if (hardwareKeyboard) {
            terminalCtrlLatched = false
            terminalAltLatched = false
            terminalVirtualCtrlDown = false
            terminalVirtualFnDown = false
        }
    }
    var showTerminalPanelHintOverlay by remember { mutableStateOf(false) }
    val terminalFocusRequester = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val backgroundCommandStrings = BackgroundCommandsStrings(
        title = stringResource(R.string.background_work_shell_label),
        running = stringResource(R.string.jobs_ux_running),
        completed = stringResource(R.string.background_commands_completed),
        succeeded = stringResource(R.string.background_commands_succeeded),
        failed = stringResource(R.string.background_commands_failed),
        cancelled = stringResource(R.string.background_commands_cancelled),
        unknown = stringResource(R.string.background_commands_unknown),
        unavailable = stringResource(R.string.background_commands_unavailable),
        refreshFailed = stringResource(R.string.background_commands_refresh_failed),
        outputUnavailable = stringResource(R.string.background_commands_output_unavailable),
        outputPosition = { cursor, size ->
            context.getString(R.string.background_commands_output_position, cursor, size)
        },
        empty = stringResource(R.string.background_commands_empty),
        refresh = stringResource(R.string.background_commands_refresh),
        back = stringResource(R.string.back),
        close = stringResource(R.string.close),
        previous = stringResource(R.string.workspace_previous_page),
        next = stringResource(R.string.workspace_next_page),
    )
    val webOpeningState = state.dialogs.webOpening
    if (webOpeningState.choosing) dev.minios.ocremote.ui.components.WebOpeningChoiceDialog(
        onChoose = dialogs.chooseWeb,
        onDismiss = dialogs.dismissWeb,
        busy = webOpeningState.busy,
        failed = webOpeningState.failed,
    )
    val isAmoled = isAmoledTheme()
    val keyboardController = LocalSoftwareKeyboardController.current
    val chatHaze = remember { HazeState() }
    val acrylicModifier = chatPanelBackground(chatHaze)
    ChatAcrylicSystemBars(enabled = (!isTerminalMode || desktopTabsVisible) && !tabsOverlayVisible, background = MaterialTheme.colorScheme.surface)
    val clipboardManager = LocalClipboardManager.current
    val view = LocalView.current
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val readingAutoHide = state.preferences.readingAutoHide
    val touchExploration = rememberTouchExplorationEnabled()
    var readingProgress by remember { mutableFloatStateOf(0f) }
    var keepBottomDuringReveal by remember { mutableStateOf(false) }
    var readingAnimation by remember { mutableStateOf<Job?>(null) }
    fun revealReadingPanels(hidden: Boolean, keepBottom: Boolean = keepBottomDuringReveal || !listState.canScrollForward) {
        readingAnimation?.cancel()
        keepBottomDuringReveal = !hidden && keepBottom
        readingAnimation = coroutineScope.launch {
            androidx.compose.animation.core.animate(readingProgress, if (hidden) 1f else 0f,
                animationSpec = androidx.compose.animation.core.tween(180)) { value, _ ->
                readingProgress = value
            }
        }
    }
    val readingBlocked = tabsOverlayVisible || imeVisible || touchExploration || isTerminalMode || showModelPicker || showMenu || showSessionCapabilities || showRenameDialog ||
        state.dialogs.sessionDeletionActive ||
        showAttachmentOptions || showGuiPrototype || uiState.pendingInteractions.isNotEmpty() || !isServerConnected ||
        !uiState.sessionLoaded || historyReveal != null
    val panelCollapse = if (readingBlocked) 0f else readingProgress
    val topPanelCollapse by androidx.compose.animation.core.animateFloatAsState(
        targetValue = panelCollapse,
        animationSpec = androidx.compose.animation.core.tween(320),
        label = "top panel collapse",
    )
    val actualReadingHidden = topPanelCollapse >= 0.999f
    LaunchedEffect(keepBottomDuringReveal) {
        if (!keepBottomDuringReveal) return@LaunchedEffect
        var settledFrames = 0
        // Top and bottom panels have different durations. Their padding changes must both
        // settle before releasing the bottom anchor; one final scroll after 180 ms is too early.
        while (keepBottomDuringReveal) {
            withFrameNanos { }
            val lastIndex = listState.layoutInfo.totalItemsCount - 1
            if (lastIndex >= 0) listState.requestScrollToItem(lastIndex)
            settledFrames = if (readingProgress == 0f && topPanelCollapse == 0f) settledFrames + 1 else 0
            if (settledFrames >= 3) keepBottomDuringReveal = false
        }
    }
    val currentReadingBlocked by rememberUpdatedState(readingBlocked)
    val currentAutoHide by rememberUpdatedState(readingAutoHide)
    val readingScroll = remember(density) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    keepBottomDuringReveal = false
                }
                if (source == NestedScrollSource.UserInput && currentAutoHide && !currentReadingBlocked) {
                    readingAnimation?.cancel()
                    val travel = 96f * density.density
                    val previous = readingProgress
                    readingProgress = readingCollapseFraction(previous, available.y, travel)
                    return Offset(0f, (previous - readingProgress) * travel)
                }
                return Offset.Zero
            }
            override suspend fun onPostFling(consumed: androidx.compose.ui.unit.Velocity,
                available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                if (currentAutoHide && !currentReadingBlocked && readingProgress > 0f && readingProgress < 1f) {
                    revealReadingPanels(readingProgress >= 0.5f)
                }
                return androidx.compose.ui.unit.Velocity.Zero
            }
        }
    }
    LaunchedEffect(readingBlocked, readingAutoHide) {
        if (readingBlocked || !readingAutoHide) {
            readingAnimation?.cancel()
            keepBottomDuringReveal = false
            readingProgress = 0f
        }
    }
    ReadingSystemBars(actualReadingHidden && !tabsOverlayVisible, state.preferences.readingHideStatus, state.preferences.readingHideNavigation)
    BackHandler(enabled = panelCollapse > 0f || topPanelCollapse > 0f) { revealReadingPanels(false) }
    val usesGestureNavigation = WindowInsets.systemGestures.getLeft(density, LayoutDirection.Ltr) > 0
    var terminalOverlayHeightPx by remember { mutableStateOf(0) }

    val preferences = state.preferences
    val confirmedFilePaths = state.composer.confirmedFilePaths
    val latestConfirmedFilePaths by rememberUpdatedState(confirmedFilePaths)
    val latestHaptics by rememberUpdatedState(preferences.haptics)
    val chatWidthLimit = 960.dp.takeUnless { desktopTabsVisible && preferences.desktopFullWidth }
    val chatWidthModifier = chatWidthLimit?.let { Modifier.readableContentWidth(it) } ?: Modifier.fillMaxWidth()
    val terminalVersion = state.terminal.version
    val terminalConnected = state.terminal.connected
    val terminalTabs = state.terminal.tabs
    val activeTerminalTabId = state.terminal.activeId
    val activeTerminalTab = terminalTabs.firstOrNull { it.id == activeTerminalTabId }
    val terminalFontSizeSp = state.terminal.fontSizeSp
    val terminalIsPersistent = state.terminal.isPersistent
    val persistentState = state.terminal.persistent
    val terminalOpenPhase = state.terminal.openPhase
    val terminalBusy = terminalOpenPhase.busy
    val terminalError = state.terminal.error
    val terminalContextRevision = state.terminal.contextRevision
    val terminalReady = state.terminal.scopeReady == true
    val terminalStatus = when {
        terminalOpenPhase == TerminalOpenPhase.CheckingSupport -> stringResource(R.string.terminal_checking_support)
        terminalOpenPhase == TerminalOpenPhase.OpeningWorkspace -> stringResource(
            terminalTabStateLabel(activeTerminalTab?.takeIf { it.connectionBusy }?.state ?: TerminalTabState.Connecting),
        )
        isServerConnected && state.terminal.scopeReady == null -> stringResource(R.string.loading)
        isServerConnected && !terminalReady -> stringResource(R.string.chat_terminal_connect_failed)
        terminalError -> stringResource(R.string.terminal_support_unknown)
        terminalIsPersistent -> terminalViewerStatus(persistentState)
        activeTerminalTab?.showConnectionStatus == true -> stringResource(terminalTabStateLabel(activeTerminalTab.state))
        else -> null
    }
    var terminalRemoval by remember { mutableStateOf<Pair<TerminalTabUi, () -> Unit>?>(null) }
    val terminalDrawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    var terminalRename by remember { mutableStateOf<TerminalRenameRequest?>(null) }
    var showNewTerminal by remember(state.workspaceKey) { mutableStateOf(false) }
    LaunchedEffect(terminalContextRevision) { terminalRemoval = null; terminalRename = null; showNewTerminal = false }
    fun createTerminal(kind: TerminalKind? = null) {
        terminal.create(kind) { ok ->
            if (!ok) coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed)) }
        }
    }
    fun requestNewTerminal() {
        if (!isServerConnected || !terminalReady || terminalBusy || persistentState.working) return
        if (state.supportsV2) showNewTerminal = true else createTerminal()
    }
    if (showNewTerminal) NewTerminalDialog(
        sessionAvailable = state.supportsPersistentTerminals,
        onChoose = { kind ->
            showNewTerminal = false
            if (isServerConnected && terminalReady && !terminalBusy && !persistentState.working) {
                createTerminal(kind)
                coroutineScope.launch { terminalDrawerState.close() }
            }
        },
        onDismiss = { showNewTerminal = false },
    )
    fun requestTerminalRemoval(id: String) {
        terminalTabs.firstOrNull { it.id == id }?.let { tab ->
            terminalRemoval = tab to terminal.controller.removalAction(id)
        }
    }
    terminalRemoval?.let { (tab, remove) ->
        TerminalRemovalDialog(tab, onDismiss = { terminalRemoval = null },
            onConfirm = { terminalRemoval = null; remove() })
    }
    terminalRename?.let { TerminalRenameDialog(it, persistentState, isServerConnected) { terminalRename = null } }
    LaunchedEffect(terminalTabs.map { it.id }) {
        val retained = terminalTabs.mapTo(mutableSetOf()) { it.id }
        terminalViewports.keys.retainAll(retained)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var showSendConfirmDialog by remember { mutableStateOf(false) }
    // Pending send action: stored so the confirm dialog can trigger it
    var pendingSendAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var inputMode by rememberSaveable { mutableStateOf(ChatInputMode.NORMAL.name) }
    val isShellMode = inputMode == ChatInputMode.SHELL.name

    BackHandler(enabled = isTerminalMode) {
        if (terminalDrawerState.isOpen) {
            coroutineScope.launch { terminalDrawerState.close() }
        } else if (startInTerminalMode) {
            // Opened directly in terminal mode (e.g. from sessions list) —
            // back should navigate away, not show the chat view.
            onNavigateBack()
        } else {
            isTerminalMode = false
        }
    }

    LaunchedEffect(isTerminalMode, showDockedTerminal, isServerConnected, terminalContextRevision, terminalReady) {
        if ((isTerminalMode || showDockedTerminal) && isServerConnected) {
            if (!terminalReady) return@LaunchedEffect
            terminal.open { ok ->
                if (!ok) {
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed))
                    }
                }
            }
            if (!desktopTerminalControls && terminal.shouldShowHint() && TerminalPanelHintCoordinator.tryShow()) {
                showTerminalPanelHintOverlay = true
                launch {
                    delay(8_000)
                    showTerminalPanelHintOverlay = false
                }
            }
        } else {
            terminal.close()
            showTerminalPanelHintOverlay = false
            terminalCtrlLatched = false
            terminalAltLatched = false
            terminalVirtualCtrlDown = false
            terminalVirtualFnDown = false
        }
    }

    DisposableEffect(lifecycleOwner, terminal.controller, isTerminalMode, showDockedTerminal, isServerConnected) {
        fun update() = terminal.controller.setForeground((isTerminalMode || showDockedTerminal) && isServerConnected &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycleOwner.lifecycle.addObserver(observer)
        update()
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); terminal.controller.setForeground(false) }
    }
    DisposableEffect(terminal.controller) { onDispose { terminal.close() } }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                terminalCtrlLatched = false
                terminalAltLatched = false
                terminalVirtualCtrlDown = false
                terminalVirtualFnDown = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(isTerminalMode, desktopTerminalControls) {
        val activity = context as? MainActivity
        if (isTerminalMode && !desktopTerminalControls && activity != null) {
            activity.setTerminalKeyInterceptor { event ->
                if (event.device?.keyboardType == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                    return@setTerminalKeyInterceptor false
                }
                when (event.keyCode) {
                    android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> {
                        terminalVirtualCtrlDown = event.action == android.view.KeyEvent.ACTION_DOWN
                        true
                    }
                    android.view.KeyEvent.KEYCODE_VOLUME_UP -> {
                        terminalVirtualFnDown = event.action == android.view.KeyEvent.ACTION_DOWN
                        if (BuildConfig.DEBUG) {
                            Log.d("TerminalInput", "VOL_UP: action=${if (event.action == android.view.KeyEvent.ACTION_DOWN) "DOWN" else "UP"} nowDown=$terminalVirtualFnDown")
                        }
                        true
                    }
                    else -> false
                }
            }
        } else {
            activity?.setTerminalKeyInterceptor(null)
        }
        onDispose {
            activity?.setTerminalKeyInterceptor(null)
            terminalVirtualCtrlDown = false
            terminalVirtualFnDown = false
        }
    }

    // Keep the phone terminal's status bar black after theme SideEffects/recomposition too.
    DisposableEffect(view, isTerminalMode, tabsOverlayVisible, desktopTabsVisible) {
        val activity = context as? android.app.Activity
        if (!isTerminalMode || tabsOverlayVisible || desktopTabsVisible || activity == null) {
            return@DisposableEffect onDispose { }
        }
        val window = activity.window
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val previousColor = window.statusBarColor
        val previousLight = controller.isAppearanceLightStatusBars
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            if (window.statusBarColor != android.graphics.Color.BLACK) window.statusBarColor = android.graphics.Color.BLACK
            if (controller.isAppearanceLightStatusBars) controller.isAppearanceLightStatusBars = false
            true
        }
        view.viewTreeObserver.addOnPreDrawListener(listener)
        onDispose {
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(listener)
            window.statusBarColor = previousColor
            controller.isAppearanceLightStatusBars = previousLight
        }
    }

    LaunchedEffect(isTerminalMode, showDockedTerminal, terminalConnected, activeTerminalTabId) {
        if ((isTerminalMode || showDockedTerminal) && terminalConnected) {
            terminalFocusRequester.requestFocus()
            if (!desktopTerminalControls) keyboardController?.show()
        }
    }

    fun pasteClipboardToTerminal() {
        if (!terminalConnected) return
        val clip = clipboardManager.getText()?.text ?: return
        if (clip.isEmpty()) return
        val cleaned = terminalPaste(clip, terminal.controller.emulator.bracketedPasteEnabled)
        if (cleaned.isNotEmpty()) {
            terminal.send(cleaned)
        }
    }

    fun sendTerminalChunk(chunk: String) {
        if (BuildConfig.DEBUG) {
            val codes = chunk.map { String.format("%04x", it.code) }
            Log.d("TerminalInput", "sendTerminalChunk: chunk=$codes fnDown=$terminalVirtualFnDown")
        }

        val ctrlActive = terminalCtrlLatched || terminalVirtualCtrlDown
        val altActive = terminalAltLatched

        // Termux-compatible shortcut: Ctrl+Alt+V pastes clipboard into terminal.
        if (!terminalVirtualFnDown && ctrlActive && altActive && chunk.length == 1 && chunk[0].lowercaseChar() == 'v') {
            pasteClipboardToTerminal()
            if (terminalCtrlLatched) terminalCtrlLatched = false
            if (terminalAltLatched) terminalAltLatched = false
            return
        }

        val processed = if (terminalVirtualFnDown) {
            val fnResult = applyTermuxFnBindings(chunk, terminal.controller.emulator.cursorKeysApplicationMode)
            if (fnResult.showVolumeUi) {
                val audio = context.getSystemService(AudioManager::class.java)
                audio?.adjustSuggestedStreamVolume(
                    AudioManager.ADJUST_SAME,
                    AudioManager.USE_DEFAULT_STREAM_TYPE,
                    AudioManager.FLAG_SHOW_UI
                )
            }
            if (fnResult.toggleToolbar) {
                terminalExtraKeysOverride = !desktopExtraKeys
                terminalVirtualFnDown = false
                terminalCtrlLatched = false
                terminalAltLatched = false
            }
            fnResult.output
        } else {
            applyTerminalModifiers(
                input = chunk,
                ctrl = ctrlActive,
                alt = altActive
            )
        }
        if (processed.isEmpty()) return
        if (BuildConfig.DEBUG && processed.contains('~')) {
            Log.d("TerminalInput", "SENDING to server: '${processed.map { String.format("%04x", it.code) }}' fnDown=$terminalVirtualFnDown")
        }
        terminal.send(processed)
        if (terminalCtrlLatched) terminalCtrlLatched = false
        if (terminalAltLatched) terminalAltLatched = false
    }

    // Keep screen on while on chat screen (if enabled in settings)
    DisposableEffect(preferences.keepScreenOn) {
        val window = (context as? android.app.Activity)?.window
        if (preferences.keepScreenOn) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val locationDraft = attachments.locationDraft.value
    LaunchedEffect(locationDraft) {
        if (locationDraft != null) {
            if (inputMode == ChatInputMode.NORMAL.name && !isTerminalMode) {
                val existing = inputText.text
                val separator = if (existing.isEmpty() || existing.endsWith('\n')) "" else "\n"
                val updated = existing + separator + locationDraft
                composerDraftRevision++
                inputText = TextFieldValue(updated, TextRange(updated.length))
                composer.updateDraftText(updated)
                composer.clearFileSearch()
            }
            attachments.consumeLocationDraft()
        }
    }

    // Whether auto-scroll should follow new content.
    // Disabled when user manually scrolls up; re-enabled when user scrolls back to bottom.
    var autoScrollEnabled by remember { mutableStateOf(state.restoredView?.following ?: true) }
    var viewRestored by remember { mutableStateOf(state.restoredView?.following != false) }
    var restorationPages by remember { mutableIntStateOf(0) }
    var initialScrollDone by remember { mutableStateOf(false) }
    val latestFollowing by rememberUpdatedState(autoScrollEnabled)
    val latestTerminalMode by rememberUpdatedState(isTerminalMode)
    val latestTerminalDocked by rememberUpdatedState(terminalDocked)
    val latestTerminalFraction by rememberUpdatedState(terminalPaneFraction)
    val latestTerminalExtraKeys by rememberUpdatedState(terminalExtraKeysOverride)
    val latestViewRestored by rememberUpdatedState(viewRestored)
    fun currentViewSnapshot() = ChatViewSnapshot(
        itemKey = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == listState.firstVisibleItemIndex }?.key as? String,
        offset = listState.firstVisibleItemScrollOffset,
        // A jump (including an accessibility scroll) can end before the scroll-in-progress
        // effect runs. Save the actual viewport rather than returning to the tail on Back.
        following = latestFollowing && !listState.canScrollForward,
        terminal = latestTerminalMode,
        terminalDocked = latestTerminalDocked,
        terminalPaneFraction = latestTerminalFraction,
        terminalExtraKeys = latestTerminalExtraKeys,
    )
    LaunchedEffect(state.workspaceKey) {
        snapshotFlow { currentViewSnapshot() }.collectLatest { snapshot ->
            kotlinx.coroutines.delay(400)
            if (latestViewRestored) history.saveView(snapshot)
        }
    }
    DisposableEffect(state.workspaceKey) {
        onDispose {
            if (latestViewRestored) history.saveView(currentViewSnapshot())
        }
    }
    val restoredTurnIndex = remember(chatTurns, state.restoredView) {
        chatTurns.indexOfFirst { it.key == state.restoredView?.itemKey }
    }
    LaunchedEffect(
        restoredTurnIndex, historyLoaded, isServerConnected, uiState.isLoading,
        uiState.isLoadingOlder, uiState.hasOlderMessages, isTerminalMode,
    ) {
        if (viewRestored || isTerminalMode) return@LaunchedEffect
        val snapshot = state.restoredView ?: return@LaunchedEffect
        if (restoredTurnIndex >= 0) {
            withFrameNanos { }
            listState.scrollToItem(restoredTurnIndex + if (uiState.hasOlderMessages) 1 else 0, snapshot.offset)
            viewRestored = true
        } else if (!isServerConnected || !historyLoaded || uiState.isLoading || uiState.isLoadingOlder) {
            // Keep the saved anchor until history is available; reconnect may provide it.
            return@LaunchedEffect
        } else if (uiState.hasOlderMessages && restorationPages < 10) {
            restorationPages++
            history.loadOlder()
        } else {
            viewRestored = true
        }
    }

    // True when the very bottom of the list is visible (accounting for offset within tall items)
    val isAtBottom by remember {
        derivedStateOf {
            // Includes the space reserved beneath the acrylic composer, not just the last row.
            !listState.canScrollForward
        }
    }

    // When user touches the list, disable auto-scroll; re-enable when they reach the bottom
    LaunchedEffect(listState.isScrollInProgress, isAtBottom, historyReveal) {
        if (historyReveal != null) return@LaunchedEffect
        if (listState.isScrollInProgress) {
            // User is actively dragging/flinging — disable auto-scroll
            autoScrollEnabled = false
        } else if (isAtBottom) {
            // User stopped scrolling and ended up at the bottom — re-enable
            if (viewRestored) autoScrollEnabled = true
        }
    }


    // Auto-scroll to bottom when new content arrives (only if auto-scroll is enabled)
    // Track message count, part count, and content length of the last part to catch streaming updates
    val messageCount = uiState.messages.size
    val lastPartCount = uiState.messages.lastOrNull()?.parts?.size ?: 0
    val lastContentLength = uiState.messages.lastOrNull()?.parts?.lastOrNull()?.let { part ->
        when (part) {
            is Part.Text -> part.text.length
            is Part.Reasoning -> part.text.length
            is Part.Tool -> when (val s = part.state) {
                is ToolState.Completed -> s.output.length
                is ToolState.Error -> s.error.length
                is ToolState.Running -> s.title?.length ?: 1
                is ToolState.Pending -> 0
            }
            else -> 0
        }
    } ?: 0
    val pendingInteractions = uiState.pendingInteractions
    val pendingCount = pendingInteractions.size
    val isBusy = isWorkingSessionStatus(uiState.sessionStatus)
    val historyPlacementFrozen = chatHistoryHandoff.frozen != null
    LaunchedEffect(messageCount, lastPartCount, lastContentLength, pendingCount, isBusy, historyReveal) {
        if (messageCount > 0 && autoScrollEnabled && viewRestored && historyReveal == null) {
            val lastIndex = listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1
            listState.scrollToItem(lastIndex)
        }
    }

    // Also auto-scroll when first loading
    LaunchedEffect(messageCount, isTerminalMode, historyReveal) {
        if (historyReveal == null && !initialScrollDone && !isTerminalMode &&
            messageCount > 0 && state.restoredView?.following != false) {
            val lastIndex = listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1
            listState.scrollToItem(lastIndex)
            autoScrollEnabled = true
            initialScrollDone = true
        }
    }
    LaunchedEffect(historyReveal, historyPlacementFrozen) {
        if (historyReveal == null || historyPlacementFrozen || state.restoredView?.following == false) return@LaunchedEffect
        // Catch padding or page changes even when the message count/revision does not change.
        snapshotFlow {
            listState.layoutInfo.totalItemsCount.takeIf { it > 0 && (!initialScrollDone || listState.canScrollForward) }
        }.filterNotNull().collectLatest { count ->
            listState.scrollToItem(count - 1)
            autoScrollEnabled = true
            initialScrollDone = true
        }
    }

    fun sessionNotice(message: String) { coroutineScope.launch { snackbarHostState.showSnackbar(message) } }
    fun performSessionAction(action: SessionMenuAction) {
        showMenu = false
        if (action == SessionMenuAction.BACKGROUND_WORK) {
            if (state.sessionId.isNotBlank() && !backgroundCommands.open) backgroundWork.openMenu(keepIme = imeVisible)
            return
        }
        if (!sessionMenuActionEnabled(action, isServerConnected)) return
        if (!session.canOpen(action)) return
        showSessionCapabilities = action == SessionMenuAction.CAPABILITIES
        if (!showSessionCapabilities) dialogs.menu.cancelRefresh()
        when (action) {
            SessionMenuAction.GUI_PROTOTYPE -> showGuiPrototype = true
            SessionMenuAction.TERMINAL -> if (desktopTabsVisible) { terminalDocked = true; isTerminalMode = false } else { isTerminalMode = true }
            SessionMenuAction.RENAME -> showRenameDialog = true
            else -> session.perform(action)
        }
    }
    @Composable
    fun SessionMenu() {
        ChatSessionMenu(showMenu, { showMenu = false }, ::performSessionAction,
            sessionActions = uiState.sessionLoaded && uiState.parentSessionId == null,
            connected = isServerConnected,
            desktop = desktopTabsVisible, fullWidth = preferences.desktopFullWidth,
            v2Supported = state.supportsV2,
            compressImages = preferences.compressImages,
            capabilities = menuCapabilities, copyState = state.dialogs.copy,
            additionalFeatures = state.showAdditionalMenuActions,
            deleteVisible = uiState.sessionLoaded && state.dialogs.menu.target?.isVoiceReasoning != true,
            deleteEnabled = !state.dialogs.sessionDeletionActive && session.canOpen(SessionMenuAction.DELETE),
            backgroundWorkVisible = state.sessionId.isNotBlank(),
            mcpVisible = uiState.sessionLoaded,
        )
    }
    if (showSessionCapabilities) SessionCapabilitiesDialog(
        state = menuCapabilities,
        sessionTitle = uiState.sessionTitle,
        connected = isServerConnected,
        onRefresh = dialogs.menu::refresh,
        onDismiss = { showSessionCapabilities = false; dialogs.menu.cancelRefresh() },
    )
    val dialogState = state.dialogs
    if (dialogState.fork.visible) ForkDialog(dialogState.fork, dialogs.forks, isServerConnected,
        onOpenSaved = session.openSavedFork,
        onOpen = session.openFork)
    if (showGuiPrototype) dev.minios.ocremote.ui.screens.guiplugin.GuiPluginPrototypeDialog(
        sessionId = state.sessionId,
        state = uiState,
        connected = isServerConnected,
        controller = dialogs.guiPlugins,
        onClose = { showGuiPrototype = false },
    )
    if (dialogState.sideQuestion.visible) SideQuestionDialog(
        dialogState.sideQuestion, dialogState.sideQuestionTarget, dialogs.sideQuestions, isServerConnected)
    if (dialogState.details.visible) dev.minios.ocremote.ui.screens.sessions.SessionDetailsDialog(dialogState.details, isServerConnected, dialogs.sessionDetails)
    if (dialogState.artifact.visible) dev.minios.ocremote.ui.screens.sessions.ArtifactDialog(dialogState.artifact, isServerConnected, dialogs.artifacts)
    if (dialogState.schedule.visible) dev.minios.ocremote.ui.screens.sessions.ScheduleDialog(dialogState.schedule, isServerConnected, dialogs.schedules)
    if (dialogState.extensions.visible) dev.minios.ocremote.ui.screens.server.ServerExtensionsDialog(
        dialogState.extensions, dialogs.extensions, isServerConnected)
    if (persistentState.visible && persistentState.mode != dev.minios.ocremote.ui.screens.terminal.PersistentPanel.TERMINALS)
        dev.minios.ocremote.ui.screens.terminal.TerminalDiagnosticsDialog(persistentState, terminal.persistent, isServerConnected)
    LaunchedEffect(requestedTabAction, uiState.sessionLoaded, isServerConnected) {
        val action = requestedTabAction ?: return@LaunchedEffect
        if (action != dev.minios.ocremote.ui.navigation.SessionTabAction.OPEN_MENU && (!uiState.sessionLoaded || !isServerConnected)) return@LaunchedEffect
        when (action) {
            dev.minios.ocremote.ui.navigation.SessionTabAction.RENAME -> showRenameDialog = true
            dev.minios.ocremote.ui.navigation.SessionTabAction.RELOAD -> history.reload()
            dev.minios.ocremote.ui.navigation.SessionTabAction.OPEN_MENU -> showMenu = true
            else -> Unit
        }
        onTabActionHandled()
    }

    @Composable
    fun DesktopTerminal(modifier: Modifier) {
        val renderedTerminalId = activeTerminalTabId
        Column(modifier.background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical))) {
            DesktopTerminalToolbar(
                tabs = terminalTabs, activeId = activeTerminalTabId,
                connected = isServerConnected && terminalReady && !terminalBusy && !persistentState.working,
                canDock = desktopTabsVisible, docked = showDockedTerminal,
                amoled = isAmoled,
                pickerOpen = desktopTerminalPicker, onPicker = { desktopTerminalPicker = it },
                extraKeys = desktopExtraKeys, onExtraKeys = {
                    terminalExtraKeysOverride = !desktopExtraKeys
                    if (desktopExtraKeys) { terminalCtrlLatched = false; terminalAltLatched = false }
                    terminalFocusRequester.requestFocus()
                },
                onSelect = { id -> terminal.controller.select(id); if (id == renderedTerminalId) terminalFocusRequester.requestFocus() },
                onNew = ::requestNewTerminal,
                onRecover = { id -> terminal.recover(id) { if (!it) sessionNotice(context.getString(R.string.chat_terminal_connect_failed)) } },
                onClose = ::requestTerminalRemoval,
                inputEnabled = terminalConnected,
                status = terminalStatus,
                extraActions = { dismiss -> if (terminalIsPersistent) UnifiedTerminalMenuItems(
                    persistentState, isServerConnected, additionalApiFeatures, terminal.controller, dismiss,
                    onRename = { terminalRename = terminal.controller.renameRequest() }) },
                onDock = { if (showDockedTerminal) isTerminalMode = true else { terminalDocked = true; isTerminalMode = false } },
                onHide = { terminalDocked = false; isTerminalMode = false; terminalInputFocused = false },
                onPaste = { pasteClipboardToTerminal(); terminalFocusRequester.requestFocus() },
                onKeyboard = { terminalFocusRequester.requestFocus(); keyboardController?.show() },
                onResetFont = { terminal.controller.setFont(DEFAULT_TERMINAL_FONT_SIZE_SP); terminalFocusRequester.requestFocus() },
            )
            TerminalConnectionStatus(terminalStatus, activeTerminalTab, isServerConnected && terminalReady && !terminalBusy,
                onRecover = { id -> terminal.recover(id) { if (!it) sessionNotice(context.getString(R.string.chat_terminal_connect_failed)) } })
            key(activeTerminalTabId) {
                SessionTerminalInline(
                    emulator = terminal.controller.emulator, terminalVersion = terminalVersion, connected = terminalConnected,
                    focusRequester = terminalFocusRequester,
                    onSendInput = { if (terminal.controller.activeId.value == renderedTerminalId) sendTerminalChunk(it) },
                    onSendRawInput = { text -> renderedTerminalId?.let { terminal.sendTo(it, text) } },
                    onPaste = ::pasteClipboardToTerminal,
                    onResize = { cols, rows -> renderedTerminalId?.let { terminal.controller.resizeTo(it, cols, rows) } },
                    fontSizeSp = terminalFontSizeSp, onFontSizeChange = { size ->
                        if (terminal.controller.activeId.value == renderedTerminalId) terminal.controller.setFont(size)
                    },
                    desktopInput = true, onInputFocusChange = { if (terminal.controller.activeId.value == renderedTerminalId) terminalInputFocused = it },
                    viewport = terminalViewports.getOrPut(activeTerminalTabId ?: "pending") { TerminalViewportState() },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            if (desktopExtraKeys) TerminalKeyboardOverlay(
                connected = terminalConnected, ctrlLatched = terminalCtrlLatched, altLatched = terminalAltLatched,
                cursorApp = terminal.controller.emulator.cursorKeysApplicationMode,
                onToggleDrawer = { desktopTerminalPicker = true },
                onToggleCtrl = { terminalCtrlLatched = !terminalCtrlLatched }, onToggleAlt = { terminalAltLatched = !terminalAltLatched },
                onSendInput = ::sendTerminalChunk, onCtrlC = { terminal.send("\u0003") },
                onClear = { terminal.send("\u000c") },
            )
        }
    }

    CompositionLocalProvider(
        LocalChatFontSize provides preferences.chatFontSize,
        LocalCodeWordWrap provides preferences.codeWordWrap,
        LocalCompactMessages provides preferences.compactMessages,
        LocalCollapseTools provides preferences.collapseTools,
        LocalHideToolDetails provides preferences.hideToolDetails,
        LocalSubagentActivities provides uiState.subagentActivities,
        LocalExpandReasoning provides preferences.expandReasoning,
        LocalShowTurnDividers provides preferences.showTurnDividers,
        LocalHapticFeedbackEnabled provides preferences.haptics,
        LocalImageSaveRequest provides documents.saveImage,
        LocalMediaImageLoader provides documents.loadMediaImage,
        LocalMediaSaveRequest provides documents.saveMedia,
        LocalMediaConnected provides isServerConnected,
        LocalChatQuoteRequest provides composer.addDraftQuote.takeUnless { isTerminalMode || state.dialogs.sessionDeletionActive },
        androidx.compose.ui.platform.LocalUriHandler provides markdownLinks,
    ) {
    Scaffold(
        modifier = Modifier.testTag("sessionChat").backgroundWorkEditorKeys(backgroundWork)
            .backgroundWorkEditorOutsideTap(backgroundWork),
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { dev.minios.ocremote.ui.components.AppSnackbarHost(snackbarHostState) },
        topBar = {
            if (desktopTabsVisible) {
                Column {
                    Box(Modifier.fillMaxWidth()) {
                        Box(Modifier.align(Alignment.TopEnd).onBackgroundWorkAnchor { backgroundWork.menuBounds = it }) {
                            SessionMenu()
                        }
                    }
                    connectionBanner(acrylicModifier)
                }
            } else Box {
            CollapsingChatPanel(
                topPanelCollapse, top = true,
                backgroundModifier = if (!isTerminalMode || !isServerConnected) acrylicModifier else Modifier,
            ) {
            if (!isTerminalMode || !isServerConnected) {
            Column(modifier = if (isTerminalMode) Modifier.statusBarsPadding() else Modifier) {
            if (!isTerminalMode) {
            TopAppBar(
                title = {
                    Column {
                        if (showTitleSkeleton) {
                            dev.minios.ocremote.ui.components.SessionTitlePlaceholder(skeletonPhase)
                        } else Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = uiState.sessionTitle.ifBlank { stringResource(R.string.session_untitled) },
                                modifier = Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(dev.minios.ocremote.ui.navigation.LocalNavigationServer.current?.displayName
                            ?: state.serverName, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        // Subtitle: total tokens and cost for the session
                        val totalTokens = uiState.totalInputTokens + uiState.totalOutputTokens
                        if (totalTokens > 0 || uiState.totalCost > 0) {
                            val parts = mutableListOf<String>()
                            if (totalTokens > 0) {
                                parts.add(stringResource(R.string.chat_tokens_summary, formatTokenCount(totalTokens)))
                            }
                            if (uiState.totalCost > 0) {
                                parts.add(stringResource(R.string.chat_cost_format, String.format("%.4f", uiState.totalCost)))
                            }
                            if (parts.isNotEmpty()) {
                                Text(
                                    text = parts.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(backIcon(), contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (!desktopTabsVisible) dev.minios.ocremote.ui.components.SessionTabsButton(openTabCount, onOpenTabs)
                    if (
                        uiState.parentSessionId != null &&
                        uiState.contextWindow > 0 &&
                        uiState.lastContextTokens > 0
                    ) {
                        val percentage = Math.round(
                            uiState.lastContextTokens.toDouble() / uiState.contextWindow * 100,
                        ).toInt()
                        val indicatorColor = when {
                            percentage >= 90 -> MaterialTheme.colorScheme.error
                            percentage >= 70 -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        IconButton(onClick = { showSubagentContextDetails = true }) {
                            Box(contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(
                                    progress = {
                                        (uiState.lastContextTokens.toFloat() / uiState.contextWindow)
                                            .coerceIn(0f, 1f)
                                    },
                                    modifier = Modifier.size(30.dp),
                                    color = indicatorColor,
                                    trackColor = indicatorColor.copy(alpha = 0.16f),
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    text = "$percentage%",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                                    color = indicatorColor,
                                )
                            }
                        }
                    }
                    Box(Modifier.onBackgroundWorkAnchor { backgroundWork.menuBounds = it }) {
                        IconButton(onClick = { showMenu = true }, enabled = state.sessionId.isNotBlank()) {
                            Icon(Lucide.EllipsisVertical, contentDescription = stringResource(R.string.more_options))
                        }
                        SessionMenu()
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent,
                )
            )
            }
                connectionBanner(Modifier)
            }
            }
            }
            }
        },
        bottomBar = {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
            BackgroundWorkOverview(
                panel = backgroundWork,
                agents = uiState.activeBackgroundSubagents,
                commands = backgroundCommands,
                strings = backgroundCommandStrings,
                commandActions = dialogs.backgroundCommands,
                sessionId = state.sessionId,
                legacy = menuCapabilities.target?.protocol == dev.minios.ocremote.data.api.ServerProtocol.V1,
                onRefresh = dialogs.refreshBackgroundWork,
                onOpenAgent = { navigateChildSession(ChildSessionRequest(it, requireActiveAgent = true)) },
            )
            val inputWidth = if (showDockedTerminal) (maxWidth - TerminalDividerWidth).coerceAtLeast(0.dp) * (1f - terminalPaneFraction) else maxWidth
            ChatSessionBottomBar(
                conversation = uiState,
                terminalMode = isTerminalMode,
                collapse = panelCollapse,
                commands = backgroundCommands,
                backgroundWork = backgroundWork,
                backgroundModifier = acrylicModifier,
                chatWidthModifier = chatWidthModifier,
                modifier = Modifier.width(inputWidth),
            ) { working ->
            val modelLabel = if (uiState.selectedModelId != null && uiState.providers.isNotEmpty()) {
                val provider = uiState.providers.find { it.id == uiState.selectedProviderId }
                val model = provider?.models?.get(uiState.selectedModelId)
                model?.name ?: uiState.selectedModelId ?: ""
            } else if (uiState.providers.isNotEmpty()) stringResource(R.string.chat_select_model) else ""
            Column(Modifier.hideInAppScreenshots()) {
            UncertainPromptBar(state.composer.uncertainPrompts, composer.copyPending, composer.dismissPending)
            val renderedDraftRevision = composerDraftRevision
            ChatInputBar(
                textFieldValue = inputText,
                quotes = state.composer.quotes,
                onRemoveQuote = composer.removeDraftQuote,
                onQuoteComment = composer.commentOnDraftQuote,
                onTextFieldValueChange = { newValue ->
                    // An IME selection/composition update may still target the draft we just sent.
                    if (renderedDraftRevision != composerDraftRevision) return@ChatInputBar
                    val shouldAutoShell = !isShellMode && newValue.text.startsWith("!")
                    val normalizedValue = if (shouldAutoShell) {
                        val stripped = newValue.text.drop(1).trimStart()
                        val newCursor = (newValue.selection.start - 1).coerceAtLeast(0)
                        TextFieldValue(
                            text = stripped,
                            selection = TextRange(newCursor.coerceAtMost(stripped.length))
                        )
                    } else {
                        newValue
                    }

                    if (shouldAutoShell) {
                        inputMode = ChatInputMode.SHELL.name
                    }

                    inputText = normalizedValue
                    composer.updateDraftText(normalizedValue.text)
                    if (isShellMode || shouldAutoShell) {
                        composer.clearFileSearch()
                        return@ChatInputBar
                    }
                    // Detect @query before cursor for file mention
                    val cursorPos = normalizedValue.selection.start
                    val textBefore = normalizedValue.text.substring(0, cursorPos)
                    val atMatch = Regex("@(\\S*)$").find(textBefore)
                    if (atMatch != null) {
                        val query = atMatch.groupValues[1]
                        composer.searchFiles(query)
                    } else {
                        composer.clearFileSearch()
                    }
                },
                onSend = {
                    if (attachments.isPending()) return@ChatInputBar
                    // Resolve local intent before structured @file parts, attachments or confirmation staging.
                    val sideQuestion = if (!isShellMode) sideQuestionCommand(inputText.text) else null
                    if (sideQuestion != null) {
                        val issue = when {
                            !state.supportsV2 -> R.string.side_question_unavailable
                            state.composer.quotes.isNotEmpty() -> R.string.side_question_draft_kept
                            attachments.items.isNotEmpty() || confirmedFilePaths.isNotEmpty() -> R.string.side_question_attachments
                            else -> null
                        }
                        if (issue != null) {
                            coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(issue)) }
                        } else if (dialogs.sideQuestions.open(sideQuestion.takeIf { it.isNotEmpty() })) {
                            // Text only: this flow never consumes or stages attachment drafts.
                            composerDraftRevision++
                            inputText = TextFieldValue("")
                            composer.updateDraftText("")
                            composer.clearFileSearch()
                        } else {
                            coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(R.string.side_question_draft_kept)) }
                        }
                        return@ChatInputBar
                    }
                    val doSend = doSend@{
                        if (attachments.isPending()) return@doSend
                        AppHaptics.perform(view, latestHaptics)
                        val rawText = inputText.text
                        val shellCommand = when {
                            isShellMode -> rawText.trim()
                            rawText.startsWith("!") -> rawText.drop(1).trimStart()
                            else -> null
                        }
                        if (shellCommand != null) {
                            if (shellCommand.isBlank()) {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(context.getString(R.string.chat_shell_empty))
                                }
                                return@doSend
                            }
                            if (attachments.items.isNotEmpty()) {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(context.getString(R.string.chat_shell_attachments_unsupported))
                                }
                                return@doSend
                            }
                            composer.runShell(shellCommand) { ok ->
                                if (!ok) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(context.getString(R.string.chat_shell_failed))
                                    }
                                }
                            }
                            composerDraftRevision++
                            inputText = TextFieldValue("")
                            if (isShellMode) {
                                inputMode = ChatInputMode.NORMAL.name
                            }
                            composer.clearConfirmedPaths()
                            composer.clearFileSearch()
                            composer.clearDraft()
                            return@doSend
                        }
                        // Build prompt parts: split text around confirmed @file mentions
                        val allParts = buildPromptParts(rawText, latestConfirmedFilePaths, composer.getSessionDirectory())
                        // Add image attachments
                        val attachmentParts = attachments.items.map { att ->
                            PromptPart(
                                type = "file",
                                mime = att.mime,
                                url = att.dataUrl,
                                filename = att.filename,
                                source = att.source,
                            )
                        }
                        if (composer.send(rawText, allParts, attachmentParts) == ChatComposerSendResult.SCHEDULED) {
                            composerDraftRevision++
                            inputText = TextFieldValue("")
                            attachments.clearPreviews()
                            composer.clearConfirmedPaths()
                            composer.clearFileSearch()
                            composer.clearDraft()
                        }
                    }
                    if (preferences.confirmBeforeSend) {
                        pendingSendAction = doSend
                        showSendConfirmDialog = true
                    } else {
                        doSend()
                    }
                },
                inputMode = if (isShellMode) ChatInputMode.SHELL else ChatInputMode.NORMAL,
                onInputModeChange = {
                    inputMode = it.name
                    if (it == ChatInputMode.SHELL) {
                        composer.clearFileSearch()
                    }
                },
                onStop = composer.stop,
                isSending = uiState.isSending,
                isBusy = working,
                attachments = attachments.items,
                onAttach = { showAttachmentOptions = true },
                onPasteImage = attachments.receivePastedImage,
                importingImage = attachments.isPending(),
                onVoiceAssistant = session.launchVoice.takeIf { session.canLaunchVoice },
                onRemoveAttachment = attachments.remove,
                onSaveAttachment = documents.saveImage,
                modelLabel = modelLabel,
                selectedProviderId = uiState.selectedProviderId,
                onModelClick = { showModelPicker = true },
                agents = uiState.agents,
                selectedAgent = uiState.selectedAgent,
                onAgentSelect = composer.selectAgent,
                commands = uiState.commands,
                supportsSideQuestions = state.supportsV2,
                fileSearchResults = state.composer.fileSearchResults,
                confirmedFilePaths = confirmedFilePaths,
                onFileSelected = { path ->
                    // Replace @query with @path in text
                    val cursorPos = inputText.selection.start
                    val textBefore = inputText.text.substring(0, cursorPos)
                    val atMatch = Regex("@(\\S*)$").find(textBefore)
                    if (atMatch != null) {
                        val matchStart = atMatch.range.first
                        val replacement = "@$path "
                        val newText = inputText.text.substring(0, matchStart) + replacement +
                                inputText.text.substring(cursorPos)
                        val newCursor = matchStart + replacement.length
                        inputText = TextFieldValue(
                            text = newText,
                            selection = TextRange(newCursor)
                        )
                    }
                    composer.confirmPath(path)
                    composer.clearFileSearch()
                },
                onSlashCommand = slashCommand@ { cmd ->
                    if (dev.minios.ocremote.data.api.isObsoleteSessionSharingCommand(cmd.name)) return@slashCommand
                    when (cmd.name) {
                        "btw" -> session.perform(SessionMenuAction.GENERATE_CONTEXT)
                        "new" -> session.perform(SessionMenuAction.NEW)
                        "compact" -> session.perform(SessionMenuAction.COMPACT)
                        "fork" -> session.perform(SessionMenuAction.FORK)
                        "undo" -> {
                            history.undo { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_message_undone) else context.getString(R.string.chat_message_undo_failed)
                                    )
                                }
                            }
                        }
                        "redo" -> {
                            history.redo { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_message_redone) else context.getString(R.string.chat_message_redo_failed)
                                    )
                                }
                            }
                        }
                        "rename" -> {
                            showRenameDialog = true
                        }
                        "shell" -> {
                            inputMode = ChatInputMode.SHELL.name
                        }
                        "review" -> session.perform(SessionMenuAction.REVIEW)
                        else -> {
                            // Server command — execute via API
                            composer.executeCommand(cmd.name) { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_command_executed, cmd.name) else context.getString(R.string.chat_command_failed, cmd.name)
                                    )
                                }
                            }
                        }
                    }
                },
                contextWindow = uiState.contextWindow,
                lastContextTokens = uiState.lastContextTokens,
                contextUsage = uiState.contextUsage,
                isServerConnected = isServerConnected,
                imeVisible = imeVisible,
                mayClearEmptyImeFocus = !tabsOverlayVisible &&
                    !showAttachmentOptions && !showModelPicker && !showSendConfirmDialog,
                dictationSessionKey = state.workspaceKey,
                dictationEnabled = !tabsOverlayVisible && !showSendConfirmDialog,
                dictationToggleMode = preferences.dictationToggleMode,
                onDictationFailure = { reason ->
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(context.getString(dictationFailureMessage(reason)))
                    }
                },
                onDictationFinal = { speech ->
                    inputText = insertDictation(inputText, speech)
                    composer.updateDraftText(inputText.text)
                    composer.clearFileSearch()
                },
            )
            }
            }
            }
        }
    ) { padding ->
        Row(Modifier.fillMaxSize().onSizeChanged { workspaceWidthPx = it.width.coerceAtLeast(1) }) {
        Box(
            modifier = Modifier
                .weight(if (showDockedTerminal) 1f - terminalPaneFraction else 1f)
                .fillMaxSize(),
        ) {
            val timelinePadding = chatHistoryHandoff.frozen?.padding ?: padding
            RunChatHistoryHandoff(
                handoff = chatHistoryHandoff,
                active = historyReveal != null,
                anchorReady = (bannerHeightPx == 0 || (!keepBannerSpace && bannerSpace == 0f)) &&
                    (if (state.restoredView?.following == false) viewRestored else initialScrollDone),
                following = state.restoredView?.following != false,
                conversation = uiState,
                historyLoaded = historyLoaded,
                listState = listState,
                contentPadding = padding,
            )
            val terminalPadding = if (isTerminalMode && !isServerConnected) Modifier.padding(padding) else Modifier
            when {
                isTerminalMode && desktopTerminalControls -> DesktopTerminal(terminalPadding.fillMaxSize())
                isTerminalMode -> {
                    val overlayHeightDp = if (desktopExtraKeys) with(density) { terminalOverlayHeightPx.toDp() } else 0.dp

                    ModalNavigationDrawer(
                        drawerState = terminalDrawerState,
                        modifier = terminalPadding,
                        gesturesEnabled = true,
                        drawerContent = {
                            ModalDrawerSheet(
                                drawerContainerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
                                drawerContentColor = MaterialTheme.colorScheme.onSurface,
                                drawerTonalElevation = 0.dp,
                                drawerShape = RoundedCornerShape(0.dp),
                                windowInsets = WindowInsets(0, 0, 0, 0),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .widthIn(min = 240.dp, max = 320.dp)
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .windowInsetsPadding(
                                                WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical),
                                            )
                                            .padding(vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                     ) {
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(terminalStatus ?: stringResource(R.string.tool_terminal),
                                            Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, maxLines = 2)
                                        var terminalMenu by remember { mutableStateOf(false) }
                                        Box {
                                            IconButton(onClick = { terminalMenu = true }, modifier = Modifier.testTag("terminalOverflow")) { Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options)) }
                                            AppDropdownMenu(terminalMenu, { terminalMenu = false }) {
                                                if (terminalIsPersistent) UnifiedTerminalMenuItems(persistentState, isServerConnected,
                                                    additionalApiFeatures, terminal.controller, dismiss = { terminalMenu = false },
                                                    onRename = { terminalRename = terminal.controller.renameRequest() })
                                                AppDropdownMenuItem(text = { Text(stringResource(R.string.terminal_extra_keys)) },
                                                    onClick = { terminalMenu = false; terminalExtraKeysOverride = !desktopExtraKeys })
                                                AppDropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_reset)) },
                                                    onClick = { terminalMenu = false; terminal.controller.setFont(DEFAULT_TERMINAL_FONT_SIZE_SP) })
                                                AppDropdownMenuItem(text = { Text(stringResource(R.string.terminal_hide)) },
                                                    onClick = { terminalMenu = false; isTerminalMode = false; terminalDocked = false })
                                            }
                                        }
                                    }
                                     LazyColumn(
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        items(terminalTabs, key = { it.id }) { tab ->
                                            val selected = tab.id == activeTerminalTabId
                                            val drawerItemShape = RoundedCornerShape(12.dp)
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(drawerItemShape)
                                                    .then(
                                                        if (isAmoled && selected) {
                                                            Modifier.border(
                                                                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                                                drawerItemShape
                                                            )
                                                        } else Modifier
                                                    )
                                            ) {
                                                NavigationDrawerItem(
                                                    label = {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                                        ) {
                                                            Column(
                                                                modifier = Modifier.weight(1f),
                                                                verticalArrangement = Arrangement.spacedBy(3.dp)
                                                            ) {
                                                                Text(
                                                                    text = tab.title,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    style = MaterialTheme.typography.titleMedium,
                                                                    fontWeight = FontWeight.SemiBold
                                                                 )
                                                                Text(stringResource(if (tab.persistent) R.string.terminal_scope_session else R.string.terminal_scope_workspace),
                                                                    style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                                                 if (tab.showConnectionStatus) {
                                                                    val statusText = stringResource(terminalTabStateLabel(tab.state))
                                                                    Surface(
                                                                        shape = RoundedCornerShape(999.dp),
                                                                        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                                                                    ) {
                                                                        Row(
                                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                                                            verticalAlignment = Alignment.CenterVertically,
                                                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                                                        ) {
                                                                            if (tab.connectionBusy) {
                                                                                dev.minios.ocremote.ui.components.ConnectionIndicator(
                                                                                    modifier = Modifier.size(8.dp),
                                                                                    strokeWidth = 1.5.dp,
                                                                                )
                                                                            } else {
                                                                                Box(
                                                                                    modifier = Modifier
                                                                                        .size(6.dp)
                                                                                        .background(
                                                                                            MaterialTheme.colorScheme.error,
                                                                                            CircleShape,
                                                                                        )
                                                                                )
                                                                            }
                                                                            Text(
                                                                                text = statusText,
                                                                                style = MaterialTheme.typography.labelSmall,
                                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                            if (tab.recoveryAction != TerminalRecoveryAction.None) {
                                                                val recoveryDescription = stringResource(
                                                                    terminalRecoveryLabel(tab.recoveryAction),
                                                                )
                                                                IconButton(
                                                                    onClick = {
                                                                        terminal.recover(tab.id) { ok ->
                                                                            if (!ok) {
                                                                                coroutineScope.launch {
                                                                                    snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed))
                                                                                }
                                                                            }
                                                                        }
                                                                    },
                                                                    modifier = Modifier
                                                                        .size(48.dp)
                                                                        .then(
                                                                            if (isAmoled) {
                                                                                Modifier.border(
                                                                                    1.dp,
                                                                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                                                                    CircleShape,
                                                                                )
                                                                            } else Modifier
                                                                        ),
                                                                    colors = IconButtonDefaults.iconButtonColors(
                                                                        containerColor = if (isAmoled) {
                                                                            Color.Black
                                                                        } else {
                                                                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                                                                        }
                                                                    )
                                                                ) {
                                                                    Icon(
                                                                        Lucide.RefreshCw,
                                                                        contentDescription = recoveryDescription,
                                                                    )
                                                                }
                                                            }
                                                            IconButton(
                                                                onClick = { requestTerminalRemoval(tab.id) },
                                                                modifier = Modifier
                                                                    .size(48.dp)
                                                                    .then(
                                                                        if (isAmoled) {
                                                                            Modifier.border(
                                                                                1.dp,
                                                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                                                                CircleShape,
                                                                            )
                                                                        } else Modifier
                                                                    ),
                                                                colors = IconButtonDefaults.iconButtonColors(
                                                                    containerColor = if (isAmoled) {
                                                                        Color.Black
                                                                    } else {
                                                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                                                    }
                                                                )
                                                            ) {
                                                                Icon(
                                                                    Lucide.X,
                                                                    contentDescription = stringResource(R.string.chat_terminal_close_tab),
                                                                )
                                                            }
                                                        }
                                                    },
                                                    selected = selected,
                                                    shape = drawerItemShape,
                                                    colors = NavigationDrawerItemDefaults.colors(
                                                        selectedContainerColor = if (isAmoled) {
                                                            Color.Black
                                                        } else {
                                                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                                                        },
                                                        unselectedContainerColor = if (isAmoled) Color.Black else Color.Transparent,
                                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                                        unselectedTextColor = MaterialTheme.colorScheme.onSurface
                                                    ),
                                                    onClick = {
                                                        terminal.controller.select(tab.id)
                                                        coroutineScope.launch { terminalDrawerState.close() }
                                                    },
                                                    modifier = Modifier.fillMaxWidth()
                                                )
                                            }
                                        }
                                    }

                                    HorizontalDivider()

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                         AppSecondaryButton(
                                            enabled = isServerConnected && terminalReady && !terminalBusy && !persistentState.working,
                                             onClick = ::requestNewTerminal,
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp),
                                        ) {
                                            Icon(Lucide.Plus, contentDescription = null)
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(R.string.chat_terminal_new_tab))
                                        }
                                        AppSecondaryButton(
                                            onClick = {
                                                keyboardController?.show()
                                                coroutineScope.launch { terminalDrawerState.close() }
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp),
                                        ) {
                                            Icon(Lucide.Keyboard, contentDescription = null)
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(R.string.chat_terminal_keyboard))
                                        }
                                    }

                                    }

                                    if (isAmoled) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.CenterEnd)
                                                .fillMaxHeight()
                                                .width(1.dp)
                                                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                                        )
                                    }
                                }
                            }
                        }
                    ) {
                        Box(
                            modifier = Modifier
                                 .fillMaxSize()
                                 .testTag("terminalPhoneSurface")
                                 .background(Color.Black)
                                 .windowInsetsPadding(
                                     WindowInsets.safeDrawing.only(
                                         if (isServerConnected) {
                                             WindowInsetsSides.Vertical
                                         } else {
                                             WindowInsetsSides.Bottom
                                         },
                                     ),
                                 ),
                         ) {
                            Column(Modifier.fillMaxSize()) {
                                TerminalConnectionStatus(terminalStatus, activeTerminalTab, isServerConnected && terminalReady && !terminalBusy,
                                    onRecover = { id -> terminal.recover(id) { ok ->
                                        if (!ok) coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed)) }
                                    } },
                                    onOpen = { coroutineScope.launch { terminalDrawerState.open() } })
                                key(activeTerminalTabId) {
                                    val renderedTerminalId = activeTerminalTabId
                                    SessionTerminalInline(
                                        emulator = terminal.controller.emulator,
                                        terminalVersion = terminalVersion,
                                        connected = terminalConnected,
                                        focusRequester = terminalFocusRequester,
                                        onSendInput = { if (terminal.controller.activeId.value == renderedTerminalId) sendTerminalChunk(it) },
                                        onPaste = ::pasteClipboardToTerminal,
                                        onSendRawInput = { text -> renderedTerminalId?.let { terminal.sendTo(it, text) } },
                                        onInputFocusChange = { if (terminal.controller.activeId.value == renderedTerminalId) terminalInputFocused = it },
                                        onResize = { cols, rows ->
                                            renderedTerminalId?.let { terminal.controller.resizeTo(it, cols, rows) }
                                        },
                                        fontSizeSp = terminalFontSizeSp,
                                        onFontSizeChange = { size ->
                                            if (terminal.controller.activeId.value == renderedTerminalId) terminal.controller.setFont(size)
                                        },
                                        contentBottomPadding = overlayHeightDp,
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                    )
                                }
                            }

                            if (showTerminalPanelHintOverlay && !terminalDrawerState.isOpen) {
                                TerminalPanelCoachmark(
                                    usesGestureNavigation = usesGestureNavigation,
                                    modifier = Modifier
                                        .align(Alignment.CenterStart)
                                        .zIndex(3f),
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .fillMaxHeight()
                                    .padding(bottom = overlayHeightDp)
                                     .width(24.dp)
                                     .testTag("terminalDrawerEdge")
                                     .zIndex(2f)
                                    .pointerInput(terminalDrawerState) {
                                        detectTapGestures(
                                            onTap = {
                                                showTerminalPanelHintOverlay = false
                                                coroutineScope.launch { terminalDrawerState.open() }
                                            },
                                            onLongPress = {
                                                if (!terminalDrawerState.isOpen) {
                                                    showTerminalPanelHintOverlay = false
                                                    coroutineScope.launch { terminalDrawerState.open() }
                                                }
                                            }
                                        )
                                    }
                                    .pointerInput(terminalDrawerState) {
                                        var dragged = 0f
                                        val openThreshold = 32.dp.toPx()
                                        detectHorizontalDragGestures(
                                            onHorizontalDrag = { _, dragAmount ->
                                                if (terminalDrawerState.isOpen) return@detectHorizontalDragGestures
                                                dragged += dragAmount
                                                if (dragged > openThreshold) {
                                                    showTerminalPanelHintOverlay = false
                                                    coroutineScope.launch { terminalDrawerState.open() }
                                                    dragged = 0f
                                                }
                                            },
                                            onDragEnd = { dragged = 0f },
                                            onDragCancel = { dragged = 0f }
                                        )
                                    }
                            ) {
                                if (showTerminalPanelHintOverlay && !terminalDrawerState.isOpen) {
                                    TerminalPanelEdgeHighlight(modifier = Modifier.fillMaxSize())
                                }
                            }

                        if (desktopExtraKeys) TerminalKeyboardOverlay(
                            connected = terminalConnected,
                            ctrlLatched = terminalCtrlLatched,
                            altLatched = terminalAltLatched,
                            cursorApp = terminal.controller.emulator.cursorKeysApplicationMode,
                            onToggleDrawer = { coroutineScope.launch { terminalDrawerState.apply { if (isOpen) close() else open() } } },
                            onToggleCtrl = { terminalCtrlLatched = !terminalCtrlLatched },
                            onToggleAlt = { terminalAltLatched = !terminalAltLatched },
                            onSendInput = ::sendTerminalChunk,
                            onCtrlC = { terminal.send("\u0003") },
                            onClear = { terminal.controller.clear() },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .zIndex(1f)
                                    .fillMaxWidth()
                                    .onSizeChanged { terminalOverlayHeightPx = it.height }
                            )

                        }
                    }
                }
                (state.historyError != null || uiState.error != null) &&
                    uiState.messages.isEmpty() && isServerConnected -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset(y = (padding.calculateTopPadding() - padding.calculateBottomPadding()) / 2)
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Lucide.TriangleAlert,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        ErrorPayloadContent(
                            text = state.historyError ?: uiState.error ?: stringResource(R.string.session_unknown_error),
                            textStyle = MaterialTheme.typography.bodyLarge,
                            textColor = MaterialTheme.colorScheme.error,
                        )
                        if (state.historyError != null) AppPrimaryButton(onClick = history.retry) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
                showHistorySkeleton || (showHistoryOverlay && messageCount == 0) -> Unit
                uiState.messages.isEmpty() && (historyLoaded || state.sessionId.isBlank()) -> {
                    if (timeline.hasOlderMessages) {
                        Box(
                            Modifier.align(Alignment.Center)
                                .offset(y = (padding.calculateTopPadding() - padding.calculateBottomPadding()) / 2)
                                .padding(32.dp),
                        ) {
                            AppPrimaryButton(
                                onClick = history.loadOlder,
                                enabled = isServerConnected && !uiState.isLoadingOlder,
                            ) {
                                Text(stringResource(R.string.chat_load_earlier))
                            }
                        }
                    }
                }
                uiState.messages.isNotEmpty() || pendingInteractions.isNotEmpty() -> {
                    val messageSpacing = if (LocalCompactMessages.current) 4.dp else 12.dp
                    if (BuildConfig.DEBUG) DisposableEffect(Unit) {
                        ChatTouchTraceWindow.attach()
                        onDispose { ChatTouchTraceWindow.detach() }
                    }
                    LazyColumn(
                        state = listState,
                        userScrollEnabled = historyReveal == null,
                        modifier = Modifier.fillMaxSize().then(chatWidthModifier).haze(chatHaze).testTag("chat-history-list")
                            .nestedScroll(readingScroll).chatTouchTrace("timeline"),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp,
                            top = timelinePadding.calculateTopPadding() + 8.dp,
                            bottom = timelinePadding.calculateBottomPadding() + 8.dp),
                        verticalArrangement = Arrangement.spacedBy(messageSpacing)
                    ) {
                        // "Load earlier messages" button at the top
                        if (uiState.hasOlderMessages) {
                            historyItem(historyReveal, key = "load_older") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (timeline.isLoadingOlder) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            dev.minios.ocremote.ui.components.LoadingIndicator(
                                                modifier = Modifier.size(18.dp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = stringResource(R.string.chat_loading_earlier),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    } else {
                                        TextButton(onClick = history.loadOlder) {
                                            Text(stringResource(R.string.chat_load_earlier))
                                        }
                                    }
                                }
                            }
                        }

                        items(chatTurns, key = { it.key }) { chatTurn ->
                            val chatMessage = chatTurn.messages.first()
                            // Detect compaction trigger messages (user messages with Part.Compaction)
                            val isCompactionTrigger = chatMessage.isUser && chatMessage.pendingInboxDelivery == null &&
                                chatMessage.parts.any { it is Part.Compaction }

                            // Show compact system-style divider for compaction triggers.
                            if (isCompactionTrigger) {
                                var showRevertDialog by remember { mutableStateOf(false) }

                                if (showRevertDialog) {
                                    RevertConfirmationDialog(
                                        onDismiss = { showRevertDialog = false },
                                        onConfirm = {
                                            showRevertDialog = false
                                            history.revert(chatMessage.message.id) { ok ->
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        if (ok) context.getString(R.string.chat_message_reverted) else context.getString(R.string.chat_message_revert_failed)
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }

                                ChatHistoryField(historyReveal, chatTurn.key) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp, horizontal = 32.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        HorizontalDivider(
                                            modifier = Modifier.weight(1f),
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                                        )
                                        Text(
                                            text = stringResource(R.string.chat_summarized),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            modifier = Modifier.padding(horizontal = 12.dp),
                                        )
                                        Box(
                                            modifier = Modifier.size(48.dp).clickable { showRevertDialog = true },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                undoIcon(),
                                                contentDescription = stringResource(R.string.chat_revert),
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                            )
                                        }
                                        HorizontalDivider(
                                            modifier = Modifier.weight(1f),
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                                        )
                                    }
                                }
                                return@items
                            }

                            ChatMessageBubble(
                                chatMessages = chatTurn.messages,
                                historyHandoff = historyReveal,
                                historyKey = chatTurn.key,
                                onNavigateToChildSession = { navigateChildSession(ChildSessionRequest(it, requireActiveAgent = false)) },
                                onOpenSessionMention = onNavigateToChildSession,
                                inboxOwner = state.workspaceKey,
                                inboxWorking = chatMessage.message.id in state.inboxActions,
                                inboxConnected = isServerConnected,
                                onInboxAction = { delivery, cancel ->
                                    history.updateInbox(chatMessage.message.id, delivery, cancel) { success ->
                                        if (!success) coroutineScope.launch {
                                            snackbarHostState.showSnackbar(context.getString(R.string.chat_inbox_action_failed))
                                        }
                                    }
                                },
                                onRevert = if (chatMessage.isRevertibleUserPrompt) {
                                    {
                                        history.revert(chatMessage.message.id) { ok ->
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar(
                                                    if (ok) context.getString(R.string.chat_message_reverted) else context.getString(R.string.chat_message_revert_failed)
                                                )
                                            }
                                        }
                                    }
                                } else null,
                                onCopyText = {
                                    history.copyText(chatClipboardText(chatTurn.messages.asSequence().flatMap { it.parts }))
                                }
                            )
                        }

                        // Revert banner
                        if (timeline.revert != null) {
                            historyItem(historyReveal, key = "revert_banner") {
                                RevertBanner(onRedo = {
                                    history.redo { ok ->
                                        coroutineScope.launch {
                                            snackbarHostState.showSnackbar(
                                                if (ok) context.getString(R.string.chat_messages_restored) else context.getString(R.string.chat_message_redo_failed)
                                            )
                                        }
                                    }
                                })
                            }
                        }

                        val timelineInteractions = timeline.pendingInteractions
                        timelineInteractions.firstOrNull()?.takeIf { isServerConnected }?.let { interaction ->
                            historyItem(historyReveal, key = "pending_${interaction::class.simpleName}_${interaction.sessionId}_${interaction.id}") {
                                val position = if (timelineInteractions.size > 1) {
                                    stringResource(R.string.pending_request_position, 1, timelineInteractions.size)
                                } else null
                                when (interaction) {
                                    is PendingInteraction.Permission -> PermissionCard(
                                        permission = interaction.request,
                                        position = position,
                                        onReply = { reply, onResult ->
                                            history.replyToPermission(
                                                interaction.sessionId,
                                                interaction.id,
                                                reply,
                                            ) { success ->
                                                onResult(success)
                                                if (!success) coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        context.getString(R.string.pending_request_reply_failed),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                    is PendingInteraction.Question -> if (interaction.request.questions.isEmpty()) {
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceVariant,
                                            ),
                                            border = if (isAmoledTheme()) BorderStroke(
                                                1.dp,
                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                                            ) else null,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                ) {
                                                    Text(
                                                        stringResource(R.string.chat_question_label),
                                                        style = MaterialTheme.typography.titleSmall,
                                                    )
                                                    if (position != null) {
                                                        Text(position, style = MaterialTheme.typography.labelSmall)
                                                    }
                                                }
                                                Text(
                                                    stringResource(R.string.question_unsupported_form),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                                AppPrimaryButton(
                                                    onClick = { performSessionAction(SessionMenuAction.WEB) },
                                                    modifier = Modifier.align(Alignment.End),
                                                ) {
                                                    Text(stringResource(R.string.menu_open_in_web))
                                                }
                                            }
                                        }
                                    } else QuestionCard(
                                        question = interaction.request,
                                        position = position,
                                        onSubmit = { answers, onResult ->
                                            history.replyToQuestion(
                                                interaction.sessionId,
                                                interaction.id,
                                                answers,
                                            ) { success ->
                                                onResult(success)
                                                if (!success) coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        context.getString(R.string.pending_request_reply_failed),
                                                    )
                                                }
                                            }
                                        },
                                        onReject = { onResult ->
                                            history.rejectQuestion(interaction.sessionId, interaction.id) { success ->
                                                onResult(success)
                                                if (!success) coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        context.getString(R.string.pending_request_reply_failed),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        // A stable final item lets scrollToItem clamp to the true content bottom,
                        // including spacing and padding below a tall or streaming message.
                        item(key = "conversation_bottom") {
                            Spacer(Modifier.height(4.dp))
                        }
                    }

                    // Scroll-to-bottom FAB
                    if (historyReveal == null && !isAtBottom && !autoScrollEnabled) {
                        ChatScrollToBottomButton(
                            onClick = {
                                coroutineScope.launch {
                                    val lastIndex = listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1
                                    listState.scrollToItem(lastIndex)
                                    autoScrollEnabled = true
                                }
                            },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = padding.calculateBottomPadding() + 8.dp),
                        )
                    }
                }
            }
            if (showEmptyHistoryExit || (showHistoryOverlay && (isServerConnected || bannerHeightPx > 0))) {
                ChatHistoryOverlay(
                    handoff = chatHistoryHandoff,
                    emptyExit = showEmptyHistoryExit,
                    announceLoading = isServerConnected && !showEmptyHistoryExit,
                    blockHistoryInput = historyReveal != null,
                    phase = skeletonPhase,
                    padding = PaddingValues(
                        top = (padding.calculateTopPadding() - if (isServerConnected) bannerInset
                            else with(LocalDensity.current) { bannerHeightPx.toDp() }).coerceAtLeast(0.dp),
                        bottom = padding.calculateBottomPadding(),
                    ),
                    maxContentWidth = chatWidthLimit,
                    modifier = Modifier.matchParentSize(),
                )
            }
            if (!isTerminalMode && refreshingHistory && !showHistoryOverlay) {
                val top = padding.calculateTopPadding()
                val label = stringResource(R.string.chat_history_loading)
                AppLoadingEdge(
                    active = true,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = top).then(chatWidthModifier)
                        .testTag("chat-history-refresh").progressSemantics()
                        .semantics { contentDescription = label },
                )
            }
        }
        if (showDockedTerminal) {
            TerminalPaneDivider { delta ->
                    terminalPaneFraction = (terminalPaneFraction - delta / workspaceWidthPx).coerceIn(0.25f, 0.65f)
            }
            DesktopTerminal(Modifier.weight(terminalPaneFraction).fillMaxHeight().padding(top = padding.calculateTopPadding()))
        }
        }
    }

    // Model picker dialog
    if (showModelPicker) {
        ModelPickerDialog(
            providers = uiState.providers,
            selectedProviderId = uiState.selectedProviderId,
            selectedModelId = uiState.selectedModelId,
            onSelect = { providerId, modelId ->
                composer.selectModel(providerId, modelId)
                showModelPicker = false
            },
            onManageModels = {
                showModelPicker = false
                session.manageModels()
            },
            onDismiss = { showModelPicker = false },
            selectedVariant = uiState.selectedVariant,
            onSelectVariant = composer.selectVariant,
        )
    }

    if (showAttachmentOptions) {
        val sheetColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface
        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        val sheetBorderColor = MaterialTheme.colorScheme.outlineVariant
        ModalBottomSheet(
            onDismissRequest = { showAttachmentOptions = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = null,
            shape = sheetShape,
            containerColor = sheetColor,
            tonalElevation = 0.dp,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (isAmoled) {
                            Modifier.drawBehind {
                                val strokeWidth = 1.dp.toPx()
                                val edge = strokeWidth / 2
                                val radius = 28.dp.toPx()
                                val outline = Path().apply {
                                    moveTo(edge, size.height)
                                    lineTo(edge, radius)
                                    arcTo(
                                        rect = Rect(edge, edge, radius * 2 - edge, radius * 2 - edge),
                                        startAngleDegrees = 180f,
                                        sweepAngleDegrees = 90f,
                                        forceMoveTo = false,
                                    )
                                    lineTo(size.width - radius, edge)
                                    arcTo(
                                        rect = Rect(
                                            size.width - radius * 2 + edge,
                                            edge,
                                            size.width - edge,
                                            radius * 2 - edge,
                                        ),
                                        startAngleDegrees = 270f,
                                        sweepAngleDegrees = 90f,
                                        forceMoveTo = false,
                                    )
                                    lineTo(size.width - edge, size.height)
                                }
                                drawPath(
                                    path = outline,
                                    color = sheetBorderColor,
                                    style = Stroke(strokeWidth),
                                )
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 8.dp)) {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BottomSheetDefaults.DragHandle()
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AttachmentSourceCard(
                            icon = Lucide.Camera,
                            title = stringResource(R.string.chat_attach_camera),
                            onClick = {
                                showAttachmentOptions = false
                                attachments.takePhoto()
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.Image,
                            title = stringResource(R.string.chat_attach_photo),
                            description = stringResource(R.string.chat_attach_photo_hint),
                            onClick = {
                                showAttachmentOptions = false
                                attachments.pickPhotos()
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.File,
                            mirrorIconForRtl = true,
                            title = stringResource(R.string.chat_attach_device_file),
                            description = stringResource(R.string.chat_attach_device_file_hint),
                            onClick = {
                                showAttachmentOptions = false
                                attachments.pickDocuments()
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.FolderOpen,
                            title = stringResource(R.string.chat_attach_project_file),
                            description = stringResource(R.string.chat_attach_project_file_hint),
                            onClick = {
                                showAttachmentOptions = false
                                inputMode = ChatInputMode.NORMAL.name
                                val updated = if (inputText.text.isBlank()) "@" else inputText.text + " @"
                                inputText = TextFieldValue(updated, TextRange(updated.length))
                                composer.updateDraftText(updated)
                                composer.searchFiles("")
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.MapPin,
                            title = stringResource(R.string.chat_attach_location),
                            description = stringResource(R.string.chat_attach_location_hint),
                            onClick = {
                                showAttachmentOptions = false
                                attachments.attachLocation()
                            },
                        )
                    }
                }
            }
        }
    }

    if (showSubagentContextDetails) {
        ContextUsageDialog(
            usage = uiState.contextUsage,
            contextWindow = uiState.contextWindow,
            onDismiss = { showSubagentContextDetails = false },
        )
    }

    if (showRenameDialog) {
        SessionRenameDialog(uiState.sessionTitle, enabled = isServerConnected, onDismiss = { showRenameDialog = false }) { title ->
            if (isServerConnected && showRenameDialog) {
                showRenameDialog = false
                session.rename(title) { ok ->
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(
                            if (ok) context.getString(R.string.chat_session_renamed) else context.getString(R.string.chat_session_rename_failed)
                        )
                    }
                }
            }
        }
    }

    // Send confirmation dialog
    if (showSendConfirmDialog) {
        ChatDialog(onDismiss = {
                showSendConfirmDialog = false
                pendingSendAction = null
            }) {
            Text(stringResource(R.string.settings_confirm_send_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.settings_confirm_send_body))
            Spacer(Modifier.height(20.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppSecondaryButton(onClick = {
                    showSendConfirmDialog = false
                    pendingSendAction = null
                }) {
                    Text(stringResource(R.string.cancel))
                }
                AppPrimaryButton(onClick = {
                    showSendConfirmDialog = false
                    pendingSendAction?.invoke()
                    pendingSendAction = null
                }) {
                    Text(stringResource(R.string.settings_send))
                }
            }
        }
    }
    } // CompositionLocalProvider
}

@Composable
internal fun ChatScrollToBottomButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val amoled = isAmoledTheme()
    val shape = FloatingActionButtonDefaults.smallShape
    SmallFloatingActionButton(
        onClick = onClick,
        modifier = modifier,
        shape = shape,
        containerColor = if (amoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        elevation = if (amoled) FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp)
            else FloatingActionButtonDefaults.elevation(),
    ) {
        // Outline the 40dp painted face, not the FAB's larger minimum touch target.
        Box(Modifier.size(40.dp).appPopupBorder(shape), contentAlignment = Alignment.Center) {
            Icon(Lucide.ChevronDown, stringResource(R.string.chat_scroll_bottom), Modifier.size(20.dp))
        }
    }
}

@Composable
private fun AttachmentSourceCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    mirrorIconForRtl: Boolean = false,
    title: String,
    description: String? = null,
    onClick: () -> Unit,
) {
    val isAmoled = isAmoledTheme()
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = RoundedCornerShape(13.dp),
                color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.primaryContainer,
                border = if (isAmoled) {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.72f))
                } else null,
                modifier = Modifier.size(46.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier
                            .size(23.dp)
                            .then(if (mirrorIconForRtl) Modifier.mirrorForRtl() else Modifier),
                        tint = if (isAmoled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                )
                if (description != null) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = forwardIcon(),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
            )
        }
    }
}

@Composable
private fun ChatDialog(
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            content = content,
        )
    }
}

@Composable
internal fun RevertConfirmationDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    ChatDialog(onDismiss = onDismiss) {
        Text(
            stringResource(R.string.chat_revert_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.chat_revert_message))
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            AppSecondaryButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
            AppSecondaryButton(onClick = onConfirm, destructive = true) {
                Text(stringResource(R.string.chat_revert))
            }
        }
    }
}

/**
 * Banner shown when messages have been reverted.
 * Tapping restores (redo) the reverted messages.
 */
@Composable
private fun RevertBanner(onRedo: () -> Unit) {
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    val isAmoled = isAmoledTheme()
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isAmoled) Color.Black else colors.primaryContainer.copy(alpha = 0.6f),
        border = if (isAmoled) appAmoledBorder() else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics { role = Role.Button }
            .clickable { performHaptic(hapticView, hapticOn); onRedo() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                undoIcon(),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (isAmoled) colors.primary else colors.onPrimaryContainer
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.chat_messages_reverted),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isAmoled) colors.onSurface else colors.onPrimaryContainer
                )
                Text(
                    text = stringResource(R.string.chat_tap_restore),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isAmoled) colors.onSurfaceVariant else colors.onPrimaryContainer.copy(alpha = 0.7f)
                )
            }
            Icon(
                Lucide.History,
                contentDescription = stringResource(R.string.chat_restore),
                modifier = Modifier.size(20.dp),
                tint = if (isAmoled) colors.primary else colors.onPrimaryContainer
            )
        }
    }
}

/**
 * Compact horizontal row of image thumbnails with tap-to-preview.
 */
@Composable
internal fun ImageThumbnailRow(
    imageFiles: List<Part.File>,
) {
    var previewIndex by remember { mutableStateOf(-1) }
    val requestSaveImage = LocalImageSaveRequest.current
    val appCacheDirectory = LocalContext.current.cacheDir
    val loader = LocalMediaImageLoader.current
    val saveMedia = LocalMediaSaveRequest.current
    val connected = LocalMediaConnected.current
    val resolvedFiles = imageFiles.map { file ->
        if (dev.minios.ocremote.data.api.mediaReferenceHash(file.url) == null) file
        else key(file.id, file.url) {
            val resolved by produceState<Part.File?>(null, file.url, connected) {
                loader(requireNotNull(file.url))?.let { value = file.copy(url = it) }
            }
            resolved ?: file
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for ((index, file) in resolvedFiles.withIndex()) {
            val imageModel = remember(file.url, appCacheDirectory) {
                partFileImageModel(file, appCacheDirectory)
            }

            if (imageModel != null) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = file.filename ?: stringResource(R.string.chat_image),
                    modifier = Modifier
                        .size(80.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { previewIndex = index },
                    contentScale = ContentScale.Crop
                )
            } else {
                // Fallback placeholder for failed decode
                Box(
                    modifier = Modifier
                        .size(80.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable(enabled = connected && dev.minios.ocremote.data.api.mediaReferenceHash(file.url) != null) { saveMedia(file) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (dev.minios.ocremote.data.api.mediaReferenceHash(file.url) != null) Lucide.Download else Lucide.ImageOff,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    )
                }
            }
        }
    }

    // Fullscreen image preview dialog
    if (previewIndex >= 0 && previewIndex < imageFiles.size) {
        val file = resolvedFiles[previewIndex]
        val imageBytes = remember(file.url, appCacheDirectory) {
            decodePartFileBytes(file, appCacheDirectory)
        }
        val imageModel = remember(file.url, appCacheDirectory) {
            partFileImageModel(file, appCacheDirectory)
        }

        if (imageModel != null) {
            ImagePreviewDialog(
                imageModel = imageModel,
                contentDescription = file.filename ?: stringResource(R.string.chat_image),
                onDismiss = { previewIndex = -1 },
                onSave = {
                    if (imageBytes != null) {
                        requestSaveImage(imageBytes, file.mime, file.filename)
                    }
                },
            )
        }
    }
}

@Composable
internal fun mediaImageModel(uri: String): Any? {
    if (dev.minios.ocremote.data.api.mediaReferenceHash(uri) == null) return null
    val loader = LocalMediaImageLoader.current
    val connected = LocalMediaConnected.current
    val cache = LocalContext.current.cacheDir
    val path by produceState<String?>(null, uri, connected) { value = loader(uri) }
    return path?.let { resolveCachedMessageImage(it, cache) }
}

@Composable
internal fun ImagePreviewDialog(
    imageModel: Any,
    contentDescription: String?,
    onDismiss: () -> Unit,
    onSave: (() -> Unit)? = null,
) {
    val desktop = LocalSettingsDesktopLayout.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val viewport = if (desktop) Modifier else {
            ResizeFloatingDialogForIme()
            Modifier.heightIn(max = rememberVisibleWindowSize().height)
        }
        Box(viewport.fillMaxSize().background(Color.Black)) {
            Column(Modifier.fillMaxSize()) {
                ImagePreviewViewport(imageModel, contentDescription, Modifier.fillMaxWidth().weight(1f))
                if (!desktop) {
                    ImagePreviewActions(
                        onDismiss = onDismiss,
                        onSave = onSave,
                        modifier = Modifier.align(Alignment.End).windowInsetsPadding(
                            WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                        ),
                        buttonSize = 48.dp,
                    )
                }
            }
            if (desktop) {
                ImagePreviewActions(
                    onDismiss = onDismiss,
                    onSave = onSave,
                    modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding(),
                    buttonSize = 40.dp,
                )
            }
        }
    }
}

@Composable
private fun ImagePreviewViewport(imageModel: Any, contentDescription: String?, modifier: Modifier) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier = modifier
            .clipToBounds()
            .pointerInput(imageModel) {
                detectTapGestures(
                    onDoubleTap = { tapPosition ->
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2f
                            offset = Offset(
                                x = size.width / 2f - tapPosition.x,
                                y = size.height / 2f - tapPosition.y,
                            )
                        }
                    },
                )
            }
            .pointerInput(imageModel) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val previousScale = scale
                    val newScale = (previousScale * zoom).coerceIn(1f, 5f)
                    if (newScale == 1f) {
                        scale = 1f
                        offset = Offset.Zero
                        return@detectTransformGestures
                    }

                    val appliedZoom = newScale / previousScale
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val requestedOffset = offset * appliedZoom + (center - centroid) * (appliedZoom - 1f) + pan
                    val maxOffsetX = size.width * (newScale - 1f) / 2f
                    val maxOffsetY = size.height * (newScale - 1f) / 2f
                    offset = Offset(
                        x = requestedOffset.x.coerceIn(-maxOffsetX, maxOffsetX),
                        y = requestedOffset.y.coerceIn(-maxOffsetY, maxOffsetY),
                    )
                    scale = newScale
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = imageModel,
            contentDescription = contentDescription,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
            contentScale = ContentScale.Fit,
        )
    }
}

@Composable
private fun ImagePreviewActions(
    onDismiss: () -> Unit,
    onSave: (() -> Unit)?,
    modifier: Modifier,
    buttonSize: Dp,
) {
    Row(
        modifier = modifier.padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onSave != null) {
            ImagePreviewAction(Lucide.Download, stringResource(R.string.chat_save_image), buttonSize, onSave)
        }
        ImagePreviewAction(Lucide.X, stringResource(R.string.close), buttonSize, onDismiss)
    }
}

@Composable
private fun ImagePreviewAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    size: Dp,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color.Black.copy(alpha = 0.58f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.32f)),
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(size)) {
            Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
internal fun FileCard(file: Part.File) {
    // Images are handled by ImageThumbnailRow, so FileCard only handles non-image files
    FileCardFallback(file)
}

@Composable
private fun FileCardFallback(file: Part.File) {
    val saveMedia = LocalMediaSaveRequest.current
    val connected = LocalMediaConnected.current
    val isAmoled = isAmoledTheme()
    val containerColor = if (isAmoled) {
        Color.Black
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val borderColor = if (isAmoled) {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f)
    }
    val contentColor = if (isAmoled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Lucide.Paperclip,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = file.filename
                    ?: file.url?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: file.mime,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (dev.minios.ocremote.data.api.mediaReferenceHash(file.url) != null) IconButton(onClick = { saveMedia(file) }, enabled = connected) {
                Icon(Lucide.Download, stringResource(R.string.workspace_download_file))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PermissionCard(
    permission: SseEvent.PermissionAsked,
    position: String?,
    onReply: (reply: String, onResult: (Boolean) -> Unit) -> Unit,
) {
    val isAmoled = isAmoledTheme()
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    val containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.tertiaryContainer
    val contentColor = if (isAmoled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onTertiaryContainer
    var submitting by remember(permission.sessionId, permission.id) { mutableStateOf(false) }
    var confirmAlways by remember(permission.sessionId, permission.id) { mutableStateOf(false) }
    val alwaysLabel = stringResource(R.string.permission_allow_always)

    if (confirmAlways) {
        AppSettingsDialog(
            title = stringResource(R.string.permission_always_confirm_title),
            onDismissRequest = { confirmAlways = false },
            actions = {
                AppSecondaryButton(onClick = { confirmAlways = false }) {
                    PermissionActionLabel(stringResource(R.string.cancel))
                }
                AppPrimaryButton(onClick = {
                    if (confirmAlways && !submitting) {
                        confirmAlways = false
                        submitting = true
                        onReply("always") { submitting = false }
                    }
                }) {
                    PermissionActionLabel(alwaysLabel)
                }
            },
        ) {
            Text(stringResource(R.string.permission_always_confirm_message))
            if (permission.always.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.permission_always_scope, permission.always.joinToString(", ")),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = containerColor
        ),
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)) else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Lucide.Shield,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (isAmoled) MaterialTheme.colorScheme.tertiary else contentColor
                )
                Text(
                    text = stringResource(R.string.permission_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = contentColor
                )
                if (position != null) {
                    Text(position, style = MaterialTheme.typography.labelSmall, color = contentColor.copy(alpha = 0.7f))
                }
            }
            Text(
                text = permission.permission,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor
            )
            if (permission.patterns.isNotEmpty()) {
                Text(
                    text = permission.patterns.joinToString(", "),
                    style = CodeTypography.copy(
                        fontSize = 11.sp,
                        color = contentColor.copy(alpha = 0.7f)
                    ),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val actions: @Composable (Modifier) -> Unit = { actionModifier ->
                AppSecondaryButton(
                    modifier = actionModifier,
                    onClick = {
                        performHaptic(hapticView, hapticOn)
                        submitting = true
                        onReply("reject") { submitting = false }
                    },
                    enabled = !submitting,
                    destructive = true,
                ) {
                    PermissionActionLabel(stringResource(R.string.permission_deny))
                }
                AppSecondaryButton(
                    modifier = actionModifier,
                    onClick = {
                        performHaptic(hapticView, hapticOn)
                        submitting = true
                        onReply("once") { submitting = false }
                    },
                    enabled = !submitting,
                ) {
                    PermissionActionLabel(stringResource(R.string.permission_allow_once))
                }
                AppPrimaryButton(
                    modifier = actionModifier,
                    onClick = { performHaptic(hapticView, hapticOn); confirmAlways = true },
                    enabled = !submitting,
                ) {
                    PermissionActionLabel(alwaysLabel)
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 300.dp * LocalDensity.current.fontScale) {
                    // FlowRow's intrinsic widths can under-measure enlarged localized labels.
                    // Keep the same action order and allow each label the entire row when narrow.
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        actions(Modifier.fillMaxWidth().heightIn(min = 48.dp))
                    }
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) { actions(Modifier) }
                }
            }
        }
    }
}

@Composable
private fun PermissionActionLabel(label: String) {
    // Report the same paragraph to accessibility that is painted. Compose's String fast path
    // reconstructs it from the maximum available width, even for a wrap-content text node.
    Text(remember(label) { AnnotatedString(label) }, textAlign = TextAlign.Center)
}

internal fun isWorkingSessionStatus(status: SessionStatus): Boolean =
    status is SessionStatus.Busy || status is SessionStatus.Retry

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatSessionBottomBar(
    conversation: ChatUiState,
    terminalMode: Boolean,
    collapse: Float,
    commands: BackgroundCommandsState,
    backgroundWork: BackgroundWorkPanelState,
    backgroundModifier: Modifier,
    chatWidthModifier: Modifier,
    modifier: Modifier = Modifier,
    composer: @Composable (working: Boolean) -> Unit,
) {
    if (terminalMode) return
    val showComposer = conversation.parentSessionId == null
    val runningTool = remember(conversation.messages) {
        conversation.messages.any { message ->
            message.parts.any { it is Part.Tool && it.state is ToolState.Running }
        }
    }
    val working = isWorkingSessionStatus(conversation.sessionStatus) || runningTool
    val activity = composerActivity(conversation.sessionLoaded, terminalMode, working,
        conversation.activeBackgroundSubagentCount)
    val foreground = activity == ComposerActivity.FOREGROUND
    val reading = collapse.coerceIn(0f, 1f)
    val subagents = conversation.activeBackgroundSubagentCount
    val showCommands = showBackgroundCommandActivity(
        conversation.sessionLoaded, terminalMode, commands,
    )
    val showBadges = conversation.sessionLoaded && (subagents > 0 || showCommands)
    if (!showComposer && !foreground && !showBadges) return

    val density = LocalDensity.current
    val navigationBars = WindowInsets.navigationBarsIgnoringVisibility
    val horizontalInsets = navigationBars.only(WindowInsetsSides.Horizontal)
    // Transfer the disappearing composer's share of the inset to the persistent activity.
    // The safe space stays stable when immersive mode hides or transiently shows navigation.
    val insetFraction = if (showComposer) reading else 1f
    val bottomInset = with(density) { (navigationBars.getBottom(this) * insetFraction).toDp() }
    // Scaffold anchors this slot to the bottom. Reveal the full-size content from its
    // top edge so it travels upwards and history gains its bottom inset on the same frames.
    AnimatedVisibility(
        visible = conversation.sessionLoaded,
        enter = expandVertically(animationSpec = tween(240), expandFrom = Alignment.Top),
        exit = ExitTransition.None,
    ) {
        Column(modifier) {
            if (showBadges) {
                // Measure the floating row for Scaffold's history padding, but give it no background
                // or touch handler. Only the chips intercept touches over the conversation.
                Box(Modifier.zIndex(1f).then(chatWidthModifier).windowInsetsPadding(horizontalInsets)) {
                    androidx.compose.runtime.CompositionLocalProvider(LocalFloatingBadgeBackground provides backgroundModifier) {
                        BackgroundWorkActivityRow(
                            agents = conversation.activeBackgroundSubagents,
                            commands = if (terminalMode) BackgroundCommandsState() else commands,
                            panel = backgroundWork,
                        )
                    }
                }
            }
            if (showComposer || foreground) {
                ChatBottomPanel(
                    collapse = reading,
                    elevated = showComposer,
                    backgroundModifier = backgroundModifier,
                    persistentBottomPadding = if (foreground) bottomInset else 0.dp,
                    persistentContent = {
                        if (foreground) {
                            Column(chatWidthModifier.windowInsetsPadding(horizontalInsets)) {
                                val foregroundStatus: @Composable () -> Unit = {
                                    val retry = conversation.sessionStatus as? SessionStatus.Retry
                                    if (retry != null) RetryStatusBanner(retry) else SessionActivityRow(conversation.messages)
                                }
                                if (showComposer) ComposerStatusFrame(status = foregroundStatus) {}
                                else foregroundStatus()
                            }
                        }
                    },
                ) {
                    if (showComposer) {
                        Column(chatWidthModifier) {
                            // In idle/background-only chat the reserve still belongs to the composer.
                            if (!foreground) ComposerStatusFrame(status = null) {}
                            composer(working)
                        }
                    }
                }
            }
            if (showBadges && !foreground) Spacer(Modifier.height(bottomInset))
        }
    }
}

internal fun retryDelaySeconds(nextAtMillis: Long, nowMillis: Long): Long =
    ((nextAtMillis - nowMillis).coerceAtLeast(0) + 999) / 1_000

@Composable
private fun RetryStatusBanner(retry: SessionStatus.Retry) {
    var nowMillis by remember(retry.next) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(retry.next) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            val delayMillis = retry.next - nowMillis
            if (delayMillis <= 0) break
            kotlinx.coroutines.delay(minOf(1_000L, delayMillis))
        }
    }
    val remainingSeconds = retryDelaySeconds(retry.next, nowMillis)
    val isAmoled = isAmoledTheme()

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Lucide.RefreshCw,
                contentDescription = stringResource(R.string.sessions_retrying),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = retry.message.ifBlank { stringResource(R.string.error_unknown) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (remainingSeconds > 0) {
                        stringResource(R.string.chat_retry_waiting, remainingSeconds, retry.attempt)
                    } else {
                        stringResource(R.string.chat_retry_now, retry.attempt)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
internal fun SessionActivityRow(messages: List<ChatMessage>) {
    val tool = messages.asReversed().firstNotNullOfOrNull { message ->
        message.parts.filterIsInstance<Part.Tool>().lastOrNull { it.state is ToolState.Running }
    }
    val title = (tool?.state as? ToolState.Running)?.title
    val text = title ?: when (tool?.tool) {
        null -> stringResource(R.string.chat_tool_thinking)
        "read" -> stringResource(R.string.chat_tool_reading_file)
        "write" -> stringResource(R.string.chat_tool_writing_file)
        "edit" -> stringResource(R.string.chat_tool_editing_file)
        "bash" -> stringResource(R.string.chat_tool_running_command)
        "glob", "list" -> stringResource(R.string.chat_tool_searching_files)
        "grep" -> stringResource(R.string.chat_tool_searching_code)
        "webfetch" -> stringResource(R.string.chat_tool_fetching_url)
        "task" -> stringResource(R.string.chat_tool_running_subagent)
        "todowrite" -> stringResource(R.string.chat_tool_updating_tasks)
        else -> stringResource(R.string.chat_tool_running_tool, tool.tool)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WorkActivityPulse()
        Text(text, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Card that displays a pending question from the server.
 *
 * A standalone single choice submits immediately. Other choices are staged until Submit.
 * "Type your own answer" expands an inline text field.
 */
@Composable
internal fun QuestionCard(
    question: SseEvent.QuestionAsked,
    position: String?,
    onSubmit: (answers: List<List<String>>, onResult: (Boolean) -> Unit) -> Unit,
    onReject: (onResult: (Boolean) -> Unit) -> Unit,
) {
    question.nativeForm?.let { form ->
        NativeFormCard(form, position, onSubmit, onReject)
        return
    }
    val isAmoled = isAmoledTheme()
    val isSingle = question.questions.size == 1 && question.questions[0].multiple != true

    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current

    // Prevent multiple submissions
    var submitted by remember(question.sessionId, question.id) { mutableStateOf(false) }

    // Track answers per question
    val answersPerQuestion = remember {
        mutableStateListOf<List<String>>().apply {
            repeat(question.questions.size) { add(emptyList()) }
        }
    }

    val colors = MaterialTheme.colorScheme
    val accentColor = colors.primary

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) appPopupContainerColor() else colors.surfaceContainer,
        ),
        border = appAmoledBorder(),
        shape = AppCardShape,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    @Suppress("DEPRECATION")
                    Lucide.CircleHelp,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = accentColor
                )
                Text(
                    text = stringResource(R.string.chat_question_label),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall,
                )
                if (position != null) {
                    Text(position, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }

            // Question sections
            question.questions.forEachIndexed { index, q ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (q.header.isNotBlank()) {
                        Text(
                            text = q.header,
                            modifier = Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    Text(
                        text = q.question,
                        modifier = if (q.header.isBlank()) Modifier.semantics { heading() } else Modifier,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                val selectedLabels = if (q.multiple) remember { mutableStateListOf<String>() } else null
                Column(
                    modifier = if (q.multiple || isSingle) Modifier else Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    q.options.forEach { option ->
                        val selected = when {
                            selectedLabels != null -> option.label in selectedLabels
                            isSingle -> null
                            else -> index < answersPerQuestion.size && option.label in answersPerQuestion[index]
                        }
                        QuestionChoiceRow(
                            label = option.label,
                            description = option.description,
                            selected = selected,
                            multiple = q.multiple,
                            enabled = !submitted,
                            onClick = choice@{
                                if (submitted) return@choice
                                if (selectedLabels != null) {
                                    if (option.label in selectedLabels) {
                                        selectedLabels.remove(option.label)
                                    } else {
                                        selectedLabels.add(option.label)
                                    }
                                    if (index < answersPerQuestion.size) {
                                        answersPerQuestion[index] = selectedLabels.toList()
                                    }
                                } else {
                                    performHaptic(hapticView, hapticOn)
                                    if (isSingle) {
                                        submitted = true
                                        onSubmit(listOf(listOf(option.label))) { submitted = false }
                                    } else if (index < answersPerQuestion.size) {
                                        answersPerQuestion[index] = listOf(option.label)
                                    }
                                }
                            },
                        )
                    }
                }

                // "Type your own answer" — inline text field
                if (q.custom != false) {
                    val currentAnswers = if (index < answersPerQuestion.size) answersPerQuestion[index] else emptyList()
                    val customAnswer = currentAnswers.firstOrNull { ans -> q.options.none { it.label == ans } }
                    
                    if (customAnswer != null) {
                        // Show selected custom answer
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = appSelectedItemColor(),
                            border = BorderStroke(1.dp, if (submitted) colors.outline else accentColor),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    Lucide.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = accentColor
                                )
                                Text(
                                    text = customAnswer,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurface,
                                    modifier = Modifier.weight(1f).padding(vertical = 6.dp)
                                )
                                IconButton(
                                    onClick = {
                                        if (!submitted && index < answersPerQuestion.size) {
                                            answersPerQuestion[index] = emptyList()
                                        }
                                    },
                                    enabled = !submitted,
                                ) {
                                    Icon(
                                        Lucide.X,
                                        contentDescription = stringResource(R.string.chat_clear),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        var isEditingCustom by remember { mutableStateOf(false) }
                        var customText by remember { mutableStateOf("") }

                        if (!isEditingCustom) {
                            Surface(
                                onClick = {
                                    isEditingCustom = true
                                },
                                enabled = !submitted,
                                shape = MaterialTheme.shapes.small,
                                color = Color.Transparent,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        Lucide.Pencil,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = accentColor,
                                    )
                                    Text(
                                        text = stringResource(R.string.question_custom_answer),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = accentColor,
                                    )
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = customText,
                                onValueChange = { customText = it },
                                enabled = !submitted,
                                placeholder = {
                                    Text(
                                        stringResource(R.string.chat_type_answer),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = MaterialTheme.typography.bodyMedium,
                                shape = MaterialTheme.shapes.small,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                trailingIcon = {
                                    Row {
                                        IconButton(
                                            onClick = {
                                                val trimmed = customText.trim()
                                                if (trimmed.isNotBlank()) {
                                                    performHaptic(hapticView, hapticOn)
                                                    if (isSingle) {
                                                        submitted = true
                                                        onSubmit(listOf(listOf(trimmed))) { submitted = false }
                                                    } else {
                                                        if (index < answersPerQuestion.size) {
                                                            answersPerQuestion[index] = listOf(trimmed)
                                                        }
                                                        isEditingCustom = false
                                                        customText = "" 
                                                    }
                                                }
                                            },
                                            enabled = customText.isNotBlank() && !submitted
                                        ) {
                                            Icon(
                                                Lucide.SendHorizontal,
                                                contentDescription = stringResource(R.string.question_submit),
                                                modifier = Modifier.size(18.dp).mirrorForRtl()
                                            )
                                        }
                                        IconButton(onClick = { isEditingCustom = false; customText = "" }) {
                                            Icon(
                                                Lucide.X,
                                                contentDescription = stringResource(R.string.question_cancel),
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // Bottom actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                TextButton(
                    onClick = {
                        performHaptic(hapticView, hapticOn)
                        submitted = true
                        onReject { submitted = false }
                    },
                    enabled = !submitted
                ) {
                    Text(stringResource(R.string.chat_dismiss), style = MaterialTheme.typography.labelMedium)
                }
                if (!isSingle) {
                    AppPrimaryButton(
                        onClick = {
                            performHaptic(hapticView, hapticOn)
                            submitted = true
                            onSubmit(answersPerQuestion.map { it.toList() }) { submitted = false }
                        },
                        enabled = answersPerQuestion.any { it.isNotEmpty() } && !submitted,
                    ) {
                        Text(stringResource(R.string.question_submit), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
