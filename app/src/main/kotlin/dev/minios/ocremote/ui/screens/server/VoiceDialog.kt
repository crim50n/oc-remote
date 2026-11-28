package dev.minios.ocremote.ui.screens.server

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogShape
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.appDialogElevation
import kotlinx.coroutines.delay

private enum class VoiceContextSettings { EDITABLE, READ_ONLY }

/** Modal attachment to the retained application assistant; Start remains explicit. */
@Composable
fun VoiceScreen(
    onNavigateBack: () -> Unit,
    onOpenSession: (VoiceSessionLaunch) -> Boolean,
    viewModel: VoiceViewModel = hiltViewModel(),
    callSnapshot: VoiceCallSnapshot? = null,
    confirmationPending: Boolean = false,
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var permissionToken by remember { mutableStateOf<Long?>(null) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    var contextSettings by rememberSaveable { mutableStateOf<VoiceContextSettings?>(null) }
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
        if (permissionToken != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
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
    fun close() { permissionToken = null; viewModel.close(); onNavigateBack() }
    fun collapse() { permissionToken = null; viewModel.collapsePresentation(); onNavigateBack() }
    fun closeAssistant() { permissionToken = null; viewModel.closePresentation(); onNavigateBack() }
    BackHandler { if (contextSettings != null) contextSettings = null else collapse() }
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
    VoiceModalFrame {
        if (configuring) {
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
                onEnd = { permissionToken = null; attempted = true; viewModel.end() },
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

/** Sized content for Navigation's FloatingWindow. The dialog itself handles outside dismissal. */
@Composable
internal fun VoiceModalFrame(content: @Composable () -> Unit) {
    val visibleWindow = rememberVoiceModalViewport()
    val opacity = remember { Animatable(0f) }
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(placed) { if (placed) opacity.animateTo(1f, tween(160)) }
    // Wrap the actual card instead of filling the dialog window: a press on the exposed
    // session stays outside this content and reaches Navigation's normal dismiss handler.
    BoxWithConstraints(Modifier.widthIn(max = minOf(560.dp, visibleWindow.width)).fillMaxWidth(0.94f)) {
        val availableHeight = minOf(maxHeight, visibleWindow.height)
        // Keep the outside-dismiss strip, but use more of a short IME-resized viewport.
        val panelHeight = maxOf(availableHeight * 0.86f, minOf(224.dp, availableHeight - 8.dp))
            .coerceIn(0.dp, 720.dp)
        Surface(Modifier.fillMaxWidth().heightIn(max = panelHeight).testTag("voiceModalPanel")
            .onGloballyPositioned { placed = true }
            .graphicsLayer { alpha = opacity.value },
            shape = AppDialogShape, color = appDialogContainerColor(), border = appAmoledBorder(),
            tonalElevation = appDialogElevation()) {
            content()
        }
    }
}


/** Native task bounds stay independent of this wrap-content card's last measured height. */
@Composable
private fun rememberVoiceModalViewport(): DpSize {
    val view = LocalView.current
    val density = LocalDensity.current
    var size by remember(view) { mutableStateOf(voiceModalViewport(view)) }
    DisposableEffect(view) {
        val window = view.voiceDialogWindow()
        val previousMode = window?.attributes?.softInputMode
        val previousGravity = window?.attributes?.gravity
        // Compose Dialog otherwise inherits the OEM's window entrance, which can slide in from
        // above even for a bottom-aligned card. This window uses the in-place fade instead.
        window?.setWindowAnimations(0)
        // Keep the wrap-content native window anchored to the resized viewport bottom.
        // A full-height Compose wrapper would steal the native outside-dismiss region.
        window?.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        if (window != null && previousMode != null) {
            // Compose 1.7 keeps a floating window on API 31+ and otherwise defaults to pan.
            // Its platform-width-disabled layout still measures configuration.screenHeightDp,
            // so resize alone also needs the independent native viewport cap below.
            window.setSoftInputMode((previousMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnGlobalLayoutListener { size = voiceModalViewport(view) }
        observer.addOnGlobalLayoutListener(listener)
        size = voiceModalViewport(view)
        onDispose {
            if (observer.isAlive) observer.removeOnGlobalLayoutListener(listener)
            if (window != null && previousMode != null) window.setSoftInputMode(previousMode)
            if (window != null && previousGravity != null) window.setGravity(previousGravity)
        }
    }
    return with(density) { DpSize(size.width.toDp(), size.height.toDp()) }
}

private fun View.voiceDialogWindow() = generateSequence(this) { it.parent as? View }
    .filterIsInstance<DialogWindowProvider>().firstOrNull()?.window

private fun voiceModalViewport(view: View): IntSize {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val manager = view.voiceDialogWindow()?.windowManager ?: view.context.getSystemService(WindowManager::class.java)
        val metrics = manager.currentWindowMetrics
        val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
            WindowInsetsCompat.Type.ime()
        val nativeInsets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets).getInsets(types)
        val rootInsets = ViewCompat.getRootWindowInsets(view)?.getInsets(types)
        // Insets overlap: IME already covers the bottom navigation bar. Never add both.
        val left = maxOf(nativeInsets.left, rootInsets?.left ?: 0)
        val top = maxOf(nativeInsets.top, rootInsets?.top ?: 0)
        val right = maxOf(nativeInsets.right, rootInsets?.right ?: 0)
        val bottom = maxOf(nativeInsets.bottom, rootInsets?.bottom ?: 0)
        return IntSize((metrics.bounds.width() - left - right).coerceAtLeast(1),
            (metrics.bounds.height() - top - bottom).coerceAtLeast(1))
    }
    // Older Android supplies the resized display frame once ADJUST_RESIZE is enabled.
    val frame = Rect().also(view::getWindowVisibleDisplayFrame)
    return IntSize(frame.width().takeIf { it > 0 } ?: view.resources.displayMetrics.widthPixels,
        frame.height().takeIf { it > 0 } ?: view.resources.displayMetrics.heightPixels)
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
