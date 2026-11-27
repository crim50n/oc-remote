package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.navigation.serverViewModel
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.LoadingIndicator
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.components.getProviderIconRes
import dev.minios.ocremote.ui.components.isAmoledTheme

internal fun shouldShowInitialModelLoading(
    isServerConnected: Boolean,
    isLoading: Boolean,
    hasLoadedProviders: Boolean,
    hasModels: Boolean = false,
): Boolean = !hasModels && isServerConnected && (isLoading || !hasLoadedProviders)

@Composable
fun ServerModelFilterScreen(
    onNavigateBack: () -> Unit,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: ServerSettingsViewModel = serverViewModel(ServerSettingsViewModel.Factory::create),
) {
    val state by viewModel.uiState.collectAsState()
    ModelFilterContent(state, isServerConnected, isServerConnecting, onNavigateBack, onConnectServer,
        onRetry = { viewModel.loadProviders() }, onVisibility = viewModel::setModelVisible)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelFilterContent(
    state: ServerSettingsUiState,
    connected: Boolean,
    connecting: Boolean,
    onBack: () -> Unit,
    onConnect: () -> Unit,
    onRetry: () -> Unit,
    onVisibility: (String, String, Boolean) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val query = search.trim()
    val hasModels = state.groups.isNotEmpty()
    val emptyMessage = stringResource(
        if (query.isBlank()) R.string.server_settings_empty else R.string.websearch_results_empty,
    )
    val filtered = remember(state.groups, query) {
        state.groups.mapNotNull { group ->
            if (group.providerName.contains(query, ignoreCase = true) ||
                group.providerId.contains(query, ignoreCase = true)
            ) group
            else group.copy(models = group.models.filter { model ->
                model.modelName.contains(query, ignoreCase = true) ||
                    model.modelId.contains(query, ignoreCase = true) ||
                    "${group.providerId}/${model.modelId}".contains(query, ignoreCase = true)
            }).takeIf { it.models.isNotEmpty() }
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = { ServerSettingsTopBar(stringResource(R.string.server_settings_models), onBack) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!connected) ServerConnectionBanner(connecting = connecting, onConnect = onConnect)
            Column(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
                ServerSettingSearch(search, { search = it }, stringResource(R.string.server_settings_search_placeholder))
                Spacer(Modifier.height(16.dp))
                when {
                    shouldShowInitialModelLoading(connected, state.isLoading, state.hasLoadedProviders, hasModels) ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    !hasModels && state.error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Lucide.TriangleAlert, null, tint = MaterialTheme.colorScheme.error)
                            ServerSettingNote(state.error, color = MaterialTheme.colorScheme.error)
                            AppPrimaryButton(onClick = onRetry, enabled = connected && !state.isLoading) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    }
                    filtered.isEmpty() && state.error == null && !state.isLoading ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            ServerSettingNote(emptyMessage)
                        }
                    else -> Column(Modifier.fillMaxSize()) {
                        if (state.isLoading) LoadingLine(Modifier.fillMaxWidth())
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            contentPadding = PaddingValues(bottom = 16.dp),
                        ) {
                            state.error?.let { error ->
                                item("catalog-error") {
                                    Column {
                                        ServerSettingNote(error, color = MaterialTheme.colorScheme.error)
                                        TextButton(onClick = onRetry, enabled = connected && !state.isLoading) {
                                            Text(stringResource(R.string.retry))
                                        }
                                    }
                                }
                            }
                            if (filtered.isEmpty()) {
                                item("catalog-empty") {
                                    Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                                        ServerSettingNote(emptyMessage)
                                    }
                                }
                            }
                            items(filtered.size, key = { index -> "model-group:${filtered[index].providerId}" }) { index ->
                                val group = filtered[index]
                                ModelGroupCard(group, state.selectedModel, state.selectedSmallModel,
                                    onVisibility = { model, visible -> onVisibility(group.providerId, model.modelId, visible) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelGroupCard(
    group: ModelGroup,
    defaultModel: String?,
    smallModel: String?,
    onVisibility: (ModelToggle, Boolean) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val colors = if (isAmoledTheme()) SwitchDefaults.colors(
        checkedThumbColor = MaterialTheme.colorScheme.primary, checkedTrackColor = Color.Black,
        checkedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
        uncheckedThumbColor = MaterialTheme.colorScheme.outline, uncheckedTrackColor = Color.Black,
        uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
    ) else SwitchDefaults.colors()
    val duplicateNames = remember(group.models) { group.models.groupingBy(ModelToggle::modelName).eachCount() }
    ServerSettingCard {
        ServerSettingRow(group.providerName, heading = true, leading = {
            Image(painterResource(getProviderIconRes(group.providerId)), null, Modifier.size(22.dp),
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary))
        })
        group.models.forEach { model ->
            val ref = "${group.providerId}/${model.modelId}"
            val subtitle = listOfNotNull(
                if (ref == defaultModel) stringResource(R.string.server_settings_defaults) else null,
                if (ref == smallModel) stringResource(R.string.server_settings_small_model) else null,
                model.modelId.takeIf { (duplicateNames[model.modelName] ?: 0) > 1 },
            ).joinToString(" · ")
            ServerSettingDivider()
            ServerSettingRow(
                title = model.modelName,
                modifier = Modifier.toggleable(value = model.visible, role = Role.Switch,
                    onValueChange = { onVisibility(model, it) }),
                subtitle = subtitle,
                subtitleColor = MaterialTheme.colorScheme.primary,
                trailing = {
                    IconButton(onClick = { clipboard.setText(AnnotatedString(model.modelName)) }) {
                        Icon(
                            Lucide.Copy,
                            stringResource(R.string.server_settings_copy_model_name, model.modelName),
                            Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = model.visible, onCheckedChange = null, colors = colors)
                },
            )
        }
    }
}
