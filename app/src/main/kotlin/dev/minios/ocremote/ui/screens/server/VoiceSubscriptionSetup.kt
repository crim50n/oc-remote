package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ChevronRight
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.PhoneSubscriptionState
import dev.minios.ocremote.data.voice.VoiceReasoningSelection

@Composable
internal fun VoiceSubscriptionSetup(
    selection: VoiceReasoningSelection,
    state: PhoneSubscriptionState,
    enabled: Boolean,
    choose: (VoiceReasoningSelection) -> Unit,
    signIn: (String?) -> Unit,
    cancelSignIn: () -> Unit,
    signOut: (String) -> Unit,
    refresh: () -> Unit,
    welcomeDismissed: (String) -> Unit,
) {
    val uri = LocalUriHandler.current
    var accounts by remember { mutableStateOf(false) }
    var pickingModel by remember { mutableStateOf(false) }
    var reconnecting by remember { mutableStateOf(false) }
    var logoutKey by remember { mutableStateOf<String?>(null) }
    val connectedAccounts = state.accounts.filter { it.signedIn }
    val savedRegistrations = state.accounts.filterNot { it.signedIn }
    val account = connectedAccounts.singleOrNull { it.key == selection.subscriptionAccount }
    val signedIn = account?.signedIn == true
    val usable = signedIn && account?.planEnabled == true
    val currentCatalog = state.catalogAccount == selection.subscriptionAccount && usable
    val models = if (currentCatalog) state.models else emptyList()
    val selectedModel = models.singleOrNull { it.slug == selection.subscriptionModel }
    LaunchedEffect(selection.subscriptionAccount, state.catalogAccount, state.loadingModels, enabled, state.busy) {
        pickingModel = false
        logoutKey = null
        if (!enabled || state.busy) { accounts = false; reconnecting = false }
    }
    Text(stringResource(R.string.voice_subscription_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (connectedAccounts.isNotEmpty()) VoiceSettingField(stringResource(R.string.voice_account_label),
        account?.label ?: stringResource(R.string.voice_subscription_choose_account), enabled && !state.busy, { accounts = true })
    if (account != null) Text(stringResource(when {
        !signedIn -> R.string.voice_subscription_signed_out
        !usable -> R.string.voice_subscription_plan_disabled
        else -> R.string.voice_subscription_using_plan
    }), style = MaterialTheme.typography.bodySmall,
        color = if (usable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    // An already usable account must not look as though another sign-in is required.
    if (!usable && !state.busy) Button(onClick = {
        if (account != null) signIn(account.key)
        else if (savedRegistrations.isNotEmpty()) reconnecting = true
        else signIn(null)
    }, enabled = enabled,
        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.voice_subscription_continue)) }
    if (state.busy) Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        dev.minios.ocremote.ui.components.LoadingIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(stringResource(R.string.voice_auth_waiting), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = cancelSignIn) { Text(stringResource(R.string.cancel)) }
    }
    if (usable) {
        VoiceSettingField(stringResource(R.string.voice_text_model), selectedModel?.displayName
            ?: selection.subscriptionModel.ifBlank { stringResource(R.string.voice_reasoning_choose_model) },
            enabled && !state.loadingModels && models.isNotEmpty(), { pickingModel = true })
        if (state.loadingModels) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
        else if (currentCatalog && selection.subscriptionModel.isNotBlank() && selectedModel == null)
            Text(stringResource(R.string.voice_reasoning_model_unavailable), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        VoiceSettingsAction(stringResource(R.string.voice_reasoning_refresh), refresh,
            enabled = enabled && !state.loadingModels && !state.busy)
    }
    state.error?.let { error ->
        val message = when (error) {
            "STORAGE" -> R.string.voice_subscription_storage_error
            "PLAN_DISABLED" -> R.string.voice_subscription_plan_disabled
            "CATALOG" -> R.string.voice_subscription_catalog_error
            "AUTHORIZATION", "IDENTITY" -> R.string.voice_subscription_auth_error
            "subscription_sharing_usage_limit_exceeded" -> R.string.voice_subscription_usage_limit
            else -> R.string.voice_subscription_request_error
        }
        if (error != "PLAN_DISABLED" || account == null || account.planEnabled)
            Text(stringResource(message), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    if (state.remoteRevocationUnconfirmed || account?.revocationUnconfirmed == true)
        Text(stringResource(R.string.voice_subscription_revocation_unconfirmed), color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    if (state.accounts.isNotEmpty()) Column(Modifier.fillMaxWidth()) {
        VoiceSettingsAction(stringResource(R.string.voice_subscription_manage_usage),
            { uri.openUri("https://chatgpt.com/settings/usage") })
        if (account?.let { it.signedIn || it.canSignOut } == true)
            VoiceSettingsAction(stringResource(R.string.voice_subscription_sign_out),
                { logoutKey = account.key }, enabled = enabled && !state.busy)
    }
    state.welcomeAccount?.let { key ->
        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.voice_subscription_welcome), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.voice_subscription_welcome_hint), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { welcomeDismissed(key) }) { Text(stringResource(R.string.voice_subscription_got_it)) }
            }
        }
    }
    if (accounts && enabled && !state.busy) VoiceChoiceDialog(
        title = stringResource(R.string.voice_subscription_choose_account),
        onDismissRequest = { accounts = false },
        selectedIndex = connectedAccounts.indexOfFirst { it.key == selection.subscriptionAccount },
    ) {
        items(connectedAccounts, key = { it.key }) { saved ->
            VoiceChoiceRow(saved.label, selected = saved.key == selection.subscriptionAccount, enabled = enabled) {
                choose(selection.copy(subscriptionAccount = saved.key))
                accounts = false
            }
        }
        item(key = "add-account") {
            VoiceActionRow(stringResource(R.string.voice_subscription_add_account)) {
                accounts = false
                if (savedRegistrations.isNotEmpty()) reconnecting = true else signIn(null)
            }
        }
    }
    // Signed-out registrations are not selectable assistant accounts. Reuse their client ID
    // only after the user explicitly starts a new validated sign-in.
    if (reconnecting && enabled && !state.busy) VoiceChoiceDialog(
        title = stringResource(R.string.voice_subscription_continue),
        onDismissRequest = { reconnecting = false }, closeText = stringResource(R.string.cancel),
    ) {
        item(key = "hint") {
            Text(stringResource(R.string.voice_subscription_previous_accounts),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(savedRegistrations, key = { it.key }) { saved ->
            VoiceActionRow(saved.label, subtitle = stringResource(R.string.voice_subscription_signed_out),
                icon = Lucide.ChevronRight) { reconnecting = false; signIn(saved.key) }
        }
        item(key = "add-account") {
            VoiceActionRow(stringResource(R.string.voice_subscription_add_account)) {
                reconnecting = false
                signIn(null)
            }
        }
    }
    if (pickingModel && enabled && currentCatalog && !state.loadingModels) VoiceChoiceDialog(
        title = stringResource(R.string.voice_reasoning_choose_model), onDismissRequest = { pickingModel = false },
        selectedIndex = models.indexOfFirst { it.slug == selection.subscriptionModel },
    ) {
        items(models, key = { it.slug }) { model ->
            VoiceChoiceRow(model.displayName, selected = model.slug == selection.subscriptionModel, enabled = enabled) {
                choose(selection.copy(subscriptionModels = selection.subscriptionModels + (selection.subscriptionAccount to model.slug)))
                pickingModel = false
            }
        }
    }
    val confirmed = logoutKey?.takeIf { it == account?.key && enabled && !state.busy }
    if (confirmed != null) VoiceSettingsFormDialog(
        title = stringResource(R.string.voice_subscription_sign_out), onDismissRequest = { logoutKey = null },
        confirmText = stringResource(R.string.voice_subscription_sign_out), destructive = true,
        onConfirm = { logoutKey = null; signOut(confirmed) },
    ) { Text(stringResource(R.string.voice_subscription_sign_out_confirm), style = MaterialTheme.typography.bodyMedium) }
}
