package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.navigation.serverViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.ClientMcpState
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.ConnectionIndicator
import dev.minios.ocremote.ui.components.LoadingIndicator
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.LocalSettingsTabNavigation
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.navigation.NavigationUnavailable

@Composable
fun ServerMcpScreen(
    onNavigateBack: () -> Unit,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    sessionScope: ChatMcpScope? = null,
    viewModel: ServerMcpViewModel = serverViewModel { factory: ServerMcpViewModel.Factory, server ->
        factory.create(server, sessionScope)
    },
) {
    val scopeInvalidated by viewModel.scopeInvalidated.collectAsState()
    if (scopeInvalidated) {
        NavigationUnavailable(R.string.workspace_context_unavailable, onNavigateBack)
        return
    }
    val state by viewModel.uiState.collectAsState()
    val additionalApiFeatures by viewModel.additionalApiFeatures.collectAsState()
    val clientBridge by viewModel.clientBridge.collectAsState()
    val oauth by viewModel.oauth.state.collectAsState()
    if (oauth.visible) McpOAuthDialog(oauth, viewModel.oauth, isServerConnected)
    if (state.runtimeVisible) McpRuntimeDialog(state, isServerConnected,
        onDismiss = { viewModel.showRuntimeEditor(false) }, onApply = viewModel::applyRuntime)
    if (state.resourcesVisible) McpResourcesDialog(state, isServerConnected, viewModel::closeResources, viewModel::loadResources)

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, isServerConnected) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && isServerConnected) viewModel.refresh()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    McpSettingsContent(
        state = state, clientBridge = clientBridge, additionalApiFeatures = additionalApiFeatures,
        connected = isServerConnected, connecting = isServerConnecting, onBack = onNavigateBack,
        onReconnect = onConnectServer, onRefresh = viewModel::refresh,
        onDirectory = if (sessionScope == null) viewModel::setDirectory else null,
        onAdd = if (additionalApiFeatures && viewModel.canOpenRuntime) ({ viewModel.showRuntimeEditor(true) }) else null,
        onResources = viewModel::loadResources, onConnect = viewModel::connect, onDisconnect = viewModel::disconnect,
        onAuthenticate = viewModel::authenticate, onPrepareRemoval = viewModel::prepareRuntimeRemoval,
        onCancelRemoval = viewModel::cancelRuntimeRemoval, onRemove = viewModel::removeRuntime,
        onEnableBridge = viewModel::enableClientBridge, onDisableBridge = viewModel::disableClientBridge,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun McpSettingsContent(
    state: ServerMcpUiState,
    clientBridge: ClientMcpState,
    additionalApiFeatures: Boolean,
    connected: Boolean,
    connecting: Boolean,
    onBack: () -> Unit,
    onReconnect: () -> Unit,
    onRefresh: () -> Unit,
    onDirectory: ((String) -> Unit)?,
    onAdd: (() -> Unit)?,
    onResources: () -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: (String) -> Unit,
    onAuthenticate: (String) -> Unit,
    onPrepareRemoval: (String) -> Boolean,
    onCancelRemoval: () -> Unit,
    onRemove: (String) -> Unit,
    onEnableBridge: () -> Unit,
    onDisableBridge: () -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var overflow by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<McpServerItem?>(null) }
    val idle = connected && state.loadingName == null
    val mutable = idle && !state.isLoading
    LaunchedEffect(idle, additionalApiFeatures, state.v2) {
        if (!idle || !additionalApiFeatures || !state.v2) overflow = false
    }
    val query = search.trim()
    // The Android bridge is owned per server. The chat page must not relocate or stop it.
    val showBridge = onDirectory != null && state.v2 && (additionalApiFeatures || clientBridge.enabled) &&
        (clientBridge.name.contains(query, true) || stringResource(R.string.client_mcp_title).contains(query, true))
    val hiddenBridge = clientBridge.name.takeIf { onDirectory == null && it.isNotBlank() }
    val servers = remember(state.servers, query, hiddenBridge) {
        state.servers.filter {
            it.name != hiddenBridge && (it.name.contains(query, true) || it.title?.contains(query, true) == true)
        }
    }
    val commandName = state.loadingName?.takeIf { connected && it != state.connectingName && !state.runtimeVisible }
    val connectingName = state.connectingName?.takeIf { connected }
    removing?.let { server ->
        val cancel = { removing = null; onCancelRemoval() }
        AppSettingsDialog(
            title = stringResource(R.string.mcp_runtime_remove),
            onDismissRequest = cancel,
            actions = {
                AppSecondaryButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(onClick = { onRemove(server.name); removing = null }, enabled = idle, destructive = true) {
                    Text(stringResource(R.string.mcp_runtime_remove))
                }
            },
        ) {
            Text(stringResource(R.string.mcp_runtime_remove_confirm, server.title?.takeIf(String::isNotBlank) ?: server.name),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            ServerSettingsTopBar(
                stringResource(R.string.server_mcp_title),
                onBack,
                showBack = onDirectory == null || !LocalSettingsTabNavigation.current,
            ) {
                if (onAdd != null) IconButton(onClick = onAdd, enabled = idle) {
                    Icon(Lucide.Plus, stringResource(R.string.mcp_runtime_add))
                }
                IconButton(onClick = onRefresh, enabled = mutable) {
                    Icon(Lucide.RefreshCw, stringResource(R.string.server_mcp_refresh))
                }
                if (additionalApiFeatures && state.v2) Box {
                    IconButton(onClick = { overflow = true }, enabled = idle) {
                        Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options))
                    }
                    AppDropdownMenu(expanded = overflow && idle, onDismissRequest = { overflow = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.mcp_resources_title)) },
                            leadingIcon = { Icon(Lucide.Library, null) },
                            onClick = { overflow = false; onResources() },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!connected) ServerConnectionBanner(connecting, onConnect = onReconnect)
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ServerSettingSearch(search, { search = it })
                ServerSettingDirectory(state.directory, onDirectory, enabled = idle, inDialog = false,
                    onRefresh = onRefresh, refreshEnabled = mutable)
                when {
                    connectingName != null && servers.none { it.name == connectingName } -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            ConnectionIndicator(announceProgress = false)
                            Column {
                                Text(connectingName, style = MaterialTheme.typography.labelMedium)
                                Text(
                                    stringResource(R.string.home_connecting),
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    commandName != null && servers.none { it.name == commandName } -> McpCommandStatus(commandName)
                    connected && state.isLoading && state.servers.isNotEmpty() -> LoadingLine()
                    else -> Unit
                }
            }
            if (connected && state.isLoading && state.servers.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
            } else LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                state.error?.let { error -> item("error") {
                    ServerSettingCard {
                        ServerSettingRow(title = stringResource(R.string.server_mcp_status_failed), icon = Lucide.TriangleAlert,
                            subtitle = error, subtitleColor = MaterialTheme.colorScheme.error, heading = true)
                    }
                } }
                if (showBridge) item("client-mcp") {
                    ClientBridgeCard(clientBridge, connected, onEnableBridge, onDisableBridge)
                }
                items(servers, key = { "mcp:${it.name}" }) { server ->
                    McpServerCard(
                        server,
                        online = connected,
                        connecting = connectingName == server.name,
                        commandRunning = commandName == server.name,
                        enabled = mutable,
                        canAuthenticate = state.canAuthenticate || server.integrationId != null,
                        onConnect = { onConnect(server.name) }, onDisconnect = { onDisconnect(server.name) },
                        onAuthenticate = { onAuthenticate(server.name) },
                        onRemove = if (additionalApiFeatures && state.v2 && !(clientBridge.enabled && clientBridge.name == server.name)) {
                            { if (onPrepareRemoval(server.name)) removing = server }
                        } else null,
                    )
                }
                if (servers.isEmpty() && (state.statusLoaded || state.servers.isNotEmpty()) &&
                    !state.isLoading && state.error == null && state.loadingName == null &&
                    (connected || state.servers.isNotEmpty()) && (query.isEmpty() || !showBridge)) item("empty") {
                    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(if (query.isEmpty()) R.string.server_mcp_empty else R.string.websearch_results_empty),
                            style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                        if (query.isEmpty()) Text(stringResource(R.string.server_mcp_empty_desc),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun ClientBridgeCard(state: ClientMcpState, connected: Boolean, onEnable: () -> Unit, onDisable: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val status = when {
        state.error -> R.string.client_mcp_error
        state.connected -> R.string.server_mcp_status_connected
        state.enabled -> R.string.home_connecting
        else -> R.string.server_mcp_status_disabled
    }
    ServerSettingCard {
        ServerSettingRow(stringResource(R.string.client_mcp_title), icon = Lucide.Smartphone, heading = true,
            subtitle = stringResource(status), subtitleColor = when {
                state.error -> MaterialTheme.colorScheme.error
                state.connected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }, trailing = {
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(Lucide.Info, stringResource(R.string.local_runtime_error_details), Modifier.size(18.dp))
                }
            })
        Row(Modifier.padding(start = 8.dp)) {
            TextButton(onClick = if (state.enabled) onDisable else onEnable, enabled = state.enabled || connected) {
                Text(stringResource(if (state.enabled) R.string.server_mcp_disconnect else R.string.server_mcp_connect))
            }
        }
        if (expanded) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ServerSettingNote(stringResource(R.string.client_mcp_description))
            if (state.name.isNotBlank()) SelectionContainer { ServerSettingNote(state.name) }
            if (state.enabled) {
                ServerSettingNote(state.directory ?: stringResource(R.string.client_mcp_default_directory))
                TextButton(onClick = onEnable, enabled = connected) { Text(stringResource(R.string.client_mcp_reconnect)) }
            }
        }
    }
}

@Composable
internal fun McpCommandStatus(name: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.mcp_command_running, name),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LoadingLine(announceProgress = false)
    }
}

@Composable
private fun McpServerCard(
    server: McpServerItem,
    online: Boolean,
    connecting: Boolean,
    commandRunning: Boolean,
    enabled: Boolean,
    canAuthenticate: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onAuthenticate: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    var overflow by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    val title = server.title?.takeIf(String::isNotBlank) ?: server.name
    val authNeeded = server.status in setOf("needs_auth", "needs_client_registration")
    val pending = online && (connecting || server.status == "pending") && !commandRunning
    val connected = server.status == "connected"
    val hasDetails = title != server.name || server.integrationId != null
    val hasMenu = hasDetails || connected || onRemove != null
    LaunchedEffect(hasMenu, hasDetails, enabled) {
        if (!hasMenu || (!hasDetails && !enabled)) overflow = false
    }
    val status = if (pending) R.string.home_connecting else when (server.status) {
        "connected" -> R.string.server_mcp_status_connected
        "disabled" -> R.string.server_mcp_status_disabled
        "failed" -> R.string.server_mcp_status_failed
        "needs_auth" -> R.string.server_mcp_status_needs_auth
        "needs_client_registration" -> R.string.server_mcp_status_needs_registration
        else -> R.string.server_mcp_status_unknown
    }
    val statusColor = if (pending) MaterialTheme.colorScheme.primary else when (server.status) {
        "connected" -> MaterialTheme.colorScheme.primary
        "failed", "needs_client_registration" -> MaterialTheme.colorScheme.error
        "needs_auth" -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    ServerSettingCard {
        ServerSettingRow(title, icon = Lucide.Plug, heading = true,
            subtitle = if (commandRunning) null else stringResource(status), subtitleColor = statusColor, trailing = {
                if (pending) ConnectionIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, announceProgress = false)
                if (hasMenu) Box {
                    IconButton(onClick = { overflow = true }, enabled = hasDetails || enabled) {
                        Icon(Lucide.EllipsisVertical, stringResource(R.string.provider_accounts_actions, title), Modifier.size(20.dp))
                    }
                    AppDropdownMenu(expanded = overflow && (hasDetails || enabled), onDismissRequest = { overflow = false }) {
                        // Keep enabled commands synchronous with the MCP scope shown in this menu.
                        if (connected) DropdownMenuItem(
                            text = { Text(stringResource(R.string.server_mcp_disconnect)) },
                            leadingIcon = { Icon(Lucide.Unplug, null) },
                            enabled = enabled,
                            onClick = { overflow = false; if (enabled) onDisconnect() },
                        )
                        if (hasDetails) DropdownMenuItem(
                            text = { Text(stringResource(R.string.local_runtime_error_details)) },
                            leadingIcon = { Icon(Lucide.Info, null) },
                            onClick = { overflow = false; details = true },
                        )
                        if (onRemove != null) DropdownMenuItem(
                            text = { Text(stringResource(R.string.mcp_runtime_remove)) },
                            leadingIcon = { Icon(Lucide.Trash2, null, tint = MaterialTheme.colorScheme.error) },
                            enabled = enabled,
                            onClick = { overflow = false; if (enabled) onRemove() },
                        )
                    }
                }
            })
        if (commandRunning) McpCommandStatus(title, Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
        server.error?.takeIf(String::isNotBlank)?.let { error ->
            SelectionContainer {
                ServerSettingNote(error, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp), MaterialTheme.colorScheme.error)
            }
        }
        if (authNeeded && !canAuthenticate) ServerSettingNote(stringResource(R.string.mcp_auth_web_required),
            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp))
        if (!commandRunning && !pending && !connected) {
            TextButton(onClick = if (authNeeded) onAuthenticate else onConnect,
                modifier = Modifier.padding(start = 8.dp, bottom = 2.dp), enabled = enabled && (!authNeeded || canAuthenticate)) {
                Icon(if (authNeeded) Lucide.LogIn else Lucide.Plug, null, Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (authNeeded) R.string.server_mcp_authenticate else R.string.server_mcp_connect))
            }
        }
    }
    if (details) {
        val dismiss = { details = false }
        AppSettingsDialog(
            title = title,
            onDismissRequest = dismiss,
            modalClose = dismiss,
        ) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (title != server.name) ServerSettingNote(server.name)
                    server.integrationId?.let { ServerSettingNote(it) }
                }
            }
        }
    }
}
