package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.IntegrationConnectionStatus
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.getProviderIconRes
import dev.minios.ocremote.ui.theme.baseThemeColors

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
    var showDetails by remember(group.integrationId) { mutableStateOf(false) }
    val fallbackIcon = R.drawable.ic_provider_synthetic
    val logo = sequenceOf(group.integrationId)
        .plus(group.providers.asSequence().map { it.providerId })
        .map(::getProviderIconRes)
        .firstOrNull { it != fallbackIcon } ?: fallbackIcon
    val hasConnections = group.accounts.isNotEmpty() || group.environment.isNotEmpty()
    ProviderSettingsCard(isAmoled) {
        ProviderHeading(
            name = group.name,
            logo = logo,
            subtitle = when {
                group.providers.size > 1 -> stringResource(R.string.provider_accounts_routes)
                group.integration == null && group.accounts.isNotEmpty() ->
                    stringResource(R.string.server_settings_provider_unavailable)
                else -> null
            },
            onDetails = { showDetails = true },
        )
        group.environment.forEach { environment ->
            ProviderDivider()
            val status = environment.status.takeIf { it?.status == "needs_auth" }
            AccountRow(
                label = stringResource(R.string.provider_accounts_environment),
                state = if (status != null) stringResource(R.string.provider_accounts_needs_auth) else null,
                warning = status != null,
            ) {
                status?.url?.let { url ->
                    IconButton(onClick = { onOpenStatus(url) }, enabled = enabled) {
                        Icon(Lucide.LogIn, stringResource(R.string.provider_accounts_sign_in), Modifier.size(20.dp))
                    }
                }
            }
        }
        group.accounts.forEach { account ->
            key(account.id) {
                ProviderDivider()
                val status = group.connectionStatus(account)
                val canRestartSignIn = status != null && status.url == null && group.canAdd
                val activeLabel = stringResource(R.string.provider_accounts_active)
                val signInLabel = stringResource(R.string.provider_accounts_needs_auth)
                AccountRow(
                    label = providerAccountLabel(account),
                    state = when {
                        status != null && account.active -> "$activeLabel · $signInLabel"
                        status != null -> signInLabel
                        account.active -> activeLabel
                        else -> stringResource(R.string.provider_accounts_inactive)
                    },
                    warning = status != null,
                    active = account.active,
                ) {
                    AccountMenu(
                        account = account,
                        enabled = enabled,
                        onSignIn = when {
                            status?.url != null -> { { onOpenStatus(status.url) } }
                            canRestartSignIn -> onAdd
                            else -> null
                        },
                        onActivate = onActivate,
                        onRename = onRename,
                        onRemove = onRemove,
                    )
                }
            }
        }
        if (group.canAdd) {
            if (hasConnections) ProviderDivider()
            AppSecondaryButton(
                onClick = onAdd,
                modifier = Modifier.padding(start = 4.dp),
                enabled = enabled,
            ) {
                Icon(Lucide.Plus, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.provider_accounts_add))
            }
        } else if (!hasConnections) {
            Text(
                stringResource(R.string.integration_methods_unavailable),
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (showDetails) {
        ProviderDetailsDialog(group.name, { showDetails = false }) {
            DiagnosticLine(stringResource(R.string.provider_accounts_integration_id, group.integrationId))
            if (group.providers.isNotEmpty()) {
                Text(stringResource(R.string.provider_accounts_routes), style = MaterialTheme.typography.titleSmall)
                group.providers.forEach { ProviderRouteSummary(it, showName = it.providerName != group.name) }
            }
            if (group.providers.size > 1) {
                DiagnosticLine(stringResource(R.string.provider_accounts_shared))
            }
            if (group.integration == null && group.accounts.isNotEmpty()) {
                DiagnosticLine(stringResource(R.string.provider_accounts_source_unavailable))
            }
            if (group.accounts.isNotEmpty()) {
                DiagnosticLine(stringResource(R.string.provider_accounts_selection_hint))
            }
            group.environment.forEach { environment ->
                Text(stringResource(R.string.provider_accounts_environment), style = MaterialTheme.typography.titleSmall)
                environment.name?.takeIf { it.isNotBlank() }?.let { DiagnosticLine(it) }
                if (environment.status?.status == "needs_auth") {
                    DiagnosticLine(stringResource(R.string.provider_accounts_needs_auth))
                    environment.status.message.takeIf { it.isNotBlank() }?.let { DiagnosticLine(it) }
                }
            }
            group.accounts.forEach { account ->
                val status = group.connectionStatus(account)
                if (account.label.isBlank() || status != null) {
                    Text(account.label.ifBlank { account.id }, style = MaterialTheme.typography.titleSmall)
                    if (status != null) {
                        status.message.takeIf { it.isNotBlank() }?.let { DiagnosticLine(it) }
                        if (status.url == null && group.canAdd) {
                            DiagnosticLine(stringResource(R.string.provider_accounts_reconnect_hint))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun providerAccountLabel(account: ServerCredential): String =
    account.label.ifBlank { stringResource(R.string.provider_accounts_saved_account) }

private fun ProviderAccountGroup.connectionStatus(account: ServerCredential): IntegrationConnectionStatus? =
    integration?.connections?.find { it.type == "credential" && it.id == account.id }?.status
        ?.takeIf { it.status == "needs_auth" }

@Composable
private fun AccountRow(
    label: String,
    state: String?,
    warning: Boolean,
    active: Boolean = false,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            state?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        warning -> MaterialTheme.colorScheme.error
                        active -> baseThemeColors().primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        trailing()
    }
}

@Composable
private fun AccountMenu(
    account: ServerCredential,
    enabled: Boolean,
    onSignIn: (() -> Unit)?,
    onActivate: (ServerCredential) -> Unit,
    onRename: (ServerCredential) -> Unit,
    onRemove: (ServerCredential) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val enabledNow by rememberUpdatedState(enabled)
    val activeNow by rememberUpdatedState(account.active)
    val signInAvailableNow by rememberUpdatedState(onSignIn != null)
    LaunchedEffect(enabled) {
        if (!enabled) expanded = false
    }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled) {
            Icon(
                Lucide.EllipsisVertical,
                stringResource(R.string.provider_accounts_actions, providerAccountLabel(account)),
                Modifier.size(20.dp),
            )
        }
        // AppDropdownMenu runs its callbacks after the exit animation. Recheck the current
        // UI guard there as well, in case the connection or busy state changed meanwhile.
        AppDropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            if (onSignIn != null) AppDropdownMenuItem(
                text = { Text(stringResource(R.string.provider_accounts_sign_in)) },
                leadingIcon = { Icon(Lucide.LogIn, null) },
                onClick = { if (enabledNow && signInAvailableNow) onSignIn() },
                enabled = enabled,
            )
            if (!account.active) AppDropdownMenuItem(
                text = { Text(stringResource(R.string.credentials_activate)) },
                leadingIcon = { Icon(Lucide.Check, null) },
                onClick = { if (enabledNow && !activeNow) onActivate(account) },
                enabled = enabled,
            )
            AppDropdownMenuItem(
                text = { Text(stringResource(R.string.session_rename_button)) },
                leadingIcon = { Icon(Lucide.Pencil, null) },
                onClick = { if (enabledNow) onRename(account) },
                enabled = enabled,
            )
            AppDropdownMenuItem(
                text = { Text(stringResource(R.string.delete)) },
                leadingIcon = { Icon(Lucide.Trash2, null, tint = MaterialTheme.colorScheme.error) },
                onClick = { if (enabledNow) onRemove(account) },
                enabled = enabled,
            )
        }
    }
}

/** Routes are displayed independently of credential selection or status. */
@Composable
internal fun ProviderRouteCard(provider: ProviderToggle, isAmoled: Boolean) {
    var showDetails by remember(provider.providerId) { mutableStateOf(false) }
    ProviderSettingsCard(isAmoled) {
        ProviderHeading(
            name = provider.providerName,
            logo = getProviderIconRes(provider.providerId),
            subtitle = if (provider.source == "env") stringResource(R.string.provider_accounts_environment) else null,
            onDetails = { showDetails = true },
        )
    }
    if (showDetails) {
        ProviderDetailsDialog(provider.providerName, { showDetails = false }) {
            ProviderRouteSummary(provider, showName = false)
        }
    }
}

@Composable
private fun ProviderSettingsCard(isAmoled: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = appAmoledBorder(0.65f),
        content = content,
    )
}

@Composable
private fun ProviderHeading(name: String, logo: Int, subtitle: String?, onDetails: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 16.dp, end = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(logo), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        IconButton(onClick = onDetails) {
            Icon(
                Lucide.Info,
                stringResource(R.string.provider_accounts_details, name),
                Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ProviderDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
}

@Composable
private fun ProviderDetailsDialog(name: String, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AppDialog(onDismissRequest = onClose, modifier = Modifier.fillMaxWidth().heightIn(max = 620.dp)) {
        // Keep Close with the heading; long diagnostics must not push it beyond the window.
        Box(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 12.dp)) {
            ServerSettingDialogHeader(name, onClose)
        }
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp),
        ) {
            SelectionContainer {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
            }
        }
    }
}

@Composable
private fun ProviderRouteSummary(provider: ProviderToggle, showName: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (showName) Text(provider.providerName, style = MaterialTheme.typography.titleSmall)
        DiagnosticLine(stringResource(R.string.provider_accounts_route_id, provider.providerId))
        provider.source?.takeIf { it.isNotBlank() }?.let { source ->
            DiagnosticLine(stringResource(R.string.provider_accounts_route_source, source))
        }
    }
}

@Composable
private fun DiagnosticLine(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
