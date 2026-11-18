package dev.minios.ocremote.ui.screens.server

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.readableContentWidth

/** Settings is configuration-only. Only a session-menu route carries authorization to start audio/coding. */
@Composable
fun VoiceScreen(
    onNavigateBack: () -> Unit,
    onOpenSession: (VoiceSessionLaunch) -> Boolean,
    viewModel: VoiceViewModel = hiltViewModel(),
) {
    val state by viewModel.controller.state.collectAsState()
    val setup by viewModel.setup.collectAsState()
    val phone by viewModel.phoneState.collectAsState()
    val reasoningPhone by viewModel.reasoningPhoneState.collectAsState()
    val connected by viewModel.connected.collectAsState()
    val readingAutoHide by viewModel.readingAutoHide.collectAsState(initial = true)
    val readingHideStatus by viewModel.readingHideStatus.collectAsState(initial = true)
    val readingHideNavigation by viewModel.readingHideNavigation.collectAsState(initial = false)
    val chatFontSize by viewModel.chatFontSize.collectAsState(initial = "medium")
    val compactMessages by viewModel.compactMessages.collectAsState(initial = false)
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var permissionToken by remember { mutableStateOf<Long?>(null) }
    var attempted by rememberSaveable { mutableStateOf(false) }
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
    fun close() { permissionToken = null; viewModel.close(); onNavigateBack() }
    BackHandler { close() }
    LaunchedEffect(viewModel) { viewModel.open() }
    DisposableEffect(lifecycle, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) viewModel.foregroundStarted()
            if (event == Lifecycle.Event.ON_STOP) { permissionToken = null; viewModel.foregroundStopped() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); viewModel.foregroundStopped() }
    }
    val configuring = voiceShowsSetup(setup, state, attempted)
    if (configuring) {
        VoiceSetupSurface(state, setup, phone, connected,
            onClose = ::close, onSource = viewModel::source, onModel = viewModel::selectModel,
            onRefresh = viewModel.controller::refresh,
            onKey = viewModel::useKey, onDeleteKey = viewModel::deleteKey,
            reasoningPhone = reasoningPhone, onReasoning = viewModel::reasoning,
            onReasoningKey = viewModel::useReasoningKey, onDeleteReasoningKey = viewModel::deleteReasoningKey,
            onRefreshReasoning = viewModel::refreshReasoningModels,
            onSubscriptionSignIn = viewModel::subscriptionSignIn,
            onSubscriptionCancel = viewModel::subscriptionCancelSignIn,
            onSubscriptionSignOut = viewModel::subscriptionSignOut,
            onSubscriptionWelcome = viewModel::subscriptionWelcomeDismissed,
            loadProxy = viewModel::loadProxy, saveProxy = viewModel::saveProxy,
            onDone = {
                viewModel.finishSetup { if (setup.launch == null) close() }
            })
    } else {
        VoiceCallSurface(state, setup, permissionToken != null || setup.targetLoading, attempted,
            canStart = connected && viewModel.modelReady() &&
                (setup.reasoning.source in setOf(dev.minios.ocremote.data.voice.VoiceReasoningSource.PHONE_SUBSCRIPTION,
                        dev.minios.ocremote.data.voice.VoiceReasoningSource.PHONE_RESPONSES) &&
                    VoiceEngine.of(state.selected.orEmpty()) == VoiceEngine.LIVE ||
                    setup.targetProblem !in setOf(VoiceCodingProblem.CHANGED, VoiceCodingProblem.DELETED)) &&
                state.capabilities.delegation && state.copy(executionRequested = false).canStart &&
                !setup.targetLoading && permissionToken == null,
            readingAutoHide = readingAutoHide, readingHideStatus = readingHideStatus,
            readingHideNavigation = readingHideNavigation, fontSize = chatFontSize, compactMessages = compactMessages,
            audioLevels = viewModel.controller.audioLevels,
            onClose = ::close,
            onSetup = { permissionToken = null; viewModel.changeSetup() },
            onMute = viewModel.controller::mute,
            onSpeaker = viewModel.controller::toggleSpeaker,
            onTextChanged = viewModel.controller::textDraft,
            onSendText = { viewModel.controller.sendText() },
            onEnd = { permissionToken = null; attempted = true; viewModel.end() },
            onStart = {
                viewModel.requestStart { token ->
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        viewModel.foregroundStopped()
                    } else {
                        attempted = true
                        if (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                            permissionToken = token
                            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else microphonePermission(token)
                    }
                }
            },
            onOpenSession = {
                viewModel.requestSessionLaunch()?.let { launch ->
                    viewModel.foregroundStopped()
                    if (onOpenSession(launch)) viewModel.close()
                    else viewModel.controller.executionProblem(VoiceCodingProblem.UNAVAILABLE)
                }
            })
    }
}

internal fun voiceShowsSetup(setup: VoiceSetupState, state: VoiceUiState, attempted: Boolean): Boolean =
    state.phase !in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING) &&
    (setup.launch == null || setup.editing || !attempted && (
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
        Text(stringResource(R.string.voice_saved_model_unavailable), color = MaterialTheme.colorScheme.error)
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
