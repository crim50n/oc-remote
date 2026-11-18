package dev.minios.ocremote.ui.screens.server

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.forwardChevronIcon

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import androidx.hilt.navigation.compose.hiltViewModel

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
    extensionsViewModel: ServerExtensionsViewModel = androidx.hilt.navigation.compose.hiltViewModel(),
    environmentViewModel: ServerEnvironmentViewModel = androidx.hilt.navigation.compose.hiltViewModel(),
    capabilitiesViewModel: ServerSettingsCapabilitiesViewModel = hiltViewModel(),
    onOpenVoice: () -> Unit = {},
) {
    val isAmoled = isAmoledTheme()
    val capabilities by capabilitiesViewModel.capabilities.collectAsState()
    val additionalApiFeatures by capabilitiesViewModel.additionalApiFeatures.collectAsState()
    // Resolve navigation independently. Irrelevant feature VMs must not be initialized.
    val usageViewModel = if (capabilities.v2) hiltViewModel<UsageLimitsViewModel>() else null
    val permissionsViewModel = if (capabilities.v2) hiltViewModel<SavedPermissionsViewModel>() else null
    val diagnosticsViewModel = if (capabilities.v1) hiltViewModel<LegacyDiagnosticsViewModel>() else null
    val generationViewModel = if (capabilities.v2) hiltViewModel<GenerationViewModel>() else null
    val webSearchViewModel = if (capabilities.v2) hiltViewModel<WebSearchViewModel>() else null
    val usage = usageViewModel?.state?.collectAsState()?.value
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
    if (usage?.visible == true) UsageLimitsDialog(usage, isServerConnected, isServerConnecting, onConnectServer,
        usageViewModel::close, usageViewModel::setDirectory, usageViewModel::refresh)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.server_settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(backIcon(), contentDescription = stringResource(R.string.back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .padding(padding),
        ) {
            if (!isServerConnected) {
                ServerConnectionBanner(connecting = isServerConnecting, onConnect = onConnectServer)
            }
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenVoice)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.Mic, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.voice_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.voice_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (additionalApiFeatures && generationViewModel != null) Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable { generationViewModel.controller.open() }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.Sparkles, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.generation_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.generation_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (additionalApiFeatures && webSearchViewModel != null) Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable { webSearchViewModel.controller.open() }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.Globe, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.websearch_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.websearch_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Card(
                shape = AppCardShape,
                colors = CardDefaults.cardColors(
                    containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer
                ),
                border = appAmoledBorder(0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenProviders)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Lucide.Plug, contentDescription = null)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.server_settings_providers),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = stringResource(R.string.server_settings_providers_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }
                    Icon(
                        forwardChevronIcon(),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Card(
                shape = AppCardShape,
                colors = CardDefaults.cardColors(
                    containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer
                ),
                border = appAmoledBorder(0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenModels)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Lucide.SlidersHorizontal, contentDescription = null)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.server_settings_models),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = stringResource(R.string.server_settings_models_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }
                    Icon(
                        forwardChevronIcon(),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Card(
                shape = AppCardShape,
                colors = CardDefaults.cardColors(
                    containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer
                ),
                border = appAmoledBorder(0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenMcp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Lucide.ServerCog, contentDescription = null)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.server_settings_mcp),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = stringResource(R.string.server_settings_mcp_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }
                    Icon(
                        forwardChevronIcon(),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (capabilities.v2 || (capabilities.v1 && additionalApiFeatures)) Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable(onClick = environmentViewModel::open)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.Terminal, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.server_environment_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(when {
                            capabilities.v2 -> R.string.server_environment_shell_description
                            capabilities.v1 -> R.string.server_environment_console_description
                            else -> R.string.server_environment_description
                        }), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable { extensionsViewModel.controller.open() }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.Puzzle, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(if (capabilities.v2) R.string.extensions_title else R.string.skills_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(if (capabilities.v2) R.string.extensions_description else R.string.skills_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (additionalApiFeatures && permissionsViewModel != null) Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable(onClick = permissionsViewModel::open)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.ShieldCheck, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.saved_permissions_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.saved_permissions_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (additionalApiFeatures && diagnosticsViewModel != null) Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable { diagnosticsViewModel.controller.open() }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.Activity, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.legacy_diagnostics_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.legacy_diagnostics_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (usageViewModel != null) Card(shape = AppCardShape,
                colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
                border = appAmoledBorder(0.65f),
                modifier = Modifier.fillMaxWidth().clickable(onClick = usageViewModel::open)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.ChartNoAxesCombined, null)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.usage_limits_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.usage_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                    }
                    Icon(forwardChevronIcon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            }
        }
    }
}
