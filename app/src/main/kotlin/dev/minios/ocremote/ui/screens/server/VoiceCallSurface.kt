package dev.minios.ocremote.ui.screens.server

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceTextProblem
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import kotlinx.coroutines.flow.StateFlow

/** Window-based classification retained for the composer geometry contract. */
internal fun voiceWideCall(width: Float, height: Float): Boolean =
    width >= 720f || width >= 520f && width > height * 1.3f

/** Compact call controls with an explicitly expanded, bounded text conversation. */
@Composable
internal fun VoiceCallSurface(
    state: VoiceUiState, setup: VoiceSetupState,
    pendingStart: Boolean = false, attempted: Boolean = false, canStart: Boolean = false,
    onClose: () -> Unit = {}, onCollapse: () -> Unit = onClose,
    onSetup: () -> Unit = {}, onMute: () -> Unit = {},
    onEnd: () -> Unit = {}, onStart: () -> Unit = {}, onOpenSession: () -> Unit = {},
    onSpeaker: () -> Unit = {}, onOpenCoding: () -> Unit = onOpenSession,
    onTextChanged: (String) -> Unit = {}, onSendText: () -> Unit = {},
    fontSize: String = "medium", compactMessages: Boolean = false,
    audioLevels: StateFlow<VoiceAudioLevels>? = null,
    showBackendAnswers: Boolean = false,
    onShowBackendAnswers: (Boolean) -> Unit = {},
    orbPlacement: VoiceOrbPlacement? = null,
    elapsedSeconds: Long = 0L,
    confirmationPending: Boolean = false,
    modifier: Modifier = Modifier,
    onStartWithText: () -> Unit = {},
    onCompactOrbPlaced: ((LayoutCoordinates) -> Unit)? = null,
    transcriptPresentation: MutableState<Boolean>? = null,
) {
    key(setup.launch, state.callGeneration) {
        val placement = orbPlacement ?: rememberSaveable(saver = VoiceOrbPlacement.Saver) { VoiceOrbPlacement() }
        val reader = transcriptPresentation ?: rememberSaveable { mutableStateOf(false) }
        val readerListState = rememberLazyListState()
        val presentationState = rememberSaveableStateHolder()
        var expanded by placement.reveal
        val active = state.phase == VoicePhase.ACTIVE
        val inCall = state.phase in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)
        val canComposeBeforeCall = state.isPreCall && setup.voiceOptions.responsesEnabled && (canStart || pendingStart ||
            setup.preferencesLoaded && setup.preferredModel != null && state.credentialReady)
        var preCallExpanded by rememberSaveable(state.isPreCall) { mutableStateOf(false) }
        val transcriptRows = remember(state.transcript, state.backendAnswers, showBackendAnswers) {
            voiceTranscriptRows(state.transcript, state.backendAnswers, showBackendAnswers)
        }
        val canExpand = active || transcriptRows.isNotEmpty()
        val textMode = if (canComposeBeforeCall) preCallExpanded else canExpand && expanded > 0f
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        var observedTextSentCount by remember { mutableLongStateOf(state.textSentCount) }
        LaunchedEffect(state.textSentCount) {
            if (active && state.textSentCount > observedTextSentCount) expanded = 1f
            observedTextSentCount = state.textSentCount
        }
        LaunchedEffect(active) { if (!active) focus.clearFocus() }
        val title = setup.sessionTitle?.takeIf { it.isNotBlank() } ?: setup.launch?.sessionId
            ?: stringResource(R.string.voice_scope_global_title)
        BackHandler(enabled = reader.value) { reader.value = false }
        if (reader.value) {
            presentationState.SaveableStateProvider("reader") {
                VoiceTranscriptReader(transcriptRows, title, readerListState, fontSize, compactMessages,
                    onBack = { reader.value = false }, modifier = modifier)
            }
        } else presentationState.SaveableStateProvider("controls") {
            val sound = audioLevels?.collectAsState()?.value ?: VoiceAudioLevels()
            val mode = voiceOrbMode(state.phase, state.muted, sound, state.assistantWorking || state.textSending,
                confirmationPending || state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty(),
                standby = state.liveStandby)
            val status = stringResource(when {
                pendingStart -> R.string.voice_start_pending
                attempted && state.phase == VoicePhase.IDLE -> R.string.voice_call_ended
                else -> mode.statusLabel(state.phase)
            })
            val chatEnabled = setup.launch != null && setup.sessionNavigationAvailable
            BoxWithConstraints(modifier.fillMaxWidth()) {
                val shortViewport = maxHeight < 250.dp
                // Below this, a separate footer would leave less than a touch target in the chrome.
                val minHeightForFooter = if (textMode) 188.dp else 124.dp
                val composerLines = if (maxHeight < 380.dp) 1 else 3
                val editorState = if (state.textProblem == null) state else state.copy(textProblem = null)
                VoiceCompactCallPanel(
                    state = state, title = title, status = status, elapsedSeconds = elapsedSeconds,
                    audioLevels = sound, onMute = onMute, onEnd = onEnd,
                    onOpen = {
                        focus.clearFocus()
                        if (canComposeBeforeCall) preCallExpanded = !textMode
                        else expanded = if (textMode) 0f else 1f
                    },
                    onCollapse = onCollapse, onClose = onClose,
                    confirmationPending = confirmationPending,
                    openEnabled = canComposeBeforeCall || canExpand, textExpanded = textMode,
                    canStart = canStart, pendingStart = pendingStart, attempted = attempted,
                    onStart = { focus.clearFocus(); onStart() }, onSpeaker = onSpeaker,
                    onOpenSession = onOpenCoding.takeIf { chatEnabled },
                    headerActions = {
                        VoiceCallSettings(state, showBackendAnswers, onShowBackendAnswers, onSetup)
                    },
                    shortViewport = shortViewport,
                    onCompactOrbPlaced = onCompactOrbPlaced,
                    scrollWindowActions = maxHeight < minHeightForFooter,
                    composer = {
                        if (textMode && canComposeBeforeCall) {
                            VoiceTextComposer(editorState, onTextChanged,
                                onSend = { focus.clearFocus(); onStartWithText() },
                                maxLines = composerLines, preCall = true, canStart = canStart, pendingStart = pendingStart,
                                showHints = !shortViewport)
                        } else if (textMode && !state.liveResponsesUnavailable) {
                            VoiceTextComposer(editorState, onTextChanged, onSendText,
                                maxLines = composerLines, showHints = !shortViewport)
                        }
                    },
                ) {
                    VoiceCallNotices(state, setup, canStart, inCall, pendingStart, onSetup, onOpenSession)
                    if (shortViewport && textMode && !state.liveResponsesUnavailable && (canComposeBeforeCall || active)) {
                        VoiceTextComposerHints(editorState, preCall = canComposeBeforeCall)
                    }
                    if (transcriptRows.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                keyboard?.hide()
                                focus.clearFocus()
                                reader.value = true
                            },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("voiceReadTranscript"),
                        ) {
                            Icon(Lucide.FileText, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.voice_read_transcript))
                        }
                    }
                    if (textMode && (!canComposeBeforeCall || canExpand)) {
                        HorizontalDivider(Modifier.padding(top = 6.dp))
                        val transcriptSize = if (shortViewport) Modifier.heightIn(max = 100.dp) else Modifier.weight(1f)
                        VoiceCallMessages(transcriptRows, state.textSentCount, fontSize, compactMessages,
                            Modifier.fillMaxWidth().then(transcriptSize))
                    }
                }
            }
        }
    }
}

