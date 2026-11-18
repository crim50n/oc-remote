package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.IntegrationConnectionStatus
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.appAmoledBorder

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProviderAccountCard(
    group: ProviderAccountGroup,
    enabled: Boolean,
    isAmoled: Boolean,
    onAdd: () -> Unit,
    onActivate: (ServerCredential) -> Unit,
    onRename: (ServerCredential) -> Unit,
    onRemove: (ServerCredential) -> Unit,
    onOpenStatus: (String) -> Unit,
) {
    Card(
        shape = AppCardShape,
        colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
        border = appAmoledBorder(0.65f),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(group.name, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.provider_accounts_integration_id, group.integrationId),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (group.providers.isNotEmpty()) {
                Text(stringResource(R.string.provider_accounts_routes), style = MaterialTheme.typography.labelLarge)
                group.providers.forEach { ProviderRouteSummary(it) }
            }
            if (group.providers.size > 1) {
                Text(stringResource(R.string.provider_accounts_shared), style = MaterialTheme.typography.bodySmall)
            }
            if (group.integration == null && group.accounts.isNotEmpty()) {
                Text(stringResource(R.string.provider_accounts_source_unavailable), style = MaterialTheme.typography.bodySmall)
            }
            group.environment.forEach { environment ->
                HorizontalDivider()
                Text(stringResource(R.string.server_settings_provider_source_env), style = MaterialTheme.typography.labelMedium)
                environment.name?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text(stringResource(R.string.server_settings_provider_env_connected), style = MaterialTheme.typography.bodySmall)
                AccountStatus(environment.status, enabled, onOpenStatus)
            }
            if (group.accounts.isNotEmpty()) {
                Text(stringResource(R.string.provider_accounts_saved), style = MaterialTheme.typography.labelLarge)
                Text(stringResource(R.string.provider_accounts_selection_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            group.accounts.forEach { account ->
                HorizontalDivider()
                Text(account.label.ifBlank { account.id }, style = MaterialTheme.typography.titleSmall)
                Text(account.value.type, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    stringResource(if (account.active) R.string.provider_accounts_active else R.string.provider_accounts_inactive),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (account.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val status = group.integration?.connections?.find { it.type == "credential" && it.id == account.id }?.status
                AccountStatus(status, enabled, onOpenStatus)
                if (status?.status == "needs_auth" && status.url == null && group.canAdd) {
                    Text(stringResource(R.string.provider_accounts_reconnect_hint), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onAdd, enabled = enabled) { Text(stringResource(R.string.provider_accounts_sign_in)) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onActivate(account) }, enabled = enabled && !account.active) {
                        Text(stringResource(R.string.credentials_activate))
                    }
                    TextButton(onClick = { onRename(account) }, enabled = enabled) {
                        Text(stringResource(R.string.session_rename_button))
                    }
                    TextButton(onClick = { onRemove(account) }, enabled = enabled) {
                        Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (group.canAdd) {
                TextButton(onClick = onAdd, enabled = enabled) { Text(stringResource(R.string.provider_accounts_add)) }
            } else if (group.accounts.isEmpty() && group.environment.isEmpty()) {
                Text(stringResource(R.string.integration_methods_unavailable), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Route identity is not a credential ID or canonical/display-provider name.
 * Never hide or disable a route because a saved credential is inactive.
 */
@Composable
internal fun ProviderRouteCard(provider: ProviderToggle, isAmoled: Boolean) {
    Card(
        shape = AppCardShape,
        colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
        border = appAmoledBorder(0.65f),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ProviderRouteSummary(provider)
        }
    }
}

@Composable
private fun ProviderRouteSummary(provider: ProviderToggle) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(provider.providerName, style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.provider_accounts_route_id, provider.providerId),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        provider.source?.takeIf { it.isNotBlank() }?.let { source ->
            Text(stringResource(R.string.provider_accounts_route_source, source),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AccountStatus(status: IntegrationConnectionStatus?, enabled: Boolean, onOpen: (String) -> Unit) {
    if (status?.status != "needs_auth") return
    Text(stringResource(R.string.provider_accounts_needs_auth), color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.labelMedium)
    if (status.message.isNotBlank()) Text(status.message, style = MaterialTheme.typography.bodySmall)
    status.url?.let { url ->
        TextButton(onClick = { onOpen(url) }, enabled = enabled) { Text(stringResource(R.string.provider_accounts_sign_in)) }
    }
}
