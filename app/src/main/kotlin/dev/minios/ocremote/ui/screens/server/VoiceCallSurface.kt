package dev.minios.ocremote.ui.screens.server

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.data.voice.VoiceTextProblem
import dev.minios.ocremote.data.voice.visibleVoiceTranscript
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.readableContentWidth
import dev.minios.ocremote.ui.components.chatPanelBackground
import dev.minios.ocremote.ui.screens.chat.CollapsingChatPanel
import dev.minios.ocremote.ui.screens.chat.ReadingSystemBars
import dev.minios.ocremote.ui.screens.chat.ChatAcrylicSystemBars
import dev.minios.ocremote.ui.screens.chat.readingCollapseFraction
import dev.minios.ocremote.ui.screens.chat.rememberTouchExplorationEnabled
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/** Window-based rather than device-based; do not switch layouts halfway through panel collapse. */
internal fun voiceWideCall(width: Float, height: Float): Boolean =
    width >= 720f || width >= 520f && width > height * 1.3f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceCallSurface(
    state: VoiceUiState, setup: VoiceSetupState,
    pendingStart: Boolean = false, attempted: Boolean = false, canStart: Boolean = false,
    onClose: () -> Unit = {}, onSetup: () -> Unit = {}, onMute: () -> Unit = {},
    onEnd: () -> Unit = {}, onStart: () -> Unit = {}, onOpenSession: () -> Unit = {},
    onSpeaker: () -> Unit = {}, onOpenCoding: () -> Unit = onOpenSession,
    onTextChanged: (String) -> Unit = {}, onSendText: () -> Unit = {},
    readingAutoHide: Boolean = true, readingHideStatus: Boolean = true, readingHideNavigation: Boolean = false,
    fontSize: String = "medium", compactMessages: Boolean = false,
    audioLevels: StateFlow<VoiceAudioLevels>? = null,
    showBackendAnswers: Boolean = false,
    onShowBackendAnswers: (Boolean) -> Unit = {},
    orbPlacement: VoiceOrbPlacement? = null,
) {
    // A new linked session or call cannot inherit another conversation's presentation.
    key(setup.launch, setup.scope, setup.scopeServerId, state.callGeneration) {
        val placement = orbPlacement ?: rememberSaveable(saver = VoiceOrbPlacement.Saver) { VoiceOrbPlacement() }
        VoiceCallSurfaceContent(state, setup, pendingStart, attempted, canStart, onClose, onSetup,
            onMute, onEnd, onStart, onOpenSession, onSpeaker, onOpenCoding, onTextChanged, onSendText,
            readingAutoHide, readingHideStatus, readingHideNavigation, fontSize, compactMessages, audioLevels,
            showBackendAnswers, onShowBackendAnswers, placement)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceCallSurfaceContent(
    state: VoiceUiState, setup: VoiceSetupState,
    pendingStart: Boolean = false, attempted: Boolean = false, canStart: Boolean = false,
    onClose: () -> Unit = {}, onSetup: () -> Unit = {}, onMute: () -> Unit = {},
    onEnd: () -> Unit = {}, onStart: () -> Unit = {}, onOpenSession: () -> Unit = {},
    onSpeaker: () -> Unit = {}, onOpenCoding: () -> Unit = onOpenSession,
    onTextChanged: (String) -> Unit = {}, onSendText: () -> Unit = {},
    readingAutoHide: Boolean = true, readingHideStatus: Boolean = true, readingHideNavigation: Boolean = false,
    fontSize: String = "medium", compactMessages: Boolean = false,
    audioLevels: StateFlow<VoiceAudioLevels>? = null,
    showBackendAnswers: Boolean = false,
    onShowBackendAnswers: (Boolean) -> Unit = {},
    orbPlacement: VoiceOrbPlacement,
) {
    var reveal by orbPlacement.reveal
    var revealAnimation by remember { mutableStateOf<Job?>(null) }
    var manuallyPlaced by orbPlacement.manuallyPlaced
    // Migrate an old saved lower-dock position without suppressing the first actual dialogue.
    LaunchedEffect(Unit) {
        if (reveal < 0f) { reveal = 0f; manuallyPlaced = false }
    }
    var readingAnimation by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var composerFocused by remember { mutableStateOf(false) }
    var readingProgress by remember { mutableFloatStateOf(0f) }
    fun revealTo(value: Float, velocity: Float = 0f) {
        revealAnimation?.cancel()
        readingAnimation?.cancel()
        readingProgress = 0f
        revealAnimation = scope.launch {
            animate(reveal.coerceIn(0f, 1f), value.coerceIn(0f, 1f), initialVelocity = velocity,
                animationSpec = spring(dampingRatio = 0.88f, stiffness = 330f)) { v, _ -> reveal = v.coerceIn(0f, 1f) }
            reveal = value.coerceIn(0f, 1f)
        }
    }
    val active = state.phase == VoicePhase.ACTIVE
    var callSettingsExpanded by remember(active) { mutableStateOf(false) }
    val inCall = state.phase in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)
    val messages = remember(state.transcript) { visibleVoiceTranscript(state.transcript) }
    val hasConversation = messages.isNotEmpty() || showBackendAnswers && state.backendAnswers.any {
        it.text.isNotBlank()
    }
    val problem = setup.targetProblem ?: state.codingProblem
        ?: VoiceCodingProblem.UNSUPPORTED.takeIf { state.loaded && state.selected != null &&
            state.phase != VoicePhase.LOADING && !state.capabilities.delegation }
    val requiresAttention = state.error != null || state.permissionDenied || problem != null || state.textProblem != null ||
        state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty() || state.playbackLimited
    // Metadata/errors must not turn an untouched startup into a permanently collapsed orb.
    // Only a newly sent text message reveals the conversation automatically.
    // Restored history, voice turns, focus and an unsent draft leave the user's placement alone.
    var observedTextSentCount by remember { mutableLongStateOf(state.textSentCount) }
    LaunchedEffect(state.textSentCount) {
        val sent = state.textSentCount > observedTextSentCount
        observedTextSentCount = state.textSentCount
        if (active && sent) revealTo(1f)
    }
    LaunchedEffect(active, hasConversation) {
        if (!active && !hasConversation && !manuallyPlaced) revealTo(0f)
    }
    val status = stringResource(when {
        pendingStart -> R.string.voice_start_pending
        state.phase == VoicePhase.CONNECTING -> R.string.voice_connecting
        state.phase == VoicePhase.STOPPING -> R.string.voice_stopping
        state.phase == VoicePhase.LOADING -> R.string.voice_loading
        state.phase == VoicePhase.ACTIVE && state.muted -> R.string.voice_muted
        state.phase == VoicePhase.ACTIVE -> R.string.voice_active
        attempted -> R.string.voice_call_ended
        else -> R.string.voice_ready_session
    })
    val chatEnabled = setup.launch != null &&
        setup.targetProblem !in setOf(VoiceCodingProblem.CHANGED, VoiceCodingProblem.DELETED)
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val touchExploration = rememberTouchExplorationEnabled()
    val readingAllowed = readingAutoHide && reveal > 0.95f && hasConversation && !imeVisible && !composerFocused &&
        !touchExploration && !pendingStart && state.textProblem == null && !requiresAttention &&
        state.phase in setOf(VoicePhase.ACTIVE, VoicePhase.IDLE)
    val currentAllowed by rememberUpdatedState(readingAllowed)
    val travel = with(density) { 96.dp.toPx() }
    val readingScroll = remember(travel) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!currentAllowed || source != NestedScrollSource.UserInput) return Offset.Zero
                readingAnimation?.cancel()
                val previous = readingProgress
                readingProgress = readingCollapseFraction(previous, available.y, travel)
                return Offset(0f, (previous - readingProgress) * travel)
            }
            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (currentAllowed && readingProgress > 0f && readingProgress < 1f) {
                    readingAnimation?.cancel()
                    readingAnimation = scope.launch {
                        animate(readingProgress, if (readingProgress >= 0.5f) 1f else 0f, animationSpec = tween(180)) { v, _ -> readingProgress = v }
                    }
                }
                return Velocity.Zero
            }
        }
    }
    LaunchedEffect(readingAllowed) {
        if (!readingAllowed) { readingAnimation?.cancel(); readingProgress = 0f }
    }
    LaunchedEffect(active) { if (!active) { focus.clearFocus(); composerFocused = false } }
    val topCollapse by animateFloatAsState(readingProgress, tween(320), label = "voice top panels")
    ReadingSystemBars(topCollapse >= 0.999f, readingHideStatus, readingHideNavigation)
    BackHandler(enabled = readingProgress > 0f || abs(reveal) > 0f && !imeVisible) {
        if (readingProgress > 0f) { readingAnimation?.cancel(); readingProgress = 0f }
        else { focus.clearFocus(); manuallyPlaced = true; revealTo(0f) }
    }
    val haze = remember { HazeState() }
    val acrylic = chatPanelBackground(haze)
    ChatAcrylicSystemBars(true, MaterialTheme.colorScheme.surface)
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val windowWide = voiceWideCall(maxWidth.value, maxHeight.value)
        var stableWide by remember { mutableStateOf(windowWide) }
        if (readingProgress == 0f) SideEffect { stableWide = windowWide }
        val wide = if (readingProgress == 0f) windowWide else stableWide
        val compactControls = maxHeight < 520.dp
        val composerLines = if (maxHeight < 360.dp) 1 else if (compactControls) 2 else 3
        val composer: @Composable () -> Unit = {
            // Show one compact error for the call; keep the real draft/submission state untouched.
            VoiceTextComposer(state.copy(textProblem = null), onTextChanged, onSendText, maxLines = composerLines, onFocus = {
                composerFocused = it
            })
        }
        Scaffold(containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                CollapsingChatPanel(topCollapse, top = true, backgroundModifier = acrylic) {
                    Row(Modifier.readableContentWidth(1120.dp).statusBarsPadding()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = 12.dp, vertical = 8.dp).testTag("voiceTopPanel"),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledIconButton(onClose, Modifier.size(48.dp), colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface)) {
                            Icon(Lucide.ArrowLeft, stringResource(R.string.back))
                        }
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(when (setup.scope) {
                                dev.minios.ocremote.data.voice.VoiceAssistantScope.APPLICATION ->
                                    stringResource(R.string.voice_scope_global_title)
                                dev.minios.ocremote.data.voice.VoiceAssistantScope.SERVER ->
                                    setup.mediaServerName ?: stringResource(R.string.voice_scope_server)
                                dev.minios.ocremote.data.voice.VoiceAssistantScope.SESSION ->
                                    setup.sessionTitle?.ifBlank { null } ?: setup.launch?.sessionId.orEmpty()
                            },
                                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${setup.preferredModel ?: state.selected ?: stringResource(R.string.voice_select_model)} · " +
                                stringResource(if (state.credentialSource == VoiceCredentialSource.PHONE_OPENAI_KEY)
                                    R.string.voice_source_phone else R.string.voice_source_server),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onOpenCoding, enabled = chatEnabled, modifier = Modifier.size(48.dp).testTag("voiceOpenCodingSession")) {
                            Icon(Lucide.MessageCircle, stringResource(R.string.voice_open_session))
                        }
                        Box {
                            FilledIconButton(
                                onClick = { if (active) callSettingsExpanded = true else onSetup() },
                                modifier = Modifier.size(48.dp).testTag("voiceCallSettings"),
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurface),
                            ) {
                                Icon(Lucide.Settings, stringResource(R.string.voice_fix_setup))
                            }
                            AppDropdownMenu(expanded = active && callSettingsExpanded,
                                onDismissRequest = { callSettingsExpanded = false }) {
                                AppDropdownMenuItem(
                                    text = { Text(stringResource(R.string.settings_show_voice_backend_answers)) },
                                    onClick = { onShowBackendAnswers(!showBackendAnswers) },
                                    modifier = Modifier.testTag("voiceCallBackendAnswers").semantics {
                                        role = Role.Switch
                                        toggleableState = if (showBackendAnswers) ToggleableState.On else ToggleableState.Off
                                    },
                                    trailingIcon = { Switch(checked = showBackendAnswers, onCheckedChange = null) },
                                )
                                HorizontalDivider()
                                AppDropdownMenuItem(
                                    text = { Text(stringResource(R.string.voice_setup_title)) },
                                    onClick = onSetup,
                                    modifier = Modifier.testTag("voiceCallFullSetup"),
                                )
                            }
                        }
                    }
                }
            }, bottomBar = {
                CollapsingChatPanel(readingProgress, top = false, backgroundModifier = acrylic) {
                    Column(Modifier.readableContentWidth(1120.dp).navigationBarsPadding()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = 16.dp, vertical = 4.dp).testTag("voiceBottomPanel")) {
                        if (requiresAttention) Column(
                            Modifier.fillMaxWidth().testTag("voiceCallNotice"),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            VoiceCallNotices(state, setup, canStart, inCall, pendingStart, onSetup, onOpenSession)
                        }
                        if (wide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(if (active) 0.42f else 1f), contentAlignment = Alignment.Center) {
                                VoiceCallControls(state, inCall || pendingStart, attempted, canStart,
                                    status, true, onMute, onEnd, onStart, onSpeaker)
                            }
                            if (active) Box(Modifier.weight(0.58f)) { composer() }
                        } else {
                            composer()
                            VoiceCallControls(state, inCall || pendingStart, attempted, canStart,
                                status, compactControls, onMute, onEnd, onStart, onSpeaker)
                        }
                    }
                }
            }) { padding ->
            BoxWithConstraints(Modifier.fillMaxSize().haze(haze)
                .padding(top = padding.calculateTopPadding()).consumeWindowInsets(padding)
                .readableContentWidth(1120.dp).padding(horizontal = 16.dp)
                .testTag(if (wide) "voiceWideLayout" else "voicePortraitLayout")) {
                val width = maxWidth
                val viewportHeight = maxHeight
                val footerHeight = padding.calculateBottomPadding()
                val height = (viewportHeight - footerHeight).coerceAtLeast(0.dp)
                val large = minOf(width * 0.90f, height * 0.86f, 380.dp).coerceAtLeast(0.dp)
                val small = minOf(80.dp, height * 0.28f)
                val p = reveal.coerceIn(0f, 1f)
                val extent = p
                val orbSize = lerp(large, small, extent)
                // The small sphere starts beneath the top panel and may be moved in both
                // axes. Its center never descends below the original large sphere's center.
                val upperY = (small / 2f + 16.dp).coerceAtMost(height / 2f)
                val floatingBounds = with(density) {
                    VoiceOrbDragBounds.inside(width.toPx(), height.toPx(), small.toPx(), 8.dp.toPx(),
                        maxCenterY = height.toPx() / 2f)
                }
                val floatingCenter = orbPlacement.center(floatingBounds, with(density) {
                    Offset(width.toPx() / 2f, upperY.toPx())
                })
                val centerX = lerp(width / 2f, with(density) { floatingCenter.x.toDp() }, extent)
                val centerY = lerp(height / 2f, with(density) { floatingCenter.y.toDp() }, extent)
                val revealTravel = with(density) {
                    maxOf(height.toPx() / 2f - floatingCenter.y, 48.dp.toPx())
                }
                val geometry = rememberUpdatedState(Triple(with(density) { centerX.toPx() },
                    with(density) { centerY.toPx() }, with(density) { orbSize.toPx() * 0.52f }))
                val travelNow = rememberUpdatedState(revealTravel)
                val boundsNow = rememberUpdatedState(floatingBounds)
                Box(Modifier.fillMaxSize().testTag("voiceOrbGestureSurface").pointerInput(orbPlacement) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        val (x, y, radius) = geometry.value
                        if ((down.position - Offset(x, y)).getDistance() > radius) return@awaitEachGesture
                        // Claim only gestures beginning on the orb before the transcript beneath sees them.
                        down.consume()
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        val floating = reveal >= 0.999f
                        val origin = Offset(x, y)
                        var previous = down.position
                        var dragging = false
                        var released = false
                        try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val delta = change.position - down.position
                            val distance = if (floating) delta.getDistance() else abs(delta.y)
                            if (!dragging && distance > viewConfiguration.touchSlop) {
                                dragging = true
                                revealAnimation?.cancel()
                                readingAnimation?.cancel(); readingProgress = 0f
                                focus.clearFocus()
                            }
                            if (dragging && floating) {
                                reveal = 1f
                                orbPlacement.moveTo(origin + delta, boundsNow.value)
                            } else if (dragging) {
                                val next = voiceRevealFraction(reveal, change.position.y - previous.y, travelNow.value)
                                if (next != reveal.coerceIn(0f, 1f)) manuallyPlaced = true
                                reveal = next
                            }
                            change.consume()
                            previous = change.position
                            if (!change.pressed) { released = true; break }
                        } while (true)
                        } finally {
                            // Free placement stays where released, including on cancellation.
                            // A canceled hero reveal settles synchronously before its surface leaves.
                            if (dragging && !floating) {
                                val velocity = if (released) tracker.calculateVelocity().y else 0f
                                val target = voiceRevealTarget(reveal, velocity)
                                if (released) revealTo(target, -velocity / travelNow.value)
                                else reveal = target
                            } else if (!dragging && released) { manuallyPlaced = true; revealTo(1f) }
                        }
                    }
                }) {
                    // A single full-width conversation continues behind the floating orb in every window size.
                    if (p > 0f) Box(Modifier.offset(y = lerp(height, 0.dp, p))
                        .fillMaxWidth().height(viewportHeight).graphicsLayer { alpha = p }) {
                        VoiceCallMessages(state, setup, canStart, inCall, pendingStart, onSetup, onOpenSession,
                            fontSize, compactMessages, Modifier.fillMaxSize().nestedScroll(readingScroll), footerHeight,
                            showBackendAnswers)
                    }
                    // Coordinates are stable in the parent during dragging; the sphere follows the finger continuously.
                    val revealLabel = stringResource(R.string.voice_transcript_title)
                    Box(Modifier.offset(x = centerX - orbSize / 2f, y = centerY - orbSize / 2f).size(orbSize)
                        .testTag("voiceOrbPosition").semantics {
                            role = Role.Button
                            onClick(label = revealLabel) { manuallyPlaced = true; revealTo(1f); true }
                            stateDescription = status
                        }) {
                        if (orbSize >= 24.dp) VoiceCallOrb(state.phase, state.muted,
                            Modifier.fillMaxSize().testTag("voiceCallOrb"), audioLevels,
                            state.assistantWorking || state.textSending,
                            confirming = state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty())
                    }
                    if (!requiresAttention && (pendingStart || state.phase in setOf(VoicePhase.LOADING, VoicePhase.CONNECTING, VoicePhase.STOPPING))) Text(status,
                        Modifier.align(Alignment.BottomCenter).padding(bottom = footerHeight + 8.dp).testTag("voiceCallStatus")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceCallControls(
    state: VoiceUiState, ending: Boolean, attempted: Boolean, canStart: Boolean, status: String,
    compact: Boolean, onMute: () -> Unit, onEnd: () -> Unit, onStart: () -> Unit, onSpeaker: () -> Unit,
) {
    val ordinarySize = if (compact) 48.dp else 64.dp
    val callSize = if (compact) 60.dp else 80.dp
    Row(Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(vertical = 8.dp).testTag("voiceCallControls"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
        val muteLabel = stringResource(if (state.muted) R.string.voice_unmute else R.string.voice_mute)
        TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
            tooltip = { PlainTooltip { Text(muteLabel) } }, state = rememberTooltipState()) {
            FilledIconButton(onClick = onMute, enabled = state.phase == VoicePhase.ACTIVE,
                modifier = Modifier.size(ordinarySize),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = if (state.muted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = if (state.muted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)) {
                Icon(if (state.muted) Lucide.MicOff else Lucide.Mic, muteLabel, Modifier.size(26.dp))
            }
        }
        val callLabel = stringResource(if (ending) R.string.voice_end
            else if ((attempted || state.error != null) && state.codingProblem != VoiceCodingProblem.REPLY_UNCERTAIN)
                R.string.voice_retry_call else R.string.voice_start)
        TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
            tooltip = { PlainTooltip { Text(callLabel) } }, state = rememberTooltipState()) {
            FilledIconButton(onClick = if (ending) onEnd else onStart, enabled = ending || canStart,
                modifier = Modifier.size(callSize).semantics { stateDescription = status },
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = if (ending) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    contentColor = if (ending) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary)) {
                Icon(if (ending) Lucide.PhoneOff else Lucide.Phone, callLabel, Modifier.size(30.dp))
            }
        }
        val speakerLabel = stringResource(when {
            !state.canToggleSpeaker && !state.speakerAvailable -> R.string.voice_speaker_unavailable
            state.speaker -> R.string.voice_speaker_off
            else -> R.string.voice_speaker_on
        })
        val outputLabel = stringResource(when {
            state.speaker -> R.string.voice_speaker_audio
            state.headphones -> R.string.voice_audio_headphones
            else -> R.string.voice_audio_automatic
        })
        TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
            tooltip = { PlainTooltip { Text(speakerLabel) } }, state = rememberTooltipState()) {
            FilledIconToggleButton(checked = state.speaker, onCheckedChange = { onSpeaker() }, enabled = state.canToggleSpeaker,
                modifier = Modifier.size(ordinarySize).semantics { selected = state.speaker; stateDescription = outputLabel },
                colors = IconButtonDefaults.filledIconToggleButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, contentColor = MaterialTheme.colorScheme.onSurface,
                    checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer)) {
                Icon(if (state.headphones && !state.speaker) Lucide.Headphones else Lucide.Volume2, speakerLabel, Modifier.size(26.dp))
            }
        }
    }
}

