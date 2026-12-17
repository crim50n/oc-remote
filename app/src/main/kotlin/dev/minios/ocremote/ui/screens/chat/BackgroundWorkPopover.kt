package dev.minios.ocremote.ui.screens.chat

import android.animation.ValueAnimator
import android.os.Build
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.BackHandler
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Activity
import com.composables.icons.lucide.Network
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Terminal
import com.composables.icons.lucide.X
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.BackgroundSubagentRow
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appPopupContainerColor
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.rememberVisibleWindowSize
import dev.minios.ocremote.ui.theme.CodeTypography
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class BackgroundWorkEntry { MENU, BADGE }

private val WorkToolGroupShape = RoundedCornerShape(8.dp)

internal class ChildSessionRequest(val childId: String, val requireActiveAgent: Boolean)

internal class BackgroundWorkPresentation(
    val entry: BackgroundWorkEntry,
    val listState: LazyListState,
    keepIme: Boolean,
) {
    var keepIme by mutableStateOf(keepIme)
    var closing by mutableStateOf(false)
        private set
    var childToOpen: String? = null
        private set
    var detailKey by mutableStateOf<BackgroundCommandKey?>(null)
    var onBack: (() -> Unit)? = null

    // Guard on dispatch as well as in the UI: two queued clicks may see the same enabled row.
    fun dismiss(childId: String? = null): Boolean {
        if (closing) return false
        childToOpen = childId
        closing = true
        return true
    }
}

internal class BackgroundWorkPanelState {
    var presentation by mutableStateOf<BackgroundWorkPresentation?>(null)
        private set
    var menuBounds by mutableStateOf<IntRect?>(null)
    var badgeBounds by mutableStateOf<IntRect?>(null)
    var pending by mutableStateOf<ChildSessionRequest?>(null)
        private set

    fun openMenu(keepIme: Boolean = false) {
        if (presentation == null && pending == null) {
            presentation = BackgroundWorkPresentation(BackgroundWorkEntry.MENU, LazyListState(), keepIme)
        }
    }

    fun openBadge(
        agents: List<BackgroundSubagentRow>,
        commands: BackgroundCommandsState,
        keepIme: Boolean,
    ) {
        if (presentation != null || pending != null || commands.open) return
        if (agents.isNotEmpty() || commands.runningCount > 0) {
            presentation = BackgroundWorkPresentation(BackgroundWorkEntry.BADGE, LazyListState(), keepIme)
        }
    }

    fun finish(
        shown: BackgroundWorkPresentation,
        onOpenAgent: (String) -> Unit,
    ) {
        if (presentation !== shown) return
        presentation = null
        shown.childToOpen?.let(onOpenAgent)
    }

    fun enqueue(navigation: ChildSessionRequest) {
        if (pending == null) pending = navigation
    }

    fun cancelPending() { pending = null }

    fun navigate(
        navigation: ChildSessionRequest,
        agents: List<BackgroundSubagentRow>,
        onOpenAgent: (String) -> Unit,
    ) {
        if (pending != null && pending !== navigation) return
        pending = null
        if (!navigation.requireActiveAgent || agents.any { it.sessionId == navigation.childId }) {
            onOpenAgent(navigation.childId)
        }
    }
}

