package dev.minios.ocremote.ui.screens.server

import com.composables.icons.lucide.*

import dev.minios.ocremote.logging.AppLogger as Log
import android.widget.Toast
import dev.minios.ocremote.BuildConfig
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalUriHandler
import dev.minios.ocremote.ui.navigation.serverViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSearchShape
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.components.getProviderIconRes
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.ServerConnectionBanner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerProvidersScreen(
    onNavigateBack: () -> Unit,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: ServerSettingsViewModel = serverViewModel(ServerSettingsViewModel.Factory::create),
    capabilitiesViewModel: ServerSettingsCapabilitiesViewModel =
        serverViewModel(ServerSettingsCapabilitiesViewModel.Factory::create),
) {
    val capabilities by capabilitiesViewModel.capabilities.collectAsState()
    val additionalApiFeatures by capabilitiesViewModel.additionalApiFeatures.collectAsState()
    val integrationsViewModel = if (capabilities.v2) serverViewModel(IntegrationSourcesViewModel.Factory::create) else null
    val uiState by viewModel.uiState.collectAsState()
    val integrationAuth by viewModel.integrationAuth.state.collectAsState()
    val integrations = integrationsViewModel?.controller?.state?.collectAsState()?.value
    if (integrations?.visible == true) IntegrationSourcesDialog(integrations, integrationsViewModel.controller, isServerConnected,
        discoveryOnly = true)
    if (integrationAuth.visible) McpOAuthDialog(integrationAuth, viewModel.integrationAuth, isServerConnected)
    val isAmoled = isAmoledTheme()
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val popularProviders = listOf("opencode", "anthropic", "github-copilot", "openai", "google", "openrouter", "vercel")
    var query by remember { mutableStateOf("") }
    val connected = uiState.providers.filter { it.connected && (it.providerId != "opencode" || it.hasPaidModels) }
    val connectedIds = connected.map { it.providerId }.toSet()
    val available = uiState.providers
        .filter { !uiState.usesIntegrationCatalog }
        .filter { it.providerId !in connectedIds }
        .sortedWith(
            compareBy<ProviderToggle> { popularProviders.indexOf(it.providerId).takeIf { idx -> idx >= 0 } ?: Int.MAX_VALUE }
                .thenBy { it.providerName.lowercase() }
        )
    val matchingConnected = connected.filter { providerMatches(query, it.providerName, it.providerId) }
    val matchingAvailable = available.filter { providerMatches(query, it.providerName, it.providerId) }
    val accountsEnabled = providerAccountsEnabled(uiState, isServerConnected)
    val renderedAccountScope = uiState.accountScope
    var editingAccount by remember { mutableStateOf<Pair<ServerCredential, ProviderAccountScope>?>(null) }
    var removingAccount by remember { mutableStateOf<Pair<ServerCredential, ProviderAccountScope>?>(null) }
    var accountLabel by remember { mutableStateOf("") }
    var accountBrowserScope by remember { mutableStateOf<ProviderAccountScope?>(null) }
    var connectProvider by remember { mutableStateOf<ProviderToggle?>(null) }
    var apiKeyProvider by remember { mutableStateOf<ProviderToggle?>(null) }
    var apiKey by remember { mutableStateOf("") }
    var oauthCode by remember { mutableStateOf("") }
    var oauthBrowserOpened by remember { mutableStateOf(false) }

    LaunchedEffect(uiState.accountScope) {
        val scope = uiState.accountScope ?: return@LaunchedEffect
        if (editingAccount?.second != scope) { editingAccount = null; accountLabel = "" }
        if (removingAccount?.second != scope) removingAccount = null
    }
    editingAccount?.let { (account, scope) ->
        val canSave = accountsEnabled && scope == uiState.accountScope && accountLabel.isNotBlank()
        val save = { if (canSave) viewModel.renameProviderAccount(account, scope, accountLabel) {
            editingAccount = null; accountLabel = ""
        } }
        AppSettingsDialog(
            title = stringResource(R.string.session_rename_button),
            onDismissRequest = { if (!uiState.isSaving) editingAccount = null },
            actions = {
                AppSecondaryButton(onClick = { editingAccount = null }) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(onClick = save, enabled = canSave) { Text(stringResource(R.string.server_save)) }
            },
        ) {
            dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                value = accountLabel, onValueChange = { accountLabel = it }, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.credentials_label)) }, enabled = !uiState.isSaving,
                submitEnabled = canSave, onSubmit = save,
            )
            if (uiState.error != null) Text(stringResource(R.string.credentials_error), color = MaterialTheme.colorScheme.error)
        }
    }
    removingAccount?.let { (account, scope) ->
        AppSettingsDialog(
            title = stringResource(R.string.provider_accounts_saved_account),
            onDismissRequest = { if (!uiState.isSaving) removingAccount = null },
            actions = {
                AppSecondaryButton(onClick = { removingAccount = null }) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(
                    onClick = { viewModel.removeProviderAccount(account, scope) { removingAccount = null } },
                    enabled = accountsEnabled && scope == uiState.accountScope,
                    destructive = true,
                ) { Text(stringResource(R.string.delete)) }
            },
        ) {
            Text(stringResource(R.string.credentials_remove_confirm, account.label.ifBlank { account.id }))
            if (uiState.error != null) Text(stringResource(R.string.credentials_error), color = MaterialTheme.colorScheme.error)
        }
    }

    // Close method picker only after OAuth flow actually starts.
    LaunchedEffect(uiState.pendingOauth?.providerId, connectProvider?.providerId) {
        val pendingForCurrent = uiState.pendingOauth?.providerId
        if (pendingForCurrent != null && pendingForCurrent == connectProvider?.providerId) {
            connectProvider = null
        }
    }

    LaunchedEffect(uiState.pendingOauth?.providerId) {
        oauthBrowserOpened = false
        if (uiState.pendingOauth == null) oauthCode = ""
    }

    // If headless method is unavailable and we fell back to browser OAuth,
    // open browser automatically to keep the flow one-tap.
    LaunchedEffect(uiState.pendingOauth?.providerId, uiState.pendingOauth?.fallbackFromHeadless, oauthBrowserOpened) {
        val pending = uiState.pendingOauth ?: return@LaunchedEffect
        if (pending.fallbackFromHeadless && !oauthBrowserOpened && pending.authorization.url.isNotBlank()) {
            oauthBrowserOpened = runCatching { uriHandler.openUri(pending.authorization.url) }.isSuccess
            if (!oauthBrowserOpened) Toast.makeText(context, R.string.websearch_open_error, Toast.LENGTH_LONG).show()
        }
    }

    // When the user returns from the browser, always reload providers.
    // Manual-code flows remain open until the callback is acknowledged.
    DisposableEffect(lifecycleOwner, uiState.pendingOauth?.providerId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accountBrowserScope?.let {
                    accountBrowserScope = null
                    viewModel.refreshProviderAccounts(it)
                }
                val pending = uiState.pendingOauth
                if (BuildConfig.DEBUG) Log.d("ProvidersScreen", "ON_RESUME: browserOpened=$oauthBrowserOpened, pending=${pending?.providerId}, isSaving=${uiState.isSaving}")
                if (oauthBrowserOpened && pending != null && !uiState.isSaving) {
                    if (pending.authorization.method == "code") {
                        viewModel.loadProviders()
                    } else {
                        viewModel.completeProviderOauth(null)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    connectProvider?.let { provider ->
        val methods = uiState.authMethods[provider.providerId].orEmpty().ifEmpty {
            listOf(dev.minios.ocremote.data.api.ProviderAuthMethod(type = "api", label = stringResource(R.string.server_settings_auth_method_api)))
        }
        val cancel = {
            connectProvider = null
            viewModel.cancelProviderAuth()
        }
        AppSettingsDialog(
            title = stringResource(R.string.server_settings_connect_provider, provider.providerName),
            onDismissRequest = cancel,
            actions = { AppSecondaryButton(onClick = cancel) { Text(stringResource(R.string.cancel)) } },
        ) {
            methods.forEachIndexed { idx, method ->
                AppPrimaryButton(
                    onClick = {
                        if (method.type == "api") {
                            connectProvider = null
                            apiKeyProvider = provider
                        } else {
                            viewModel.startProviderOauth(provider.providerId, idx)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = isServerConnected && !uiState.isSaving,
                ) {
                    Text(method.label)
                }
            }
            if (uiState.oauthProxyHint) ServerSettingNote(stringResource(R.string.server_settings_oauth_proxy_hint))
            if (!uiState.error.isNullOrBlank()) ServerSettingNote(uiState.error!!, color = MaterialTheme.colorScheme.error)
        }
    }

    apiKeyProvider?.let { provider ->
        val canSubmit = isServerConnected && apiKey.isNotBlank() && !uiState.isSaving
        val submit = {
            if (canSubmit) viewModel.connectProviderApi(provider.providerId, apiKey) {
                if (apiKeyProvider === provider) {
                    apiKeyProvider = null
                    apiKey = ""
                }
            }
        }
        val cancel = {
            apiKeyProvider = null
            apiKey = ""
            viewModel.cancelProviderAuth()
        }
        AppSettingsDialog(
            title = stringResource(R.string.server_settings_api_key_title, provider.providerName),
            onDismissRequest = cancel,
            actions = {
                AppSecondaryButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(onClick = submit, enabled = canSubmit) { Text(stringResource(R.string.connect)) }
            },
        ) {
            dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.server_settings_api_key_placeholder)) },
                submitEnabled = canSubmit,
                onSubmit = submit,
                visualTransformation = PasswordVisualTransformation(),
                enabled = !uiState.isSaving,
                colors = if (isAmoled) {
                    androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Color.Black,
                        unfocusedContainerColor = Color.Black,
                        disabledContainerColor = Color.Black,
                    )
                } else androidx.compose.material3.OutlinedTextFieldDefaults.colors()
            )
            if (!uiState.error.isNullOrBlank()) ServerSettingNote(uiState.error!!, color = MaterialTheme.colorScheme.error)
        }
    }

    uiState.pendingOauth?.let { pending ->
        val deviceCode = remember(pending.authorization.instructions) {
            extractOAuthDeviceCode(pending.authorization.instructions)
        }
        val cancel = {
            oauthCode = ""
            viewModel.cancelProviderOauth()
        }
        AppSettingsDialog(
            title = stringResource(R.string.server_settings_oauth_title, pending.providerName),
            onDismissRequest = cancel,
            actions = {
                AppSecondaryButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
                if (pending.authorization.method == "code") {
                    AppPrimaryButton(
                        onClick = { viewModel.completeProviderOauth(oauthCode) },
                        enabled = isServerConnected && oauthCode.isNotBlank() && !uiState.isSaving,
                    ) { Text(stringResource(R.string.server_settings_oauth_complete)) }
                }
            },
        ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (deviceCode != null) {
                        // Show localized hint + prominent code chip
                        Text(
                            text = stringResource(R.string.server_settings_oauth_device_code_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isAmoled) {
                                MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.3f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            },
                            border = BorderStroke(
                                1.dp,
                                if (isAmoled) MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    clipboard.setText(AnnotatedString(deviceCode))
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.server_settings_oauth_code_copied),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                                .semantics {
                                    role = Role.Button
                                    contentDescription = context.getString(R.string.server_settings_oauth_copy_code)
                                },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = deviceCode,
                                    style = MaterialTheme.typography.headlineSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 2.sp,
                                    ),
                                    modifier = Modifier.weight(1f),
                                    textAlign = TextAlign.Center,
                                )
                                Icon(
                                    Lucide.Copy,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else if (pending.authorization.method != "code" && pending.authorization.url.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.server_settings_oauth_browser_hint),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else if (pending.authorization.instructions.isNotBlank()) {
                        // No structured data extracted — show raw instructions as fallback
                        Text(
                            text = pending.authorization.instructions,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (pending.fallbackFromHeadless) {
                        Text(
                            text = stringResource(R.string.server_settings_oauth_headless_fallback),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                    if (pending.authorization.url.isNotBlank()) {
                        AppPrimaryButton(
                            onClick = {
                                oauthBrowserOpened = runCatching { uriHandler.openUri(pending.authorization.url) }.isSuccess
                                if (!oauthBrowserOpened) Toast.makeText(context, R.string.websearch_open_error, Toast.LENGTH_LONG).show()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.server_settings_oauth_open_browser))
                        }
                        TextButton(onClick = { clipboard.setText(AnnotatedString(pending.authorization.url)) }) {
                            Text(stringResource(R.string.chat_copy))
                        }
                    }
                    if (pending.authorization.method == "code") {
                        dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                            value = oauthCode,
                            onValueChange = { oauthCode = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text(stringResource(R.string.server_settings_oauth_code_placeholder)) },
                            enabled = !uiState.isSaving,
                            submitEnabled = isServerConnected && oauthCode.isNotBlank() && !uiState.isSaving,
                            onSubmit = { viewModel.completeProviderOauth(oauthCode) },
                            colors = if (isAmoled) {
                                androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = Color.Black,
                                    unfocusedContainerColor = Color.Black,
                                    disabledContainerColor = Color.Black,
                                )
                            } else androidx.compose.material3.OutlinedTextFieldDefaults.colors()
                        )
                    }
                    if (!uiState.error.isNullOrBlank()) {
                        Text(
                            text = uiState.error!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (uiState.oauthProxyHint) {
                        Text(
                            text = stringResource(R.string.server_settings_oauth_proxy_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
        }
    }

    ServerProvidersList(
        onNavigateBack = onNavigateBack,
        isServerConnected = isServerConnected,
        isServerConnecting = isServerConnecting,
        onConnectServer = onConnectServer,
        onRefresh = viewModel::refreshProviderSettings,
        refreshEnabled = isServerConnected && !uiState.isLoading && !uiState.isSaving,
        useCompactSearch = uiState.usesIntegrationCatalog,
        query = query,
        onQueryChange = { query = it },
    ) {
            val providerDialogVisible = connectProvider != null || apiKeyProvider != null || uiState.pendingOauth != null
            if (uiState.isLoading) {
                item {
                    dev.minios.ocremote.ui.components.LoadingLine(modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.loading), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!providerDialogVisible && (!uiState.error.isNullOrBlank() || uiState.providerPostAuthError)) {
                item {
                    Text(
                        text = when {
                            uiState.providerPostAuthError -> stringResource(R.string.extensions_error)
                            uiState.usesIntegrationCatalog && !uiState.providerCatalogFresh -> stringResource(R.string.server_settings_load_error)
                            uiState.usesIntegrationCatalog -> stringResource(R.string.extensions_error)
                            else -> uiState.error.orEmpty()
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = viewModel::refreshProviderSettings, enabled = isServerConnected && !uiState.isLoading) {
                        Text(stringResource(R.string.retry))
                    }
                }
            }

            if (uiState.usesIntegrationCatalog) {
                providerAccountItems(
                    state = uiState,
                    query = query,
                    isServerConnected = isServerConnected,
                    onAdd = { integrationId -> renderedAccountScope?.let { viewModel.addProviderAccount(integrationId, it) } },
                    onActivate = { account -> renderedAccountScope?.let { viewModel.activateProviderAccount(account, it) } },
                    onRename = { account -> renderedAccountScope?.let {
                        viewModel.clearError(); editingAccount = account to it; accountLabel = account.label
                    } },
                    onRemove = { account -> renderedAccountScope?.let {
                        viewModel.clearError(); removingAccount = account to it
                    } },
                    onOpenStatus = { url ->
                        if (renderedAccountScope != null && viewModel.isProviderAccountScopeCurrent(renderedAccountScope)) {
                            val safe = runCatching { java.net.URI(url) }.getOrNull()?.let {
                                it.scheme in setOf("https", "http") && !it.host.isNullOrBlank() && it.rawUserInfo == null
                            } == true
                            if (!safe || runCatching { uriHandler.openUri(url) }.isFailure) {
                                clipboard.setText(AnnotatedString(url))
                                Toast.makeText(context, R.string.websearch_open_error, Toast.LENGTH_LONG).show()
                            } else accountBrowserScope = renderedAccountScope
                        }
                    },
                    onAdvancedSources = integrationsViewModel?.takeIf { additionalApiFeatures }?.let { vm ->
                        { vm.controller.open() }
                    },
                )
            }
            if (!uiState.usesIntegrationCatalog && matchingConnected.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.server_settings_providers_connected),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }
                items(matchingConnected, key = { it.providerId }) { provider ->
                    ProviderRow(
                        name = provider.providerName,
                        id = provider.providerId,
                        source = provider.source,
                        onConnect = { viewModel.clearError(); viewModel.openProviderConnection(provider.providerId) { connectProvider = provider } },
                        onDisconnect = { viewModel.disconnectProvider(provider.providerId) },
                        showConnect = false,
                        canDisconnect = provider.source != "env",
                        isSaving = uiState.isSaving,
                        networkEnabled = isServerConnected,
                        isAmoled = isAmoled,
                        showSource = true
                    )
                }
            }

            if (!uiState.usesIntegrationCatalog && matchingAvailable.isNotEmpty()) {
                item {
                    Spacer(modifier = Modifier.padding(top = 4.dp))
                    Text(
                        text = stringResource(R.string.server_settings_providers_available),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }
                items(matchingAvailable, key = { it.providerId }) { provider ->
                    ProviderRow(
                        name = provider.providerName,
                        id = provider.providerId,
                        source = provider.source,
                        onConnect = { viewModel.clearError(); viewModel.openProviderConnection(provider.providerId) { connectProvider = provider } },
                        onDisconnect = { viewModel.disconnectProvider(provider.providerId) },
                        showConnect = true,
                        canDisconnect = false,
                        isSaving = uiState.isSaving,
                        networkEnabled = isServerConnected,
                        isAmoled = isAmoled,
                        showSource = false
                    )
                }
            }
            if (!uiState.usesIntegrationCatalog && query.isNotBlank() && matchingConnected.isEmpty() && matchingAvailable.isEmpty() &&
                !uiState.isLoading && uiState.error == null && uiState.hasLoadedProviders) {
                item { Text(stringResource(R.string.websearch_results_empty)) }
            }
            if (query.isBlank() && !uiState.usesIntegrationCatalog && connected.isEmpty() && available.isEmpty() &&
                !uiState.isLoading && uiState.error == null && uiState.hasLoadedProviders) {
                item { Text(stringResource(R.string.extensions_empty)) }
            }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerProvidersList(
    onNavigateBack: () -> Unit,
    isServerConnected: Boolean,
    isServerConnecting: Boolean,
    onConnectServer: () -> Unit,
    onRefresh: () -> Unit,
    refreshEnabled: Boolean,
    useCompactSearch: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    items: LazyListScope.() -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            ServerSettingsTopBar(stringResource(R.string.server_settings_providers), onNavigateBack) {
                IconButton(onClick = onRefresh, enabled = refreshEnabled) {
                    Icon(Lucide.RefreshCw, contentDescription = stringResource(R.string.usage_refresh))
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!isServerConnected) {
                ServerConnectionBanner(connecting = isServerConnecting, onConnect = onConnectServer)
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item {
                    if (useCompactSearch) {
                        ProviderSearchField(query, onQueryChange)
                    } else {
                        OutlinedTextField(
                            value = query, onValueChange = onQueryChange, modifier = Modifier.fillMaxWidth(),
                            singleLine = true, label = { Text(stringResource(R.string.websearch_search)) },
                            trailingIcon = {
                                if (query.isNotEmpty()) IconButton(onClick = { onQueryChange("") }) {
                                    Icon(Lucide.X, contentDescription = stringResource(R.string.chat_clear))
                                }
                            },
                        )
                    }
                }
                items()
            }
        }
    }
}

@Composable
private fun ProviderSearchField(query: String, onQueryChange: (String) -> Unit) {
    val focusManager = LocalFocusManager.current
    val label = stringResource(R.string.websearch_search)
    Surface(
        shape = AppSearchShape,
        color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
        border = appAmoledBorder(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Lucide.Search, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                modifier = Modifier.weight(1f).semantics { contentDescription = label },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                decorationBox = { field ->
                    Box(Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(label, style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                        field()
                    }
                },
            )
            if (query.isNotEmpty()) IconButton(onClick = { onQueryChange("") }) {
                Icon(Lucide.X, stringResource(R.string.chat_clear), Modifier.size(18.dp))
            }
        }
    }
}

private fun providerAccountsEnabled(state: ServerSettingsUiState, connected: Boolean): Boolean =
    connected && !state.isSaving && !state.isLoading && state.accountScope != null

internal fun LazyListScope.providerAccountItems(
    state: ServerSettingsUiState,
    query: String,
    isServerConnected: Boolean,
    onAdd: (String) -> Unit,
    onActivate: (ServerCredential) -> Unit,
    onRename: (ServerCredential) -> Unit,
    onRemove: (ServerCredential) -> Unit,
    onOpenStatus: (String) -> Unit,
    onAdvancedSources: (() -> Unit)?,
) {
    val matchingAccountGroups = state.accountGroups.filter { group ->
        providerMatches(query, group.name, group.integrationId) ||
            group.accounts.any { providerMatches(query, it.label, it.id) } ||
            group.providers.any { providerMatches(query, it.providerName, it.providerId) }
    }
    val unboundProviderRoutes = state.providers.filter { it.integrationId.isNullOrBlank() }
    val matchingUnboundProviderRoutes = unboundProviderRoutes.filter {
        providerMatches(query, it.providerName, it.providerId) || it.source.orEmpty().contains(query, ignoreCase = true)
    }
    if (state.accountMutationAcknowledged) item {
        Text(stringResource(R.string.provider_accounts_changed), style = MaterialTheme.typography.bodySmall)
    }
    items(matchingAccountGroups, key = { "accounts:${it.integrationId}" }) { group ->
        ProviderAccountCard(
            group = group, enabled = providerAccountsEnabled(state, isServerConnected), isAmoled = isAmoledTheme(),
            onAdd = { onAdd(group.integrationId) }, onActivate = onActivate, onRename = onRename,
            onRemove = onRemove, onOpenStatus = onOpenStatus,
        )
    }
    items(matchingUnboundProviderRoutes, key = { "provider-route:${it.providerId}" }) {
        ProviderRouteCard(it, isAmoledTheme())
    }
    if (query.isNotBlank() && matchingAccountGroups.isEmpty() && matchingUnboundProviderRoutes.isEmpty() &&
        !state.isLoading && state.error == null) {
        item { Text(stringResource(R.string.websearch_results_empty)) }
    }
    if (query.isBlank() && state.accountGroups.isEmpty() && unboundProviderRoutes.isEmpty() &&
        !state.isLoading && state.error == null && state.hasLoadedProviders) {
        item { Text(stringResource(R.string.integration_sources_empty)) }
    }
    if (onAdvancedSources != null) item {
        Card(
            onClick = onAdvancedSources,
            enabled = isServerConnected && !state.isSaving,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            colors = CardDefaults.cardColors(
                containerColor = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
            ),
            border = appAmoledBorder(0.65f),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Lucide.Puzzle, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.integration_sources_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.integration_sources_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(forwardChevronIcon(), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun extractOAuthDeviceCode(instructions: String): String? {
    val codePattern = Regex("\\b[A-Z0-9]{3,}(?:-[A-Z0-9]{3,})+\\b")
    return codePattern.find(instructions)?.value
}

@Composable
private fun ProviderRow(
    name: String,
    id: String,
    source: String?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    showConnect: Boolean,
    canDisconnect: Boolean,
    isSaving: Boolean,
    networkEnabled: Boolean,
    isAmoled: Boolean,
    showSource: Boolean
) {
    Card(
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow
        ),
        border = appAmoledBorder(0.65f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(painterResource(getProviderIconRes(id)), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = id,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (showSource) {
                    source?.let { src ->
                        Text(
                            text = when (src) {
                                "env" -> stringResource(R.string.server_settings_provider_source_env)
                                "api" -> stringResource(R.string.server_settings_provider_source_api)
                                "config" -> stringResource(R.string.server_settings_provider_source_config)
                                "custom" -> stringResource(R.string.server_settings_provider_source_custom)
                                else -> stringResource(R.string.server_settings_provider_source_other)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.Center) {
                if (showConnect) {
                    TextButton(onClick = onConnect, enabled = networkEnabled && !isSaving) {
                        Text(stringResource(R.string.connect))
                    }
                } else if (canDisconnect) {
                    TextButton(onClick = onDisconnect, enabled = networkEnabled && !isSaving) {
                        Text(stringResource(R.string.disconnect))
                    }
                } else {
                    Text(
                        text = stringResource(R.string.server_settings_provider_env_connected),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                    )
                }
            }
        }
    }
}