/** The same small controls are used in the modal, with no media ownership or full-screen scaffold. */
@Composable
internal fun VoiceCompactCallPanel(
    state: VoiceUiState,
    title: String,
    status: String,
    elapsedSeconds: Long,
    audioLevels: VoiceAudioLevels = VoiceAudioLevels(),
    onMute: () -> Unit,
    onEnd: () -> Unit,
    onOpen: () -> Unit,
    onCollapse: () -> Unit,
    onClose: () -> Unit = onCollapse,
    confirmationPending: Boolean = false,
    openEnabled: Boolean = true,
    textExpanded: Boolean = false,
    canStart: Boolean = false,
    pendingStart: Boolean = false,
    attempted: Boolean = false,
    onStart: () -> Unit = {},
    onSpeaker: (() -> Unit)? = null,
    onOpenSession: (() -> Unit)? = null,
    headerActions: @Composable RowScope.() -> Unit = {},
    shortViewport: Boolean = false,
    scrollWindowActions: Boolean = false,
    onCompactOrbPlaced: ((LayoutCoordinates) -> Unit)? = null,
    composer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit = {},
) {
    val desktop = LocalSettingsDesktopLayout.current
    val ending = pendingStart || state.phase in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)
    val muteLabel = stringResource(if (state.muted) R.string.voice_unmute else R.string.voice_mute)
    val callLabel = stringResource(if (ending) R.string.voice_end
        else if ((attempted || state.error != null) && state.codingProblem != VoiceCodingProblem.REPLY_UNCERTAIN)
            R.string.voice_retry_call else R.string.voice_start)
    val windowActions: @Composable () -> Unit = {
        IconButton(onClick = onCollapse, modifier = Modifier.size(48.dp).testTag("voiceCompactCollapse")) {
            Icon(Lucide.ChevronDown, stringResource(R.string.voice_hide_controls))
        }
        if (!ending) IconButton(onClick = onClose,
            modifier = Modifier.size(48.dp).testTag("voiceCompactClose")) {
            Icon(Lucide.X, stringResource(R.string.close))
        }
    }
    val chromeScroll = rememberScrollState()
    val chromeModifier = if (shortViewport) {
        Modifier.testTag("voiceCallChromeScroll").verticalScroll(chromeScroll)
    } else Modifier
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (shortViewport) 6.dp else 12.dp)
        .testTag("voiceCompactCallPanel")) {
        // Measure the composer and phone footer before allocating the remaining viewport to chrome and transcript.
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).then(chromeModifier)) {
            Row(Modifier.fillMaxWidth().testTag("voiceTopPanel"), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).heightIn(min = 48.dp)
                    .clickable(enabled = onOpenSession != null, role = Role.Button,
                        onClickLabel = stringResource(R.string.voice_open_session)) { onOpenSession?.invoke() }
                    .testTag("voiceOpenCodingSession").padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.Center) {
                    Text(stringResource(R.string.voice_talking_in), style = MaterialTheme.typography.labelSmall,
                        color = if (onOpenSession != null) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (onOpenSession != null) 1f else 0.38f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("voiceCompactSessionTitle"))
                }
                IconToggleButton(checked = textExpanded, onCheckedChange = { onOpen() }, enabled = openEnabled,
                    modifier = Modifier.size(48.dp).testTag("voiceCompactOpenConversation")) {
                    Icon(if (textExpanded) Lucide.ArrowDownToLine else Lucide.MessageSquare,
                        stringResource(if (textExpanded) R.string.chat_collapse else R.string.voice_open_conversation),
                        tint = if (!openEnabled) LocalContentColor.current else if (textExpanded)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                headerActions()
                if (desktop) windowActions()
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp).testTag("voiceCallControls"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.size(56.dp).clip(CircleShape).testTag("voiceCompactOrb")
                    .then(if (onCompactOrbPlaced == null) Modifier else Modifier.onGloballyPositioned(onCompactOrbPlaced))) {
                    VoiceCallOrb(state.phase, state.muted, Modifier.fillMaxSize().testTag("voiceCallOrb"),
                        audioLevels, state.assistantWorking || state.textSending,
                        confirming = confirmationPending || state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty(),
                        standby = state.liveStandby)
                }
                Text("%02d:%02d".format(elapsedSeconds / 60L, elapsedSeconds % 60L),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).padding(horizontal = 4.dp).testTag("voiceCallElapsed"))
                IconToggleButton(checked = state.muted, onCheckedChange = { onMute() }, enabled = state.canToggleMute,
                    modifier = Modifier.size(48.dp).testTag("voiceCompactMute"),
                    colors = IconButtonDefaults.iconToggleButtonColors(checkedContentColor = MaterialTheme.colorScheme.primary)) {
                    Icon(if (state.muted) Lucide.MicOff else Lucide.Mic, muteLabel)
                }
                FilledIconButton(onClick = if (ending) onEnd else onStart,
                    enabled = if (ending) state.phase != VoicePhase.STOPPING else canStart,
                    modifier = Modifier.size(48.dp).testTag("voiceCompactEnd").semantics {
                        stateDescription = status
                        liveRegion = LiveRegionMode.Polite
                    },
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (ending) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        contentColor = if (ending) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary)) {
                    Icon(if (ending) Lucide.PhoneOff else Lucide.Phone, callLabel)
                }
                if (onSpeaker != null) VoiceSpeakerControl(state, onSpeaker)
            }
            if (!desktop && scrollWindowActions) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { windowActions() }
            }
            content()
        }
        composer()
        if (!desktop && !scrollWindowActions) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { windowActions() }
        }
    }
}

