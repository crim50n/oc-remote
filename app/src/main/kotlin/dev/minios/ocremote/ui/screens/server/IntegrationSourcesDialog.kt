package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.chat.TerminalKeyboardInput

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun IntegrationSourcesDialog(
    state: IntegrationSourcesUiState,
    controller: IntegrationSourcesController,
    connected: Boolean,
    discoveryOnly: Boolean = false,
) {
    val auth by controller.auth.state.collectAsState()
    val canAdd = connected && !state.busy && state.validUrl && state.availability.allowsActions
    val desktop = LocalSettingsDesktopLayout.current
    val catalogActions: @Composable () -> Unit = {
        if (desktop) TextButton(onClick = controller::refresh, enabled = connected && !state.busy) {
            Text(stringResource(R.string.usage_refresh))
        } else IconButton(onClick = controller::refresh, enabled = connected && !state.busy) {
            Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh))
        }
        if (state.busy) TextButton(onClick = controller::cancel) { Text(stringResource(R.string.cancel)) }
    }
    AppSettingsDialog(
        title = stringResource(if (discoveryOnly) R.string.provider_accounts_advanced_sources else R.string.integration_sources_title),
        onDismissRequest = controller::close,
        actions = {
            if (!desktop) catalogActions()
            AppPrimaryButton(onClick = controller::add, enabled = canAdd) { Text(stringResource(R.string.integration_source_add)) }
        },
        modalClose = controller::close,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.integration_sources_persistence), style = MaterialTheme.typography.bodySmall)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected))
            if (state.busy) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            TerminalKeyboardInput {
                OutlinedTextField(state.directory, controller::setDirectory, Modifier.fillMaxWidth(), singleLine = true,
                    enabled = !state.busy, label = { Text(stringResource(R.string.usage_directory)) })
                dev.minios.ocremote.ui.components.HardwareSubmitTextField(state.url, controller::setUrl, Modifier.fillMaxWidth(),
                    submitEnabled = canAdd, onSubmit = controller::add,
                    enabled = !state.busy, label = { Text(stringResource(R.string.integration_source_url)) },
                    supportingText = { Text(stringResource(R.string.integration_source_url_hint)) },
                    isError = state.url.isNotBlank() && !state.validUrl)
            }
            if (desktop) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { catalogActions() }
            if (state.added) Text(stringResource(R.string.integration_source_added))
            if (state.added && discoveryOnly) Text(stringResource(R.string.provider_accounts_source_added_hint),
                style = MaterialTheme.typography.bodySmall)
            if (state.error) {
                ApiFeatureMessage(state.availability)
                Text(stringResource(R.string.integration_sources_error), color = MaterialTheme.colorScheme.error)
            }
            if (!discoveryOnly && state.loaded && state.integrations.isEmpty()) Text(stringResource(R.string.integration_sources_empty))
            if (!discoveryOnly) state.integrations.forEach { integration ->
                ServerSettingCard(inDialog = true) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(integration.name, style = MaterialTheme.typography.titleSmall)
                        Text(integration.id, style = MaterialTheme.typography.bodySmall)
                        integration.methods.forEach { Text(it.label, style = MaterialTheme.typography.bodySmall) }
                        if (integration.methods.none { it.type in setOf("key", "oauth", "external", "command") }) {
                            Text(stringResource(R.string.integration_methods_unavailable))
                        }
                        TextButton(onClick = { controller.connect(integration) }, enabled = connected && !state.busy &&
                            state.availability.allowsActions && integration.methods.any {
                                it.type in setOf("key", "oauth", "external", "command")
                            }) { Text(stringResource(R.string.integration_authenticate)) }
                    }
                }
            }
        }
    }
    if (auth.visible) McpOAuthDialog(auth, controller.auth, connected)
}
