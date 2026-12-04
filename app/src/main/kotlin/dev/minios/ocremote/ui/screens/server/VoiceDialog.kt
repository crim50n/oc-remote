package dev.minios.ocremote.ui.screens.server

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import kotlinx.coroutines.delay

private enum class VoiceContextSettings { EDITABLE, READ_ONLY }

/** Modal attachment to the retained application assistant; Start remains explicit. */
@Composable
internal fun VoiceScreen(
    onNavigateBack: () -> Unit,
    onOpenSession: (VoiceSessionLaunch) -> Boolean,
    viewModel: VoiceViewModel = hiltViewModel(),
    callSnapshot: VoiceCallSnapshot? = null,
    confirmationPending: Boolean = false,
    entrance: VoiceOrbEntrance? = null,
    returning: VoiceOrbReturn? = null,
    onMinimize: ((VoiceOrbPlacement, () -> Unit) -> Unit)? = null,
) {
    val state by viewModel.controller.state.collectAsState()
    val setup by viewModel.setup.collectAsState()
    val chatFontSize by viewModel.chatFontSize.collectAsState(initial = "medium")
    val compactMessages by viewModel.compactMessages.collectAsState(initial = false)
    val showVoiceBackendAnswers by viewModel.showVoiceBackendAnswers.collectAsState(initial = false)
    val orbPlacement = viewModel.transcriptOrbPlacement
    val callId = viewModel.controller.activeCallIdentity()?.id
    SideEffect { orbPlacement.bind(callId) }
    val presentedCall = callSnapshot?.takeIf { it.ownerCallId == callId }
    val elapsed by produceState(0L, presentedCall?.id, presentedCall?.startedMonotonicMs) {
        if (presentedCall != null) while (true) {
            value = voiceCallElapsedSeconds(presentedCall, System.nanoTime() / 1_000_000)
            delay(1000)
        }
    }
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var permissionToken by remember { mutableStateOf<Long?>(null) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    var minimizing by rememberSaveable { mutableStateOf(false) }
    val completeRestoredMinimize = remember { minimizing }
    var contextSettings by rememberSaveable { mutableStateOf<VoiceContextSettings?>(null) }
    var compactOrb by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionToken?.let { token ->
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) viewModel.permissionResult(token, granted)
            else viewModel.foregroundStopped()
        }
        permissionToken = null
    }
    fun microphonePermission(token: Long) {
        permissionToken = token
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            permissionToken = null
            viewModel.permissionResult(token, true)
        } else permission.launch(Manifest.permission.RECORD_AUDIO)
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionToken?.let { token ->
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) viewModel.foregroundStopped()
            else if (granted) microphonePermission(token)
            else { permissionToken = null; viewModel.notificationsDenied(token) }
        }
    }
    fun startCall(sendDraft: Boolean) {
        if (minimizing || permissionToken != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val onPermission: (Long) -> Unit = { token ->
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                viewModel.foregroundStopped()
            } else {
                attempted = true
                if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                        Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    permissionToken = token
                    notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else microphonePermission(token)
            }
        }
        if (sendDraft) viewModel.requestStartWithText(onPermission) else viewModel.requestStart(onPermission)
    }
    fun close() {
        if (minimizing) return
        permissionToken = null
        viewModel.close()
        onNavigateBack()
    }
    fun collapse() {
        if (minimizing) return
        minimizing = true
        permissionToken = null
        // An explicit chevron may be pressed with the keyboard shown. Back still goes
        // through the native IME before this handler is called.
        keyboard?.hide()
        focus.clearFocus()
        if (onMinimize != null) {
            viewModel.prepareMinimize()
            onMinimize(viewModel.overlayOrbPlacement, viewModel::close)
        } else {
            viewModel.collapsePresentation()
            onNavigateBack()
        }
    }
    fun closeAssistant() {
        if (minimizing) return
        permissionToken = null
        viewModel.closePresentation()
        onNavigateBack()
    }
    BackHandler { if (contextSettings != null) contextSettings = null else collapse() }
    LaunchedEffect(viewModel) {
        if (completeRestoredMinimize) {
            // Rotation invalidates screen coordinates, not the user's minimize intent.
            viewModel.collapsePresentation()
            onNavigateBack()
        } else viewModel.open()
    }
    DisposableEffect(lifecycle, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) viewModel.foregroundStarted()
            if (event == Lifecycle.Event.ON_STOP) { permissionToken = null; viewModel.foregroundStopped() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); viewModel.foregroundStopped() }
    }
    val configuring = voiceShowsSetup(setup, state, attempted)
    val transcriptOpen = key(setup.launch, state.callGeneration) { rememberSaveable { mutableStateOf(false) } }
    // Outside taps used to be handled by Navigation's dialog and simply popped the entry.
    // Its full-size window now delegates that same action to the backdrop.
    VoiceModalFrame(
        entrance = entrance, returning = returning,
        onDismissRequest = {
            if (transcriptOpen.value) transcriptOpen.value = false
            else if (!minimizing) onNavigateBack()
        },
        compactOrbOnScreen = { compactOrb?.voiceBoundsOnScreen() },
        readingTranscript = transcriptOpen.value,
    ) {
        if (configuring && !transcriptOpen.value) {
            VoiceSetupForm(
                viewModel.setupOwner, state, setup, showVoiceBackendAnswers, viewModel::setShowVoiceBackendAnswers,
                onClose = ::close, onDone = { viewModel.finishSetup() },
            )
        } else {
            VoiceCallSurface(state, setup, permissionToken != null || setup.targetLoading, attempted,
                canStart = viewModel.canStart() && !setup.targetLoading && permissionToken == null,
                fontSize = chatFontSize, compactMessages = compactMessages,
                showBackendAnswers = showVoiceBackendAnswers,
                onShowBackendAnswers = viewModel::setShowVoiceBackendAnswers,
                audioLevels = viewModel.controller.audioLevels,
                orbPlacement = orbPlacement,
                elapsedSeconds = elapsed,
                confirmationPending = confirmationPending,
                onCompactOrbPlaced = { compactOrb = it },
                transcriptPresentation = transcriptOpen,
                onClose = ::closeAssistant, onCollapse = ::collapse,
                onSetup = {
                    // Leave the same call panel and draft mounted, even before a call.
                    contextSettings = if (permissionToken == null && viewModel.canEditCallSetup())
                        VoiceContextSettings.EDITABLE else VoiceContextSettings.READ_ONLY
                },
                onMute = viewModel.controller::mute,
                onSpeaker = viewModel.controller::toggleSpeaker,
                onTextChanged = viewModel.controller::textDraft,
                onSendText = { viewModel.controller.sendText() },
                onStartWithText = { startCall(sendDraft = true) },
                onEnd = {
                    if (!minimizing) {
                        permissionToken = null
                        attempted = true
                        viewModel.end()
                    }
                },
                onStart = { startCall(sendDraft = false) },
                onOpenSession = {
                    viewModel.requestSessionLaunch()?.let { launch ->
                        viewModel.foregroundStopped()
                        if (onOpenSession(launch)) viewModel.close()
                        else viewModel.controller.executionProblem(VoiceCodingProblem.UNAVAILABLE)
                    }
                })
        }
    }
    contextSettings?.let { mode ->
        val dismiss = { contextSettings = null }
        var shown by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { shown = false } }
        AppSettingsDialogLayout(
            title = stringResource(R.string.voice_setup_title),
            onDismissRequest = dismiss,
            modifier = Modifier.testTag("voiceContextSettings"),
        ) {
            VoiceSetupForm(
                viewModel.setupOwner, state, setup, showVoiceBackendAnswers, viewModel::setShowVoiceBackendAnswers,
                onClose = dismiss,
                onDone = {
                    if (mode == VoiceContextSettings.EDITABLE) {
                        viewModel.finishSetup { if (shown) dismiss() }
                    } else dismiss()
                },
                showHeader = false,
                lockConfiguration = mode == VoiceContextSettings.READ_ONLY,
                doneEnabled = { phone ->
                    mode == VoiceContextSettings.READ_ONLY || voiceCanFinishSetup(setup, state, phone)
                },
            )
        }
    }
}

