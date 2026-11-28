package dev.minios.ocremote.ui.screens.server

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.navigation.serverViewModel

@Composable
fun ServerExtensionsScreen(
    isServerConnected: Boolean,
    isServerConnecting: Boolean,
    onConnectServer: () -> Unit,
    onNavigateBack: () -> Unit,
    showTopBar: Boolean = true,
    viewModel: ServerExtensionsViewModel = serverViewModel(ServerExtensionsViewModel.Factory::create),
) {
    val state by viewModel.controller.state.collectAsState()
    val actions = remember(viewModel) { ServerExtensionsActions(viewModel.controller) }
    LaunchedEffect(viewModel) { viewModel.openCatalog() }
    ServerExtensionsPage(
        state = state,
        connected = isServerConnected,
        connecting = isServerConnecting,
        onConnect = onConnectServer,
        onBack = onNavigateBack,
        showTopBar = showTopBar,
        actions = actions,
    )
}

@Composable
internal fun ServerExtensionsPage(
    state: ServerExtensionsUiState,
    connected: Boolean,
    connecting: Boolean,
    onConnect: () -> Unit,
    onBack: () -> Unit,
    showTopBar: Boolean,
    actions: ServerExtensionsActions,
) {
    val selected = state.openSkill
    val backToList = { actions.onSelect(null) }
    BackHandler(enabled = selected != null, onBack = backToList)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            // The tab strip takes care of page navigation, but a detail still needs its own Back.
            if (showTopBar || selected != null) {
                ServerSettingsTopBar(
                    title = selected?.name ?: stringResource(if (state.v2) R.string.extensions_title else R.string.skills_title),
                    onBack = if (selected == null) onBack else backToList,
                    showBack = true,
                ) {
                    ExtensionRefreshButton(state.canRefresh(connected), actions.onRefresh)
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!connected) ServerConnectionBanner(connecting, onConnect)
            ServerExtensionsCatalog(
                state = state,
                connected = connected,
                actions = actions,
                inDialog = false,
                modifier = Modifier.weight(1f).padding(16.dp),
                showInlineRefresh = !showTopBar && selected == null,
            )
        }
    }
}