@Composable
private fun VoiceCallMessages(
    state: VoiceUiState, setup: VoiceSetupState, canStart: Boolean, inCall: Boolean, pendingStart: Boolean,
    onSetup: () -> Unit, onOpenSession: () -> Unit, fontSize: String, compactMessages: Boolean,
    modifier: Modifier = Modifier, bottomInset: Dp = 0.dp,
    showBackendAnswers: Boolean = false,
) {
    val messages = remember(state.transcript) { visibleVoiceTranscript(state.transcript) }
    val scroll = rememberScrollState()
    var following by remember { mutableStateOf(true) }
    var observedTextSentCount by remember { mutableLongStateOf(state.textSentCount) }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.isScrollInProgress to scroll.canScrollForward }.collect { (scrolling, forward) ->
            if (scrolling) following = !forward
        }
    }
    LaunchedEffect(messages.lastOrNull()?.text, state.textSentCount, scroll.maxValue) {
        if (state.textSentCount > observedTextSentCount) following = true
        observedTextSentCount = state.textSentCount
        if (!scroll.isScrollInProgress && following) scroll.scrollTo(scroll.maxValue)
    }
    Column(modifier.testTag("voiceTranscriptViewport")
        .verticalScroll(scroll).padding(top = 8.dp, bottom = bottomInset + 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        VoiceTranscriptMessages(messages, fontSize = fontSize, compact = compactMessages,
            backendAnswers = state.backendAnswers, showBackendAnswers = showBackendAnswers,
            onAnswerInteraction = { following = false })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceCallNotices(
    state: VoiceUiState, setup: VoiceSetupState, canStart: Boolean, inCall: Boolean, pendingStart: Boolean,
    onSetup: () -> Unit, onOpenSession: () -> Unit,
) {
    val problem = setup.targetProblem ?: state.codingProblem
        ?: VoiceCodingProblem.UNSUPPORTED.takeIf { state.loaded && state.selected != null &&
            state.phase != VoicePhase.LOADING && !state.capabilities.delegation }
    val hasInput = state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty()
    val textDetail = when (state.textProblem) {
        VoiceTextProblem.UNAVAILABLE -> R.string.voice_text_unavailable
        VoiceTextProblem.SUPERSEDED -> R.string.voice_text_superseded
        VoiceTextProblem.UNCERTAIN -> R.string.voice_text_uncertain
        VoiceTextProblem.FAILED -> R.string.voice_text_failed
        null -> null
    }
    val details = listOfNotNull(
        problem?.let { stringResource(codingErrorString(it)) },
        if (state.permissionDenied) stringResource(R.string.voice_permission_denied) else null,
        state.error?.let { stringResource(voiceErrorString(it,
            state.credentialSource == VoiceCredentialSource.PHONE_OPENAI_KEY)) },
        if (state.playbackLimited) stringResource(R.string.voice_playback_limited) else null,
        // The correlation failure explains the block more specifically than a generic text error.
        textDetail?.takeUnless { problem == VoiceCodingProblem.REPLY_UNCERTAIN }?.let { stringResource(it) },
    ).distinct()
    val summary = when {
        problem != null -> stringResource(codingErrorSummaryString(problem))
        state.permissionDenied -> stringResource(R.string.voice_permission_denied_short)
        state.error != null -> stringResource(R.string.voice_call_error_short)
        state.textProblem == VoiceTextProblem.UNAVAILABLE -> stringResource(R.string.voice_text_unavailable_short)
        state.textProblem == VoiceTextProblem.SUPERSEDED -> stringResource(R.string.voice_text_superseded_short)
        state.textProblem == VoiceTextProblem.UNCERTAIN -> stringResource(R.string.voice_text_uncertain_short)
        state.textProblem == VoiceTextProblem.FAILED -> stringResource(R.string.voice_target_failed_short)
        state.playbackLimited -> stringResource(R.string.voice_playback_limited_short)
        else -> null
    }
    var showDetails by remember(details) { mutableStateOf(false) }
    if (summary != null) {
        val detailsLabel = stringResource(R.string.voice_notice_show_details)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voiceCallErrorSummary")
            .clickable(role = Role.Button, onClickLabel = detailsLabel) { showDetails = true }
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Lucide.Info, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            Text(summary, Modifier.weight(1f).testTag("voiceCallErrorSummaryText"),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(Lucide.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    // Required approvals stay directly accessible, not hidden behind the error-details dialog.
    if (hasInput) {
        val inputDescription = stringResource(R.string.voice_input_needed,
            state.pendingPermissions.size, state.pendingQuestions.size)
        TextButton(onClick = onOpenSession, modifier = Modifier.fillMaxWidth()
            .semantics { stateDescription = inputDescription }) {
            Icon(Lucide.MessageCircle, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.voice_review_permissions), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    if (showDetails && summary != null) AppDialog(onDismissRequest = { showDetails = false },
        modifier = Modifier.fillMaxWidth().testTag("voiceCallErrorDetails")) {
        Text(stringResource(R.string.voice_notice_details_title), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp)
                .semantics { heading() })
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            details.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppSecondaryButton(onClick = { showDetails = false }) { Text(stringResource(R.string.close)) }
            if (problem != VoiceCodingProblem.REPLY_UNCERTAIN &&
                (state.error != null || problem == VoiceCodingProblem.UNSUPPORTED ||
                    !canStart && !inCall && !pendingStart && problem == null)) {
                AppSecondaryButton(onClick = { showDetails = false; onSetup() }) {
                    Text(stringResource(R.string.voice_fix_setup))
                }
            }
            if (setup.launch != null && (problem != null || state.textProblem != null)) {
                AppPrimaryButton(onClick = { showDetails = false; onOpenSession() }) {
                    Text(stringResource(R.string.voice_open_session))
                }
            }
        }
    }
}
