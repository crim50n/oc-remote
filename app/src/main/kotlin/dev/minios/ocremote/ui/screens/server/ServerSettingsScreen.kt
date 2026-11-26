package dev.minios.ocremote.ui.screens.server

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.forwardChevronIcon

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.navigation.serverViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerSettingsScreen(
    onNavigateBack: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenMcp: () -> Unit,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    extensionsViewModel: ServerExtensionsViewModel = serverViewModel(ServerExtensionsViewModel.Factory::create),
    environmentViewModel: ServerEnvironmentViewModel = serverViewModel(ServerEnvironmentViewModel.Factory::create),
    capabilitiesViewModel: ServerSettingsCapabilitiesViewModel =
        serverViewModel(ServerSettingsCapabilitiesViewModel.Factory::create),
) {
    val capabilities by capabilitiesViewModel.capabilities.collectAsState()
    val additionalApiFeatures by capabilitiesViewModel.additionalApiFeatures.collectAsState()
    // Resolve navigation independently. Irrelevant feature VMs must not be initialized.
    val permissionsViewModel = if (capabilities.v2) serverViewModel(SavedPermissionsViewModel.Factory::create) else null
    val diagnosticsViewModel = if (capabilities.v1) serverViewModel(LegacyDiagnosticsViewModel.Factory::create) else null
    val generationViewModel = if (capabilities.v2) serverViewModel(GenerationViewModel.Factory::create) else null
    val webSearchViewModel = if (capabilities.v2) serverViewModel(WebSearchViewModel.Factory::create) else null
    val savedPermissions = permissionsViewModel?.state?.collectAsState()?.value
    val extensions by extensionsViewModel.controller.state.collectAsState()
    val environment by environmentViewModel.state.collectAsState()
    val diagnostics = diagnosticsViewModel?.controller?.state?.collectAsState()?.value
    val generation = generationViewModel?.controller?.state?.collectAsState()?.value
    val webSearch = webSearchViewModel?.state?.collectAsState()?.value
    val webSearchConnected = webSearchViewModel?.connected?.collectAsState()?.value == true
    if (webSearch?.visible == true) WebSearchDialog(webSearch, webSearchViewModel.controller, webSearchConnected)
    if (generation?.visible == true) GenerationDialog(generation, generationViewModel.controller, isServerConnected)
    if (diagnostics?.visible == true) LegacyDiagnosticsDialog(diagnostics, diagnosticsViewModel.controller, isServerConnected)
    if (environment.visible) ServerEnvironmentDialog(environment, isServerConnected, environmentViewModel)
    if (extensions.visible) ServerExtensionsDialog(extensions, extensionsViewModel.controller, isServerConnected,
        observeConnection = false)
    if (savedPermissions?.visible == true) SavedPermissionsDialog(savedPermissions, isServerConnected, isServerConnecting,
        onConnectServer, permissionsViewModel::close, permissionsViewModel::setProject, permissionsViewModel::refresh,
        permissionsViewModel::edit, permissionsViewModel::save, permissionsViewModel::remove,
        permissionsViewModel::setDraftAction, permissionsViewModel::setDraftResource)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = { ServerSettingsTopBar(stringResource(R.string.server_settings_title), onNavigateBack) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (!isServerConnected) {
                ServerConnectionBanner(connecting = isServerConnecting, onConnect = onConnectServer)
            }
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (additionalApiFeatures && generationViewModel != null) {
                    ServerSettingsNavigationRow(Lucide.Sparkles, R.string.generation_title, R.string.generation_description) {
                        generationViewModel.controller.open()
                    }
                }
                if (additionalApiFeatures && webSearchViewModel != null) {
                    ServerSettingsNavigationRow(Lucide.Globe, R.string.websearch_title, R.string.websearch_description) {
                        webSearchViewModel.controller.open()
                    }
                }
                ServerSettingsNavigationRow(
                    Lucide.Plug, R.string.server_settings_providers, R.string.server_settings_providers_desc, onOpenProviders,
                )
                ServerSettingsNavigationRow(
                    Lucide.SlidersHorizontal, R.string.server_settings_models, R.string.server_settings_models_desc, onOpenModels,
                )
                ServerSettingsNavigationRow(
                    Lucide.ServerCog, R.string.server_settings_mcp, R.string.server_settings_mcp_desc, onOpenMcp,
                )
                if (capabilities.v2 || (capabilities.v1 && additionalApiFeatures)) {
                    ServerSettingsNavigationRow(
                        Lucide.Terminal,
                        R.string.server_environment_title,
                        when {
                            capabilities.v2 -> R.string.server_environment_shell_description
                            capabilities.v1 -> R.string.server_environment_console_description
                            else -> R.string.server_environment_description
                        },
                        environmentViewModel::open,
                    )
                }
                ServerSettingsNavigationRow(
                    Lucide.Puzzle,
                    if (capabilities.v2) R.string.extensions_title else R.string.skills_title,
                    if (capabilities.v2) R.string.extensions_description else R.string.skills_description,
                ) { extensionsViewModel.controller.open() }
                if (additionalApiFeatures && permissionsViewModel != null) {
                    ServerSettingsNavigationRow(
                        Lucide.ShieldCheck, R.string.saved_permissions_title, R.string.saved_permissions_description,
                        permissionsViewModel::open,
                    )
                }
                if (additionalApiFeatures && diagnosticsViewModel != null) {
                    ServerSettingsNavigationRow(
                        Lucide.Activity, R.string.legacy_diagnostics_title, R.string.legacy_diagnostics_description,
                    ) {
                        diagnosticsViewModel.controller.open()
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerSettingsNavigationRow(icon: ImageVector, title: Int, description: Int, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
        border = appAmoledBorder(0.65f),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(forwardChevronIcon(), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