internal fun voiceShowsSetup(setup: VoiceSetupState, state: VoiceUiState, attempted: Boolean): Boolean =
    state.phase !in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING) &&
    (setup.editing || !attempted && (
        !setup.preferencesLoaded || setup.preferredModel == null || !state.credentialReady ||
            state.loaded && state.models.none {
                it.model == setup.preferredModel && it.available && VoiceEngine.of(it.model) != null
            }
    ))

/** Read-only catalog compatibility fixture; production never starts a standalone call here. */
@Composable
fun VoiceDialog(state: VoiceUiState, controller: VoiceController, connected: Boolean) {
    if (state.visible) AppDialog(onDismissRequest = controller::close) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle, controller) {
            val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) controller.stop() }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer); controller.stop() }
        }
        Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.voice_title), style = MaterialTheme.typography.titleLarge)
            if (state.phase == VoicePhase.LOADING) Text(stringResource(R.string.voice_loading))
            VoiceModelPicker(state, controller::select)
            TextButton(onClick = controller::refresh, enabled = connected && state.phase == VoicePhase.IDLE) {
                Text(stringResource(R.string.voice_refresh))
            }
            Button(onClick = {}, enabled = false) { Text(stringResource(R.string.voice_start)) }
            TextButton(onClick = controller::close) { Text(stringResource(R.string.close)) }
        }
    }
}

