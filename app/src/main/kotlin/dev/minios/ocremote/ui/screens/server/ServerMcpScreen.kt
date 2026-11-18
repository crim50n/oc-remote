package dev.minios.ocremote.ui.screens.server

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import dev.minios.ocremote.ui.components.AppPrimaryButton as Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import dev.minios.ocremote.ui.components.AppSecondaryButton as OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.ServerConnectionBanner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerMcpScreen(
    onNavigateBack: () -> Unit,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: ServerMcpViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val additionalApiFeatures by viewModel.additionalApiFeatures.collectAsState()
    val clientBridge by viewModel.clientBridge.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val isAmoled = isAmoledTheme()
    val oauth by viewModel.oauth.state.collectAsState()
    if (oauth.visible) McpOAuthDialog(oauth, viewModel.oauth, isServerConnected)
    var removing by remember { mutableStateOf<McpServerItem?>(null) }
    if (state.runtimeVisible) McpRuntimeDialog(state, isServerConnected,
        onDismiss = { viewModel.showRuntimeEditor(false) }, onApply = viewModel::applyRuntime)
    if (state.resourcesVisible) McpResourcesDialog(state, isServerConnected, viewModel::closeResources, viewModel::loadResources)
    removing?.let { server ->
        dev.minios.ocremote.ui.components.AppDialog(onDismissRequest = { removing = null; viewModel.cancelRuntimeRemoval() }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.mcp_runtime_remove_confirm, server.name))
                dev.minios.ocremote.ui.components.AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.mcp_runtime_remove),
                    onDismiss = { removing = null; viewModel.cancelRuntimeRemoval() }, onConfirm = { viewModel.removeRuntime(server.name); removing = null },
                    confirmEnabled = isServerConnected && state.loadingName == null, destructiveConfirm = true)
            }
        }
    }

    DisposableEffect(lifecycleOwner, isServerConnected) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && isServerConnected) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.server_mcp_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(backIcon(), contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (additionalApiFeatures && viewModel.canOpenRuntime) IconButton(onClick = { viewModel.showRuntimeEditor(true) }, enabled = isServerConnected && state.loadingName == null) {
                        Icon(Lucide.Plus, stringResource(R.string.mcp_runtime_add))
                    }
                    if (additionalApiFeatures && state.v2) IconButton(onClick = viewModel::loadResources, enabled = isServerConnected && state.loadingName == null) {
                        Icon(Lucide.Library, stringResource(R.string.mcp_resources_title))
                    }
                    IconButton(onClick = viewModel::refresh, enabled = isServerConnected && !state.isLoading && state.loadingName == null) {
                        Icon(Lucide.RefreshCw, contentDescription = stringResource(R.string.server_mcp_refresh))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
        OutlinedTextField(state.directory, viewModel::setDirectory, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            enabled = isServerConnected && state.loadingName == null, singleLine = true,
            label = { Text(stringResource(R.string.usage_directory)) })
        if (!isServerConnected) {
            ServerConnectionBanner(connecting = isServerConnecting, onConnect = onConnectServer)
        }
        when {
            state.isLoading && state.servers.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    dev.minios.ocremote.ui.components.LoadingIndicator()
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .weight(1f),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (state.v2 && (additionalApiFeatures || clientBridge.enabled)) item("client-mcp") {
                        Card(shape = AppCardShape, border = appAmoledBorder(),
                            colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.client_mcp_title), style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(R.string.client_mcp_description), style = MaterialTheme.typography.bodySmall)
                                if (clientBridge.name.isNotBlank()) Text(clientBridge.name, style = MaterialTheme.typography.labelSmall)
                                if (clientBridge.enabled) Text(clientBridge.directory ?: stringResource(R.string.client_mcp_default_directory), style = MaterialTheme.typography.bodySmall)
                                if (clientBridge.error) Text(stringResource(R.string.client_mcp_error), color = MaterialTheme.colorScheme.error)
                                else if (clientBridge.enabled) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (!clientBridge.connected) dev.minios.ocremote.ui.components.ConnectionIndicator(Modifier.size(18.dp))
                                    Text(stringResource(if (clientBridge.connected) R.string.server_mcp_status_connected else R.string.home_connecting))
                                }
                                Row {
                                    TextButton(onClick = { if (clientBridge.enabled) viewModel.disableClientBridge() else viewModel.enableClientBridge() },
                                        enabled = clientBridge.enabled || isServerConnected) {
                                        Text(stringResource(if (clientBridge.enabled) R.string.server_mcp_disconnect else R.string.server_mcp_connect))
                                    }
                                    if (clientBridge.enabled) TextButton(onClick = viewModel::enableClientBridge, enabled = isServerConnected) {
                                        Text(stringResource(R.string.client_mcp_reconnect))
                                    }
                                }
                            }
                        }
                    }
                    state.error?.let { error ->
                        item("error") {
                            Surface(
                                color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.errorContainer,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                                shape = AppCardShape,
                            ) {
                                Text(
                                    text = error,
                                    modifier = Modifier.padding(14.dp),
                                    color = if (isAmoled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                    if (state.servers.isEmpty() && state.error == null) {
                        item("empty") {
                            Column(
                                modifier = Modifier.fillParentMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(stringResource(R.string.server_mcp_empty), style = MaterialTheme.typography.titleMedium)
                                Text(
                                    text = stringResource(R.string.server_mcp_empty_desc),
                                    modifier = Modifier.padding(top = 8.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    items(state.servers, key = McpServerItem::name) { server ->
                        McpServerCard(
                            server = server,
                            loading = state.loadingName == server.name,
                            isAmoled = isAmoled,
                            onConnect = { viewModel.connect(server.name) },
                            onDisconnect = { viewModel.disconnect(server.name) },
                            onAuthenticate = { viewModel.authenticate(server.name) },
                             enabled = isServerConnected && state.loadingName == null && !state.isLoading,
                             canAuthenticate = state.canAuthenticate || server.integrationId != null,
                              onRemove = if (additionalApiFeatures && state.v2 && !(clientBridge.enabled && clientBridge.name == server.name)) {
                                  { if (viewModel.prepareRuntimeRemoval(server.name)) removing = server }
                              } else null,
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun McpServerCard(
    server: McpServerItem,
    loading: Boolean,
    isAmoled: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onAuthenticate: () -> Unit,
    enabled: Boolean,
    canAuthenticate: Boolean,
    onRemove: (() -> Unit)?,
) {
    Card(
        shape = AppCardShape,
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer,
        ),
        border = appAmoledBorder(0.65f),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(server.title?.takeIf(String::isNotBlank) ?: server.name, style = MaterialTheme.typography.titleMedium)
                    if (!server.title.isNullOrBlank() && server.title != server.name) Text(server.name, style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = mcpStatusText(server.status),
                        style = MaterialTheme.typography.labelMedium,
                        color = mcpStatusColor(server.status),
                    )
                }
                if (loading || server.status == "pending") dev.minios.ocremote.ui.components.ConnectionIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
            server.error?.takeIf(String::isNotBlank)?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!loading) {
                when (server.status) {
                    "pending" -> Text(stringResource(R.string.home_connecting), style = MaterialTheme.typography.bodySmall)
                    "connected" -> OutlinedButton(onClick = onDisconnect, enabled = enabled) {
                        Text(stringResource(R.string.server_mcp_disconnect))
                    }
                    "needs_auth", "needs_client_registration" -> Button(onClick = onAuthenticate, enabled = enabled && canAuthenticate) {
                        Text(stringResource(R.string.server_mcp_authenticate))
                    }
                    else -> Button(onClick = onConnect, enabled = enabled) {
                        Text(stringResource(R.string.server_mcp_connect))
                    }
                }
            } else {
                Spacer(Modifier.size(1.dp))
            }
            if (server.status in setOf("needs_auth", "needs_client_registration") && !canAuthenticate) {
                Text(stringResource(R.string.mcp_auth_web_required), style = MaterialTheme.typography.bodySmall)
            }
            if (onRemove != null) TextButton(onClick = onRemove, enabled = enabled && !loading) {
                Text(stringResource(R.string.mcp_runtime_remove), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun mcpStatusText(status: String): String = stringResource(
    when (status) {
        "connected" -> R.string.server_mcp_status_connected
        "pending" -> R.string.home_connecting
        "disabled" -> R.string.server_mcp_status_disabled
        "failed" -> R.string.server_mcp_status_failed
        "needs_auth" -> R.string.server_mcp_status_needs_auth
        "needs_client_registration" -> R.string.server_mcp_status_needs_registration
        else -> R.string.server_mcp_status_unknown
    }
)

@Composable
private fun mcpStatusColor(status: String): Color = when (status) {
    "connected" -> MaterialTheme.colorScheme.primary
    "failed", "needs_client_registration" -> MaterialTheme.colorScheme.error
    "needs_auth", "pending" -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