@Composable
private fun VoiceSpeakerControl(state: VoiceUiState, onSpeaker: () -> Unit) {
    val speakerLabel = stringResource(when {
        state.phase == VoicePhase.ACTIVE && !state.speakerAvailable -> R.string.voice_speaker_unavailable
        state.speaker -> R.string.voice_speaker_off
        else -> R.string.voice_speaker_on
    })
    val outputLabel = stringResource(when {
        state.speaker -> R.string.voice_speaker_audio
        state.headphones -> R.string.voice_audio_headphones
        else -> R.string.voice_audio_automatic
    })
    IconToggleButton(checked = state.speaker, onCheckedChange = { onSpeaker() },
        enabled = state.canToggleSpeaker,
        modifier = Modifier.size(48.dp).testTag("voiceCompactSpeaker")
            .semantics { selected = state.speaker; stateDescription = outputLabel }) {
        Icon(if (state.headphones && !state.speaker) Lucide.Headphones else Lucide.Volume2, speakerLabel)
    }
}

@Composable
private fun VoiceCallSettings(
    state: VoiceUiState, showBackendAnswers: Boolean, onShowBackendAnswers: (Boolean) -> Unit, onSetup: () -> Unit,
) {
    val active = state.phase == VoicePhase.ACTIVE
    var expanded by remember(active) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { if (active) expanded = true else onSetup() },
            modifier = Modifier.size(48.dp).testTag("voiceCallSettings")) {
            Icon(Lucide.Settings, stringResource(R.string.voice_fix_setup))
        }
        AppDropdownMenu(expanded = active && expanded, onDismissRequest = { expanded = false }) {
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
            AppDropdownMenuItem(text = { Text(stringResource(R.string.voice_fix_setup)) },
                onClick = { expanded = false; onSetup() }, modifier = Modifier.testTag("voiceCallFullSetup"))
        }
    }
}

@Composable
private fun VoiceCallMessages(
    rows: List<VoiceTranscriptRow>, textSentCount: Long, fontSize: String, compactMessages: Boolean,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    var following by rememberSaveable { mutableStateOf(true) }
    var observedTextSentCount by remember { mutableLongStateOf(textSentCount) }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.isScrollInProgress to scroll.canScrollForward }.collect { (scrolling, forward) ->
            if (scrolling) following = !forward
        }
    }
    LaunchedEffect(rows, textSentCount, scroll.maxValue) {
        if (textSentCount > observedTextSentCount) following = true
        observedTextSentCount = textSentCount
        // A restored preview may not have measured its content in the new viewport yet.
        if (scroll.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        if (!scroll.isScrollInProgress && following) scroll.scrollTo(scroll.maxValue)
    }
    Column(modifier.testTag("voiceTranscriptViewport").verticalScroll(scroll).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        VoiceTranscriptRows(rows, fontSize, compactMessages, onAnswerInteraction = { following = false })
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
    if (inCall && state.liveResponsesUnavailable) {
        Text(stringResource(R.string.voice_responses_unavailable),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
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
