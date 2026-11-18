package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.UsageLimits
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Currency
import java.util.Date

internal fun usageConsoleUrl(value: String): String? = runCatching {
    val uri = java.net.URI(value)
    value.takeIf { uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null }
}.getOrNull()

@Composable
internal fun UsageLimitsDialog(
    state: UsageLimitsUiState, connected: Boolean, connecting: Boolean,
    onConnect: () -> Unit, onDismiss: () -> Unit, onDirectory: (String) -> Unit, onRefresh: () -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val currency = remember(locale) { NumberFormat.getCurrencyInstance(locale).apply {
        this.currency = Currency.getInstance("USD"); maximumFractionDigits = 4
    } }
    val date = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale) }
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 } }
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var linkError by remember(state.info?.workspace?.usageUrl) { mutableStateOf(false) }
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.usage_limits_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) { Icon(Lucide.X, stringResource(R.string.close)) }
            }
            if (!connected) ServerConnectionBanner(connecting = connecting, onConnect = onConnect)
            OutlinedTextField(state.directory, onDirectory, Modifier.fillMaxWidth(), singleLine = true,
                enabled = connected, label = { Text(stringResource(R.string.usage_directory)) })
            TextButton(onClick = onRefresh, enabled = connected && !state.loading) {
                Icon(Lucide.RefreshCw, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.usage_refresh))
            }
            if (state.loading) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            when {
                state.unsupported -> Text(stringResource(R.string.usage_unsupported))
                state.error -> Text(stringResource(R.string.usage_error), color = MaterialTheme.colorScheme.error)
                state.loaded && state.info == null -> {
                    Text(stringResource(R.string.usage_no_workspace_data))
                    Text(stringResource(R.string.usage_console_requirement), style = MaterialTheme.typography.bodySmall)
                }
            }
            state.info?.let { info ->
                Text(info.workspace.name ?: info.workspace.id, style = MaterialTheme.typography.titleMedium)
                usageConsoleUrl(info.workspace.usageUrl)?.let { url ->
                    TextButton(onClick = { linkError = runCatching { uriHandler.openUri(url) }.isFailure }) { Text(stringResource(R.string.usage_open_console)) }
                    if (linkError) {
                        Text(stringResource(R.string.websearch_open_error), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { clipboard.setText(AnnotatedString(url)) }) { Text(stringResource(R.string.chat_copy)) }
                    }
                }
                if (info.go == null && info.budgets.isEmpty()) Text(stringResource(R.string.usage_empty))
                info.go?.let { go ->
                    Text("OpenCode Go", style = MaterialTheme.typography.titleMedium)
                    listOf(R.string.usage_rolling to go.rolling, R.string.usage_weekly to go.weekly,
                        R.string.usage_monthly to go.monthly).forEach { (label, meter) ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("${stringResource(label)} · ${percent.format(meter.percent / 100)}",
                                style = MaterialTheme.typography.titleSmall)
                            LinearProgressIndicator(progress = { (meter.percent / 100).toFloat() }, Modifier.fillMaxWidth(),
                                color = if (meter.limited) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                            if (meter.limited) Text(stringResource(R.string.usage_limited), color = MaterialTheme.colorScheme.error)
                            Text(stringResource(R.string.usage_resets, date.format(Date(meter.resetsAt))), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (info.budgets.isNotEmpty()) Text("OpenCode Console", style = MaterialTheme.typography.titleMedium)
                info.budgets.forEach { budget ->
                    key(budget.id) { BudgetDetails(budget, currency, date) }
                }
            }
        }
    }
}

@Composable
private fun BudgetDetails(budget: UsageLimits.Budget, currency: NumberFormat, date: DateFormat) {
    var modelsExpanded by remember { mutableStateOf(false) }
    HorizontalDivider()
    Text(stringResource(if (budget.coverage == "all") R.string.usage_all_services else R.string.usage_models),
        style = MaterialTheme.typography.titleSmall)
    Text(stringResource(when {
        budget.scope == "each" -> R.string.usage_personal
        budget.shared -> R.string.usage_shared
        else -> R.string.usage_group
    }), style = MaterialTheme.typography.bodySmall)
    if (budget.per == "model") Text(stringResource(R.string.usage_per_model), style = MaterialTheme.typography.bodySmall)
    if (budget.vendors.isNotEmpty()) Text(budget.vendors.joinToString(), style = MaterialTheme.typography.bodySmall)
    budget.inputPriceAtLeast?.let { Text(stringResource(R.string.usage_input_price, currency.format(it)), style = MaterialTheme.typography.bodySmall) }
    Text(stringResource(R.string.usage_spent, currency.format(budget.spent), currency.format(budget.limit)))
    LinearProgressIndicator(progress = { budget.fraction }, Modifier.fillMaxWidth(),
        color = if (budget.reached) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
    if (budget.reached) Text(stringResource(R.string.usage_limited), color = MaterialTheme.colorScheme.error)
    Text(stringResource(R.string.usage_resets, date.format(Date(budget.resetsAt))), style = MaterialTheme.typography.bodySmall)
    if (budget.models.isNotEmpty()) {
        TextButton(onClick = { modelsExpanded = !modelsExpanded }) { Text(stringResource(R.string.server_settings_models)) }
        if (modelsExpanded) budget.models.forEach { model ->
            Text(model.name, style = MaterialTheme.typography.bodyMedium)
            Text("${model.providerId}/${model.modelId}", style = MaterialTheme.typography.bodySmall)
            model.spent?.let { Text(currency.format(it), style = MaterialTheme.typography.bodySmall) }
        }
    }
}
