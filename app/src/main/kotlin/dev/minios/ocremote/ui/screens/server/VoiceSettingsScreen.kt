package dev.minios.ocremote.ui.screens.server

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw

import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.readableContentWidth
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/** Global settings are a regular destination, not another attachment to the call UI. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceSettingsScreen(
    onNavigateBack: () -> Unit,
    showTopBar: Boolean,
    viewModel: VoiceViewModel = hiltViewModel(),
) {
    val active = viewModel.settingsActiveCall?.collectAsState()?.value
    val idle = viewModel.settingsIdlePresentation?.collectAsState()?.value
    val owner = viewModel.settingsOwner(active, idle)
    val state by owner.controller.state.collectAsState()
    val setup by owner.setup.collectAsState()
    val showBackendAnswers by viewModel.showVoiceBackendAnswers.collectAsState(initial = false)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val independentOwner = owner === viewModel.setupOwner && active == null && idle == null
    var hydrated by remember(owner, independentOwner) { mutableStateOf(!independentOwner) }
    LaunchedEffect(owner, lifecycle, independentOwner) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (independentOwner) owner.reloadIdleSettings()
            hydrated = true
            owner.startSettings()
            owner.openSettings()
            try {
                awaitCancellation()
            } finally {
                if (independentOwner) hydrated = false
                owner.closeSettings()
                owner.stopSettings()
            }
        }
    }
    val configurationLocked = !hydrated || active != null || owner.controller.hasPendingPermissionRequest()
    val scope = rememberCoroutineScope()
    var leaving by remember { mutableStateOf(false) }
    val back: () -> Unit = {
        if (!leaving) {
            leaving = true
            scope.launch {
                if (configurationLocked || setup.preferenceError || owner.finishSettings()) onNavigateBack()
                else leaving = false
            }
        }
    }
    BackHandler(onBack = back)
    val refresh: @Composable () -> Unit = {
        IconButton(
            onClick = owner.controller::refresh,
            enabled = !configurationLocked && setup.preferencesLoaded && !setup.targetLoading && state.phase == VoicePhase.IDLE,
            modifier = Modifier.testTag("voiceSetupRefresh"),
        ) { Icon(Lucide.RefreshCw, stringResource(R.string.voice_refresh)) }
    }
    Scaffold(
        modifier = Modifier.testTag("voiceSettingsPage"),
        topBar = {
            if (showTopBar) TopAppBar(
                title = { Text(stringResource(R.string.voice_setup_title)) },
                navigationIcon = {
                    IconButton(onClick = back) { Icon(backIcon(), stringResource(R.string.back)) }
                },
                actions = { refresh() },
            )
            else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { refresh() }
        },
    ) { padding ->
        VoiceSetupForm(
            owner, state, setup, showBackendAnswers, viewModel::setShowVoiceBackendAnswers,
            onClose = onNavigateBack,
            onDone = null,
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                .readableContentWidth(),
            showHeader = false,
            fillHeight = true,
            lockConfiguration = configurationLocked,
        )
    }
}
