package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.nativeFormExternalUrl
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.WebSearchResult
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.screens.chat.TerminalKeyboardInput
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WebSearchDialog(state: WebSearchUiState, controller: WebSearchController, connected: Boolean) {
    var providerMenu by remember { mutableStateOf(false) }
    val provider = state.providers.firstOrNull { it.id == state.selectedProviderId }
    val providerLabel = if (state.selectedProviderId == null) stringResource(R.string.websearch_provider_default)
        else provider?.let { it.name.ifBlank { it.id } } ?: state.selectedProviderId
    val desktop = LocalSettingsDesktopLayout.current
    val searchActions: @Composable () -> Unit = {
        AppPrimaryButton(onClick = controller::search, enabled = connected && state.canSearch) {
            Text(stringResource(R.string.websearch_search))
        }
        if (desktop) TextButton(onClick = controller::refresh, enabled = connected && !state.busy) {
            Text(stringResource(R.string.websearch_refresh))
        } else IconButton(onClick = controller::refresh, enabled = connected && !state.busy) {
            Icon(Lucide.RefreshCw, stringResource(R.string.websearch_refresh))
        }
        if (state.busy) TextButton(onClick = controller::cancel) { Text(stringResource(R.string.cancel)) }
    }
    AppSettingsDialog(
        title = stringResource(R.string.websearch_title),
        onDismissRequest = controller::close,
        actions = searchActions.takeUnless { desktop },
        modalClose = controller::close,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.websearch_scope), style = MaterialTheme.typography.bodySmall)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected))
            if (state.busy) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            TerminalKeyboardInput {
                OutlinedTextField(state.directory, controller::setDirectory, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.websearch_directory)) },
                    supportingText = { Text(stringResource(R.string.websearch_directory_hint)) })
                OutlinedTextField(state.query, controller::setQuery, Modifier.fillMaxWidth(), minLines = 2, maxLines = 5,
                    label = { Text(stringResource(R.string.websearch_query)) })
            }
            Text(stringResource(R.string.websearch_provider), style = MaterialTheme.typography.labelLarge)
            Box {
                OutlinedButton(onClick = { providerMenu = true }, enabled = state.providersLoaded && !state.busy) {
                    Text(providerLabel.orEmpty().take(512), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                AppDropdownMenu(expanded = providerMenu && state.providersLoaded && !state.busy,
                    onDismissRequest = { providerMenu = false }) {
                    AppDropdownMenuItem(text = { Text(stringResource(R.string.websearch_provider_default)) },
                        onClick = { controller.selectProvider(null); providerMenu = false })
                    state.providers.forEach { item ->
                        AppDropdownMenuItem(text = {
                            Text(item.name.ifBlank { item.id }.take(512), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }, onClick = { controller.selectProvider(item.id); providerMenu = false })
                    }
                }
            }
            if (state.providersLoaded && state.providers.isEmpty()) Text(stringResource(R.string.websearch_providers_empty))
            if (state.providerMissing) Text(stringResource(R.string.websearch_provider_missing),
                color = MaterialTheme.colorScheme.error)
            if (desktop) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { searchActions() }
            if (state.error) {
                if (state.availability == FeatureAvailability.UNSUPPORTED) Text(stringResource(R.string.websearch_unavailable))
                else {
                    ApiFeatureMessage(state.availability)
                    Text(stringResource(R.string.websearch_error), color = MaterialTheme.colorScheme.error)
                }
            }
            state.response?.let { response ->
                Text(stringResource(R.string.websearch_result_provider, response.providerId),
                    style = MaterialTheme.typography.labelLarge)
                // Explicitly label previous results when the draft was edited after a completed search.
                Text(stringResource(R.string.websearch_result_query, state.resultQuery.take(1024)),
                    maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                if (response.results.isEmpty()) Text(stringResource(R.string.websearch_results_empty))
                else {
                    WebSearchPager(state.resultIndex, response.results.size, R.string.websearch_result_position,
                        controller::setResultIndex)
                    key(response, state.resultIndex) {
                        WebSearchResultCard(response.results[state.resultIndex], state.contentPage, controller::setContentPage)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WebSearchPager(index: Int, count: Int, label: Int, onChange: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onChange(index - 1) }, enabled = index > 0) {
            Text(stringResource(R.string.websearch_previous))
        }
        Text(stringResource(label, index + 1, count), Modifier.padding(vertical = 12.dp),
            style = MaterialTheme.typography.labelMedium)
        TextButton(onClick = { onChange(index + 1) }, enabled = index + 1 < count) {
            Text(stringResource(R.string.websearch_next))
        }
    }
}

@Composable
private fun WebSearchResultCard(result: WebSearchResult, page: Int, onPage: (Int) -> Unit) {
    val uriHandler = LocalUriHandler.current
    val externalUrl = remember(result.url) { nativeFormExternalUrl(result.url) }
    var openError by remember { mutableStateOf(false) }
    val content = result.content.orEmpty()
    val pages = ((content.length - 1).coerceAtLeast(0) / WebSearchController.CONTENT_PAGE_CHARS) + 1
    OutlinedCard(Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = if (isAmoledTheme()) Color.Black
            else MaterialTheme.colorScheme.surfaceContainerLow),
        border = appAmoledBorder() ?: CardDefaults.outlinedCardBorder()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    result.title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                    Text(result.url, style = MaterialTheme.typography.bodySmall)
                    result.time.published?.let { time ->
                        val date = remember(time) {
                            // Date remains in the usual civil range; always show the authoritative ms value below.
                            if (time in -62_135_596_800_000.0..253_402_300_799_999.0)
                                DateFormat.getDateTimeInstance().format(Date(time.toLong())) else null
                        }
                        date?.let { Text(stringResource(R.string.websearch_published, it),
                            style = MaterialTheme.typography.bodySmall) }
                        Text(stringResource(R.string.websearch_published_ms, time.toString()),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text(webSearchContentPage(content, page), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (pages > 1) WebSearchPager(page, pages, R.string.websearch_content_position, onPage)
            TextButton(onClick = {
                if (externalUrl != null) try {
                    uriHandler.openUri(externalUrl)
                } catch (e: Exception) {
                    Log.e("WebSearch", "Opening web search result failed", IllegalStateException(e.javaClass.simpleName))
                    openError = true
                }
            }, enabled = externalUrl != null) { Text(stringResource(R.string.websearch_open)) }
            if (externalUrl == null) Text(stringResource(R.string.websearch_invalid_url),
                style = MaterialTheme.typography.bodySmall)
            if (openError) Text(stringResource(R.string.websearch_open_error), color = MaterialTheme.colorScheme.error)
        }
    }
}