/**
 * A different chat needs to leave the editor; internal command pages do not. Dispatch after
 * the real IME inset reaches zero, then let the host measure its final non-IME frame.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberChildSessionNavigation(
    panel: BackgroundWorkPanelState,
    agents: List<BackgroundSubagentRow>,
    onOpenAgent: (String) -> Unit,
): (ChildSessionRequest) -> Unit {
    val view = LocalView.current
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val imeSource = WindowInsets.imeAnimationSource
    val imeTarget = WindowInsets.imeAnimationTarget
    val latestDispatch by rememberUpdatedState<(ChildSessionRequest) -> Unit>({ navigation ->
        panel.navigate(navigation, agents, onOpenAgent)
    })
    fun imeOpen() = ime.getBottom(density) > 0 || imeTarget.getBottom(density) > 0 ||
        ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    val pending = panel.pending
    BackHandler(enabled = pending != null, onBack = panel::cancelPending)
    LaunchedEffect(panel, pending) {
        if (pending == null) return@LaunchedEffect
        ViewCompat.getWindowInsetsController(view)?.hide(WindowInsetsCompat.Type.ime())
        do {
            snapshotFlow {
                ime.getBottom(density) == 0 &&
                    (imeSource.getBottom(density) == imeTarget.getBottom(density))
            }.first { it }
            withFrameNanos { }
        } while (imeOpen())
        if (panel.pending === pending) latestDispatch(pending)
    }
    return { navigation ->
        if (panel.pending == null) {
            if (imeOpen()) panel.enqueue(navigation) else latestDispatch(navigation)
        }
    }
}

@Composable
internal fun BackgroundWorkActivityRow(
    agents: List<BackgroundSubagentRow>,
    commands: BackgroundCommandsState,
    panel: BackgroundWorkPanelState,
) {
    val runningCount = commands.runningCount
    if (agents.isEmpty() && runningCount == 0) return
    val agentCount = agents.size.takeIf { it > 0 }?.let {
        pluralStringResource(R.plurals.chat_background_subagent_count, it, it)
    }
    val commandCount = runningCount.takeIf { it > 0 }?.let {
        stringResource(R.string.chat_background_work_badge_mixed,
            stringResource(R.string.background_work_shell_label), it.toString())
    }
    val label = when {
        agentCount != null && commandCount != null -> stringResource(R.string.chat_background_work_badge_mixed,
            agentCount, commandCount)
        else -> agentCount ?: requireNotNull(commandCount)
    }
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Box(Modifier.onBackgroundWorkAnchor { panel.badgeBounds = it }) {
            WorkActivityBadge(
                text = label,
                description = stringResource(R.string.chat_background_work_badge_description, label),
                icon = Lucide.Activity,
                active = true,
                modifier = Modifier.testTag("background-work-activity"),
                maxLines = 2,
                onClick = { panel.openBadge(agents, commands, keepIme = ime.getBottom(density) > 0) },
            )
        }
    }
}

internal fun Modifier.onBackgroundWorkAnchor(onBounds: (IntRect) -> Unit): Modifier = onGloballyPositioned { coordinates ->
    val origin = coordinates.positionInWindow()
    if (!origin.x.isFinite() || !origin.y.isFinite()) return@onGloballyPositioned
    val left = origin.x.roundToInt()
    val top = origin.y.roundToInt()
    onBounds(IntRect(left, top, left + coordinates.size.width, top + coordinates.size.height))
}

internal fun Modifier.backgroundWorkEditorKeys(panel: BackgroundWorkPanelState): Modifier = onPreviewKeyEvent {
    val shown = panel.presentation
    if (shown?.keepIme != true || (it.key != Key.Escape && it.key != Key.Back)) return@onPreviewKeyEvent false
    if (it.type == KeyEventType.KeyUp) {
        if (it.key == Key.Escape) shown.dismiss() else shown.onBack?.invoke()
    }
    true
}

internal fun Modifier.backgroundWorkEditorOutsideTap(panel: BackgroundWorkPanelState): Modifier {
    val shown = panel.presentation
    // The IME-safe popup is not touch-modal. A tap delivered to the host window
    // should dismiss it, not click a chat control underneath it. Keyboard touches
    // still go to the IME window and popup row touches to the popup window.
    return if (shown?.keepIme == true) pointerInput(shown) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).consume()
            waitForUpOrCancellation(PointerEventPass.Initial)?.let {
                it.consume()
                shown.dismiss()
            }
        }
    } else this
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackgroundWorkOverview(
    panel: BackgroundWorkPanelState,
    agents: List<BackgroundSubagentRow>,
    commands: BackgroundCommandsState,
    strings: BackgroundCommandsStrings,
    commandActions: BackgroundCommandPageActions,
    sessionId: String,
    legacy: Boolean = false,
    onRefresh: () -> Unit,
    onOpenAgent: (String) -> Unit,
) {
    val shown = panel.presentation ?: return
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    fun motionEnabled() = durationScale?.let { it.scaleFactor > 0f } ?: ValueAnimator.areAnimatorsEnabled()
    fun closeDetail() {
        shown.detailKey?.let(commandActions::close)
        shown.detailKey = null
    }
    DisposableEffect(shown, commandActions) { onDispose { closeDetail() } }
    fun finish() {
        closeDetail()
        panel.finish(shown, onOpenAgent)
    }
    fun dismiss(childId: String? = null) {
        if (panel.presentation === shown && shown.dismiss(childId) && !motionEnabled()) finish()
    }
    val selected = commands.overviewItems.firstOrNull {
        commands.open && it.job.key == commands.selected && it.job.key == shown.detailKey
    }
    val currentSession = stringResource(R.string.chat_background_work_current_session)
    val ownerLabels = remember(commands.items, agents, sessionId, currentSession) {
        backgroundCommandOwnerLabels(commands, agents, sessionId, currentSession)
    }
    fun back() {
        if (shown.closing) return
        val key = shown.detailKey
        if (key == null) {
            dismiss()
        } else if (!commandActions.dismissConfirmation(key)) {
            closeDetail()
        }
    }
    SideEffect { shown.onBack = ::back }
    LaunchedEffect(shown, commands.open, commands.selected, selected != null) {
        if (commands.open && commands.selected != null && selected == null) closeDetail()
    }
    val hasRows = agents.isNotEmpty() || commands.overviewItems.isNotEmpty()
    LaunchedEffect(shown, hasRows) {
        if (!hasRows && shown.entry != BackgroundWorkEntry.MENU) dismiss()
    }
    LaunchedEffect(shown) { if (!legacy) onRefresh() }
    val badgeAnchor = panel.badgeBounds.takeIf { shown.entry == BackgroundWorkEntry.BADGE }
    val anchor = badgeAnchor ?: panel.menuBounds
    val useMenuPlacement = shown.entry == BackgroundWorkEntry.MENU || badgeAnchor == null
    key(shown) {
        if (shown.keepIme) {
            val density = LocalDensity.current
            val ime = WindowInsets.ime
            val imeVisible = WindowInsets.isImeVisible
            BackHandler { back() }
            // Gesture Back may go to the IME before the editor. Handle that once
            // the keyboard is hidden, without replacing the native popup.
            val imeGone = !imeVisible && ime.getBottom(density) == 0
            LaunchedEffect(imeGone) {
                if (imeGone && !shown.closing) {
                    if (shown.detailKey != null) {
                        // Android offered Back to the IME first. Change focusability
                        // in place, then handle Back on the current page.
                        shown.keepIme = false
                        back()
                    } else dismiss()
                }
            }
        }
        BackgroundWorkPopover(
            agents, commands, strings, shown.listState, anchor, useMenuPlacement,
            selected = selected, commandActions = commandActions, ownerLabels = ownerLabels,
            legacy = legacy, keepIme = shown.keepIme, interactive = !shown.closing, motionEnabled = motionEnabled(),
            onDismiss = { dismiss() }, onBack = ::back, onRefresh = onRefresh,
            onOpenAgent = { if (shown.detailKey == null) dismiss(it) },
            onOpenCommand = { key, active ->
                val items = if (active) commands.runningItems else commands.overviewItems
                if (!shown.closing && shown.detailKey == null && items.any { it.job.key == key } &&
                    commandActions.openCommand(key, active)
                ) shown.detailKey = key
            },
            onExitFinished = { finish() },
        )
    }
}

@Composable
private fun BackgroundWorkPopover(
    agents: List<BackgroundSubagentRow>,
    commands: BackgroundCommandsState,
    commandStrings: BackgroundCommandsStrings,
    listState: LazyListState,
    anchor: IntRect?,
    fromMenu: Boolean,
    selected: BackgroundCommandItem?,
    commandActions: BackgroundCommandPageActions,
    ownerLabels: Map<String, String>,
    legacy: Boolean,
    keepIme: Boolean,
    interactive: Boolean,
    motionEnabled: Boolean,
    onDismiss: () -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenAgent: (String) -> Unit,
    onOpenCommand: (BackgroundCommandKey, Boolean) -> Unit,
    onExitFinished: () -> Unit,
) {
    val window = rememberVisibleWindowSize()
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(TransformOrigin.Center) }
    var positioned by remember { mutableStateOf(false) }
    val position = remember(density, anchor, fromMenu) {
        with(density) {
            BackgroundWorkPopupPosition(
                16.dp.roundToPx(), 8.dp.roundToPx(),
                windowAnchor = anchor, preferBelow = fromMenu, alignEnd = fromMenu,
            ) {
                origin = it
                positioned = true
            }
        }
    }
    val title = if (selected == null) stringResource(R.string.chat_background_work_title) else commandStrings.title
    val windowMaxHeight = (window.height - 24.dp).coerceIn(1.dp, 336.dp)
    val safeTop = WindowInsets.safeDrawing.getTop(density)
    val panelHeight = if (keepIme && !fromMenu && anchor != null) {
        val aboveBadge = with(density) { (anchor.top - safeTop).toDp() } - 24.dp
        // Prefer fitting above the badge without shifting it. In very short windows,
        // preserve room for a scrollable list and let the position provider clamp.
        minOf(windowMaxHeight, aboveBadge.coerceAtLeast(160.dp))
    } else windowMaxHeight
    val motion = backgroundWorkMenuMotion(
        expanded = interactive,
        enabled = motionEnabled,
        positioned = positioned,
        origin = { origin },
        onExitFinished = onExitFinished,
    )

    Popup(
        popupPositionProvider = position,
        onDismissRequest = onDismiss,
        properties = if (keepIme) PopupProperties(
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            inheritSecurePolicy = true, dismissOnBackPress = false, excludeFromSystemGesture = false,
        ) else PopupProperties(focusable = true, dismissOnBackPress = false, excludeFromSystemGesture = false),
    ) {
        val popupFocus = remember { FocusRequester() }
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        val popupView = LocalView.current
        val latestBack by rememberUpdatedState(onBack)
        if (!keepIme && Build.VERSION.SDK_INT >= 33) DisposableEffect(popupView, windowFocused) {
            val dispatcher = popupView.findOnBackInvokedDispatcher()
            val callback = OnBackInvokedCallback { latestBack() }
            dispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            onDispose { dispatcher?.unregisterOnBackInvokedCallback(callback) }
        }
        Box(
            modifier = Modifier.width((window.width - 40.dp).coerceIn(1.dp, 320.dp))
                // Both pages measure into the same native bounds, regardless of item/output length.
                .height(panelHeight)
                .testTag("background-work-popover")
                .semantics { if (interactive) paneTitle = title }
                .onPreviewKeyEvent {
                    if (it.key != Key.Escape && it.key != Key.Back) return@onPreviewKeyEvent false
                    if (it.type == KeyEventType.KeyUp) {
                        if (it.key == Key.Escape) onDismiss() else onBack()
                    }
                    true
                }
                .focusRequester(popupFocus)
                .focusable(),
        ) {
            Box(motion.fillMaxSize()) {
                Surface(
                    shape = AppCardShape,
                    modifier = Modifier.fillMaxSize(),
                    color = appPopupContainerColor(),
                    border = appAmoledBorder() ?: BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                    shadowElevation = if (isAmoledTheme()) 0.dp else 8.dp,
                ) {
                    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                    val travel = with(density) { 16.dp.roundToPx() }
                    val detail = selected != null
                    Column(Modifier.fillMaxSize()) {
                        BackgroundWorkHeader(title, commandStrings, interactive, legacy, detail,
                            commands.connected && commands.supported != false && !commands.refreshing &&
                                (!detail || !commands.detailLoading),
                            onBack, onDismiss, onRefresh)
                        AnimatedContent(
                            targetState = detail,
                            modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                            transitionSpec = {
                                val direction = if (targetState != rtl) 1 else -1
                                if (motionEnabled) {
                                    (fadeIn(tween(160)) + slideInHorizontally(tween(180)) { direction * travel }) togetherWith
                                        (fadeOut(tween(100)) + slideOutHorizontally(tween(160)) { -direction * travel / 2 })
                                } else EnterTransition.None togetherWith ExitTransition.None
                            },
                            label = "Background work page",
                        ) { showDetail ->
                            val pageInteractive = interactive && showDetail == detail
                            if (showDetail) {
                                // Keep the outgoing page intact while the controller closes its selection.
                                var lastDetail by remember {
                                    mutableStateOf<Triple<BackgroundCommandsState, BackgroundCommandItem, String?>?>(null)
                                }
                                val currentDetail = selected?.let { Triple(commands, it, ownerLabels[it.job.sessionId]) }
                                if (currentDetail != null) SideEffect { lastDetail = currentDetail }
                                (currentDetail ?: lastDetail)?.let { (state, item, owner) ->
                                    BackgroundCommandPage(state, item, owner, commandStrings, commandActions, pageInteractive)
                                }
                            } else {
                                BackgroundWorkPopoverContent(agents, commands, commandStrings, pageInteractive,
                                    listState, legacy, ownerLabels, onOpenAgent, onOpenCommand)
                            }
                        }
                    }
                }
            }
        }
        LaunchedEffect(popupFocus, windowFocused, keepIme, selected != null) {
            if (!keepIme && windowFocused) popupFocus.requestFocus()
        }
    }
}

/** Keep the native window fixed while animating the painted surface within it. */
@Composable
internal fun backgroundWorkMenuMotion(
    expanded: Boolean,
    enabled: Boolean,
    positioned: Boolean,
    origin: () -> TransformOrigin,
    onExitFinished: () -> Unit,
): Modifier {
    val alpha = remember { Animatable(if (enabled) 0f else 1f) }
    val scale = remember { Animatable(if (enabled) 0.8f else 1f) }
    val latestExitFinished by rememberUpdatedState(onExitFinished)

    // Don't spend the entrance animation while the native window is still waiting for placement.
    LaunchedEffect(expanded, enabled, if (expanded) positioned else false) {
        if (enabled && expanded && !positioned) return@LaunchedEffect
        val targetAlpha = if (expanded) 1f else 0f
        val targetScale = if (expanded) 1f else 0.8f
        if (enabled && (alpha.value != targetAlpha || scale.value != targetScale)) {
            // Same entry fade and easing as Material menus; contract during the fade out.
            coroutineScope {
                launch { alpha.animateTo(targetAlpha, tween(if (expanded) 30 else 75)) }
                launch {
                    scale.animateTo(targetScale, tween(if (expanded) 120 else 75, easing = LinearOutSlowInEasing))
                }
            }
        } else {
            alpha.snapTo(targetAlpha)
            scale.snapTo(targetScale)
        }
        // Remove this window before the destination starts its own existing transition.
        if (!expanded) latestExitFinished()
    }
    return Modifier.graphicsLayer {
        this.alpha = alpha.value
        scaleX = scale.value
        scaleY = scale.value
        transformOrigin = origin()
    }
}