@Composable
internal fun VoiceModelPicker(state: VoiceUiState, choose: (String) -> Unit, preferred: String? = null, enabled: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }
    var showOther by remember { mutableStateOf(false) }
    LaunchedEffect(state.credentialSource, state.loaded, enabled) { expanded = false; showOther = false }
    val selected = preferred ?: state.selected
    val primary = primaryVoiceModels(state.models, selected, state.modelCallStatus)
    val editable = enabled && state.loaded && state.phase == VoicePhase.IDLE
    VoiceSettingField(stringResource(R.string.voice_model_label), selected ?: stringResource(R.string.voice_select_model),
        editable, { showOther = false; expanded = true })
    if (expanded && editable) VoiceChoiceDialog(
        title = stringResource(R.string.voice_select_model), onDismissRequest = { expanded = false },
    ) {
        items(if (showOther) state.models else primary, key = { it.model }) { model ->
            val supported = VoiceEngine.of(model.model) != null
            val outcome = state.modelCallStatus[model.model]
            val status = stringResource(when {
                !supported -> R.string.voice_engine_unsupported
                outcome == VoiceModelCallStatus.CONNECTED -> R.string.voice_model_connected
                outcome == VoiceModelCallStatus.ACCESS_DENIED -> R.string.voice_model_access_denied
                outcome == VoiceModelCallStatus.UNAVAILABLE -> R.string.voice_model_rejected
                outcome == VoiceModelCallStatus.FAILED -> R.string.voice_model_attempt_failed
                !model.available -> R.string.voice_credentials_missing
                model.catalogOrigin == dev.minios.ocremote.data.voice.VoiceCatalogOrigin.IMPLEMENTED_PHONE_ROUTE ->
                    R.string.voice_model_eligibility_unknown
                else -> R.string.voice_model_broker_unverified
            }, model.provider)
            VoiceChoiceRow(model.model, status, selected = model.model == selected,
                enabled = supported && model.available && !outcome.blocked()) {
                choose(model.model)
                expanded = false
            }
        }
        if (!showOther && primary.size < state.models.size) item(key = "other-models") {
            VoiceActionRow(stringResource(R.string.voice_model_other_candidates), icon = Lucide.ChevronDown) {
                showOther = true
            }
        }
    }
    if (state.loaded && state.models.none { it.available && VoiceEngine.of(it.model) != null })
        Text(stringResource(R.string.voice_no_models))
    if (state.modelCallStatus[selected].blocked()) Text(stringResource(R.string.voice_model_refresh_access),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    else if (state.loaded && preferred != null && state.models.none { it.model == preferred && it.available && VoiceEngine.of(it.model) != null })
        Text(stringResource(R.string.voice_saved_model_unavailable), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("voiceSavedModelUnavailable"))
}

internal fun voiceErrorString(reason: VoiceFailure.Reason, phone: Boolean) = when (reason) {
    VoiceFailure.Reason.AUTH -> if (phone) R.string.voice_phone_auth_error else R.string.voice_auth_error
    VoiceFailure.Reason.UNSUPPORTED -> R.string.voice_route_unavailable
    VoiceFailure.Reason.UNAVAILABLE -> R.string.voice_provider_unavailable
    VoiceFailure.Reason.MICROPHONE -> R.string.voice_microphone_error
    VoiceFailure.Reason.AUDIO_FOCUS -> R.string.voice_focus_error
    VoiceFailure.Reason.SECURE_TRANSPORT -> R.string.voice_secure_transport
    VoiceFailure.Reason.MODEL_ACCESS_DENIED -> R.string.voice_model_access_denied
    VoiceFailure.Reason.BACKGROUND_UNAVAILABLE -> R.string.voice_background_unavailable
    VoiceFailure.Reason.NOTIFICATIONS_REQUIRED -> R.string.voice_notifications_required
    else -> R.string.voice_connection_error
}
internal fun codingErrorString(problem: VoiceCodingProblem) = when (problem) {
    VoiceCodingProblem.BUSY -> R.string.voice_target_unavailable
    VoiceCodingProblem.DELETED -> R.string.voice_target_deleted
    VoiceCodingProblem.CHANGED -> R.string.voice_target_changed
    VoiceCodingProblem.UNSUPPORTED -> R.string.voice_delegation_unsupported
    VoiceCodingProblem.UNCERTAIN -> R.string.voice_target_uncertain
    VoiceCodingProblem.REPLY_UNCERTAIN -> R.string.voice_target_reply_uncertain_details
    VoiceCodingProblem.FAILED -> R.string.voice_target_failed
    VoiceCodingProblem.TIMEOUT -> R.string.voice_target_timeout
    else -> R.string.voice_target_unavailable
}

internal fun codingErrorSummaryString(problem: VoiceCodingProblem) = when (problem) {
    VoiceCodingProblem.DELETED -> R.string.voice_target_deleted_short
    VoiceCodingProblem.CHANGED -> R.string.voice_target_changed_short
    VoiceCodingProblem.UNSUPPORTED -> R.string.voice_delegation_unsupported_short
    VoiceCodingProblem.UNCERTAIN -> R.string.voice_target_uncertain_short
    VoiceCodingProblem.REPLY_UNCERTAIN -> R.string.voice_target_reply_uncertain
    VoiceCodingProblem.TIMEOUT -> R.string.voice_target_timeout_short
    VoiceCodingProblem.FAILED -> R.string.voice_target_failed_short
    VoiceCodingProblem.BUSY, VoiceCodingProblem.UNAVAILABLE -> R.string.voice_target_unavailable_short
}