@Composable
private fun BackgroundWorkHeader(
    title: String,
    commandStrings: BackgroundCommandsStrings,
    interactive: Boolean,
    legacy: Boolean,
    detail: Boolean,
    refreshEnabled: Boolean,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(48.dp)
            .padding(start = if (detail) 0.dp else 12.dp, end = 4.dp)
            .testTag("background-work-header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (detail) BackgroundWorkIconButton(backIcon(), commandStrings.back, onBack, interactive)
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!legacy) BackgroundWorkIconButton(Lucide.RefreshCw, commandStrings.refresh, onRefresh,
            interactive && refreshEnabled, modifier = Modifier.testTag("background-work-refresh"))
        BackgroundWorkIconButton(Lucide.X, commandStrings.close, onDismiss, interactive,
            modifier = Modifier.testTag("background-work-close"))
    }
}

@Composable
internal fun BackgroundWorkIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = modifier) {
        Icon(icon, description, Modifier.size(18.dp))
    }
}

@Composable
private fun BackgroundWorkPopoverContent(
    agents: List<BackgroundSubagentRow>,
    commands: BackgroundCommandsState,
    commandStrings: BackgroundCommandsStrings,
    interactive: Boolean,
    listState: LazyListState,
    legacy: Boolean,
    ownerLabels: Map<String, String>,
    onOpenAgent: (String) -> Unit,
    onOpenCommand: (BackgroundCommandKey, Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val groupColor = if (isAmoledTheme()) colors.onSurface.copy(alpha = 0.08f)
        else colors.surfaceVariant.copy(alpha = 0.42f)
    val openLabel = stringResource(R.string.open)
    val outputLabel = stringResource(R.string.open)
    val running = commands.runningItems
    val runningIds = remember(running) { running.map { it.job.id }.toSet() }
    val history = remember(commands.items, runningIds) { commands.overviewItems.filter { it.job.id !in runningIds } }
    val commandReady = !legacy && commands.connected && commands.supported == true
        LazyColumn(
            Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, bottom = 8.dp)
                .testTag("background-work-list"),
            state = listState,
            userScrollEnabled = interactive,
        ) {
            if (agents.isEmpty() && running.isEmpty() && commandReady && !commands.refreshing &&
                !commands.refreshFailed && history.none { it.status == BackgroundCommandStatus.UNKNOWN }
            ) {
                item(key = "empty") { BackgroundWorkNotice(commandStrings.empty) }
            }
            if (agents.isNotEmpty()) {
                item(key = "agents") { BackgroundWorkSection(
                    pluralStringResource(R.plurals.chat_background_subagent_count, agents.size, agents.size)) }
                itemsIndexed(agents, key = { _, agent -> "agent:${agent.sessionId}" }) { index, agent ->
                    val name = agent.agent?.trim()?.takeIf { it.isNotBlank() } ?: stringResource(R.string.tool_sub_agent)
                    val task = agent.title?.takeIf { it.isNotBlank() } ?: name
                    BackgroundToolRow(
                        title = task,
                        detail = name.takeUnless { it == task },
                        icon = Lucide.Network,
                        enabled = interactive,
                        runningLabel = stringResource(
                            if (agent.waiting) R.string.subagent_status_waiting else R.string.subagent_status_running,
                        ),
                        clickLabel = openLabel,
                        modifier = Modifier.workToolGroupItem(index, agents.lastIndex, groupColor)
                            .testTag("background-agent-${agent.sessionId}"),
                        onClick = { onOpenAgent(agent.sessionId) },
                    )
                }
            }
            if (running.isNotEmpty()) {
                item(key = "commands") { BackgroundWorkSection(
                    stringResource(R.string.chat_background_work_badge_mixed,
                        stringResource(R.string.background_work_shell_label), running.size.toString())) }
            }
            itemsIndexed(running, key = { _, item -> "command:${item.job.id}" }) { index, item ->
                BackgroundCommandOverviewRow(item, ownerLabels[item.job.sessionId], interactive, active = true, commandStrings, outputLabel,
                    Modifier.workToolGroupItem(index, running.lastIndex, groupColor), onOpenCommand)
            }
            if (history.isNotEmpty()) {
                item(key = "command-history") {
                    BackgroundWorkSection(stringResource(R.string.chat_background_command_history))
                }
            }
            itemsIndexed(history, key = { _, item -> "command:${item.job.id}" }) { index, item ->
                BackgroundCommandOverviewRow(item, ownerLabels[item.job.sessionId], interactive && commandReady, active = false, commandStrings, outputLabel,
                    Modifier.workToolGroupItem(index, history.lastIndex, groupColor), onOpenCommand)
            }
            if (!legacy && (commands.refreshing || commands.connected && commands.supported == null && !commands.refreshFailed)) {
                item(key = "loading") {
                    LoadingLine(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)
                        .testTag("background-work-loading"))
                    if (agents.isEmpty() && commands.items.isEmpty()) {
                        BackgroundWorkNotice(stringResource(R.string.loading))
                    }
                }
            }
            when {
                legacy || commands.supported == false -> item(key = "unavailable") {
                    BackgroundWorkNotice(commandStrings.unavailable)
                }
                !commands.connected -> item(key = "unknown") { BackgroundWorkNotice(commandStrings.unknown) }
                commands.refreshFailed -> item(key = "refresh-error") {
                    BackgroundWorkNotice(commandStrings.refreshFailed, MaterialTheme.colorScheme.error)
                }
            }
        }
}

private fun Modifier.workToolGroupItem(index: Int, last: Int, color: Color): Modifier {
    val top = if (index == 0) 8.dp else 0.dp
    val bottom = if (index == last) 8.dp else 0.dp
    val shape = when (last) {
        0 -> WorkToolGroupShape
        else -> RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
    }
    // Two tonal groups, not a separate outlined/raised card for every row.
    return clip(shape).background(color)
}

@Composable
internal fun BackgroundWorkNotice(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun BackgroundCommandOverviewRow(
    item: BackgroundCommandItem,
    owner: String?,
    enabled: Boolean,
    active: Boolean,
    strings: BackgroundCommandsStrings,
    outputLabel: String,
    modifier: Modifier,
    onOpen: (BackgroundCommandKey, Boolean) -> Unit,
) {
    val command = item.job.command
    val title = remember(command) { command.firstWorkLine() } ?: stringResource(R.string.tool_shell)
    val status = if (!active && item.status == BackgroundCommandStatus.RUNNING) BackgroundCommandStatus.UNKNOWN else item.status
    BackgroundToolRow(
        title = title, detail = owner, icon = Lucide.Terminal, enabled = enabled, shell = true,
        runningLabel = strings.status(status), clickLabel = outputLabel, active = active,
        failed = status == BackgroundCommandStatus.FAILED,
        modifier = modifier.testTag("background-work-command-${item.job.id}"),
        onClick = { onOpen(item.job.key, active) },
    )
}

@Composable
internal fun BackgroundWorkSection(label: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        label, Modifier.padding(start = 4.dp, top = 4.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.labelSmall,
        color = color,
    )
}

private fun String.firstWorkLine(): String? = lineSequence().firstOrNull { it.isNotBlank() }?.trim()

@Composable
private fun BackgroundToolRow(
    title: String,
    detail: String?,
    icon: ImageVector,
    enabled: Boolean,
    runningLabel: String,
    clickLabel: String,
    modifier: Modifier = Modifier,
    shell: Boolean = false,
    active: Boolean = true,
    failed: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = clickLabel, onClick = onClick)
            .semantics { stateDescription = runningLabel }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(
                title, style = if (shell) CodeTypography.copy(fontSize = 12.sp, textDirection = TextDirection.Ltr)
                    else MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val summary = remember(detail) { detail?.firstWorkLine() }
            if (summary != null) Text(
                summary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (active) WorkActivityPulse()
        else Text(
            runningLabel,
            modifier = Modifier.weight(0.35f, fill = false),
            style = MaterialTheme.typography.labelSmall,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        Icon(forwardChevronIcon(), contentDescription = null, modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Prefer above the bottom bar; short windows may have more room on the opposite side. */
internal class BackgroundWorkPopupPosition(
    private val edge: Int,
    private val gap: Int,
    private val windowAnchor: IntRect? = null,
    private val preferBelow: Boolean = false,
    private val alignEnd: Boolean = false,
    private val onTransformOrigin: (TransformOrigin) -> Unit = {},
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val xMargin = minOf(edge, maxX / 2)
        val yMargin = minOf(edge, maxY / 2)
        val yRange = yMargin..(maxY - yMargin)
        val anchor = windowAnchor ?: if (preferBelow) {
            val x = if (layoutDirection == LayoutDirection.Ltr) windowSize.width - xMargin else xMargin
            IntRect(x, yMargin, x, yMargin)
        } else anchorBounds
        val start = if ((layoutDirection == LayoutDirection.Ltr) != alignEnd) anchor.left
            else anchor.right - popupContentSize.width
        val above = anchor.top - gap - popupContentSize.height
        val below = anchor.bottom + gap
        val y = when {
            preferBelow && below in yRange -> below
            above in yRange -> above
            below in yRange -> below
            anchor.top - gap >= windowSize.height - below -> above
            else -> below
        }
        val offset = IntOffset(start.coerceIn(xMargin, maxX - xMargin), y.coerceIn(yRange))
        onTransformOrigin(
            TransformOrigin(
                pivot(anchor.left, anchor.right, offset.x, popupContentSize.width),
                pivot(anchor.top, anchor.bottom, offset.y, popupContentSize.height),
            ),
        )
        return offset
    }

    private fun pivot(anchorMin: Int, anchorMax: Int, popupMin: Int, popupSize: Int): Float {
        if (popupSize == 0) return 0.5f
        val overlapStart = maxOf(anchorMin, popupMin)
        val overlapEnd = minOf(anchorMax, popupMin + popupSize)
        return (((overlapStart + overlapEnd) / 2f - popupMin) / popupSize).coerceIn(0f, 1f)
    }
}
