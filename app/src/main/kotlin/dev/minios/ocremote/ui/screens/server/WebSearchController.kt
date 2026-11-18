package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.WebSearchApi
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.WebSearchInput
import dev.minios.ocremote.domain.model.WebSearchProvider
import dev.minios.ocremote.domain.model.WebSearchResponse
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WebSearchUiState(
    val visible: Boolean = false,
    val directory: String = "",
    val query: String = "",
    val selectedProviderId: String? = null,
    val providers: List<WebSearchProvider> = emptyList(),
    val providersLoaded: Boolean = false,
    val busy: Boolean = false,
    val searching: Boolean = false,
    val error: Boolean = false,
    val availability: FeatureAvailability = FeatureAvailability.UNKNOWN,
    val response: WebSearchResponse? = null,
    val resultQuery: String = "",
    val resultIndex: Int = 0,
    val contentPage: Int = 0,
) {
    val providerMissing: Boolean get() = selectedProviderId != null && providers.none { it.id == selectedProviderId }
    val canSearch: Boolean get() = providersLoaded && !busy && !providerMissing && query.isNotBlank() &&
        availability != FeatureAvailability.UNSUPPORTED
}

/** Main-scope controller. Refresh/reconnect never replays a search; drafts survive close and failures. */
class WebSearchController(
    private val scope: CoroutineScope,
    private val api: WebSearchApi,
    private val conn: ServerConnection,
    private val connected: () -> Boolean,
    private val configurationRevision: () -> Long = { 0L },
    private val canOpen: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(WebSearchUiState())
    val state = _state.asStateFlow()
    private var generation = 0L
    private var catalogRevision: Long? = null
    private var job: Job? = null

    fun open() {
        if (!canOpen() && !_state.value.visible) return
        if (_state.value.visible) return
        _state.update { it.copy(visible = true) }
        refresh()
    }

    fun close() {
        cancel()
        _state.update { it.copy(visible = false) }
    }

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        _state.update { it.copy(busy = false, searching = false) }
    }

    fun connectionChanged(available: Boolean) {
        if (!available) cancel() else if (_state.value.visible) refresh()
    }

    fun catalogChanged() {
        // Invalidate even while hidden/offline. Never execute a query in response to an event.
        cancel()
        catalogRevision = null
        _state.update { it.copy(providersLoaded = false, providers = emptyList(), response = null) }
        if (_state.value.visible && connected()) refresh()
    }

    fun setDirectory(value: String) {
        if (value.length > WebSearchApi.MAX_DIRECTORY_CHARS || value == _state.value.directory) return
        cancel()
        catalogRevision = null
        _state.update { it.copy(directory = value, providersLoaded = false, providers = emptyList(), response = null) }
    }

    fun setQuery(value: String) {
        if (value.length > WebSearchApi.MAX_QUERY_CHARS || value == _state.value.query) return
        // Editing a query cancels that search, but need not interrupt a provider catalog read.
        if (_state.value.searching) cancel()
        _state.update { it.copy(query = value) }
    }

    fun selectProvider(id: String?) {
        if (id != null && _state.value.providers.none { it.id == id }) return
        if (id == _state.value.selectedProviderId) return
        if (_state.value.searching) cancel()
        _state.update { it.copy(selectedProviderId = id) }
    }

    fun setResultIndex(index: Int) {
        if (index !in _state.value.response?.results.orEmpty().indices) return
        _state.update { it.copy(resultIndex = index, contentPage = 0) }
    }

    fun setContentPage(page: Int) {
        val state = _state.value
        val content = state.response?.results?.getOrNull(state.resultIndex)?.content.orEmpty()
        if (page < 0 || page > (content.length - 1).coerceAtLeast(0) / CONTENT_PAGE_CHARS) return
        _state.update { it.copy(contentPage = page) }
    }

    fun refresh() {
        if (!_state.value.visible || !connected()) return
        cancel()
        catalogRevision = null
        _state.update { it.copy(providersLoaded = false, providers = emptyList(), response = null) }
        launch(search = false)
    }

    fun search() {
        if (!_state.value.visible || !connected() || !_state.value.canSearch) return
        if (catalogRevision != configurationRevision()) {
            refresh()
            return
        }
        launch(search = true)
    }

    private fun launch(search: Boolean) {
        val snapshot = _state.value
        val token = ++generation
        val revision = configurationRevision()
        val directory = snapshot.directory.trim().ifEmpty { null }
        fun current() = token == generation && connected() && revision == configurationRevision()
        _state.update { it.copy(busy = true, searching = search, error = false) }
        job = scope.launch {
            try {
                if (search) {
                    val response = api.search(conn, directory, WebSearchInput(snapshot.query, snapshot.selectedProviderId), ::current)
                    ensureActive()
                    if (current()) _state.update { it.copy(response = response, resultQuery = snapshot.query,
                        resultIndex = 0, contentPage = 0, availability = FeatureAvailability.AVAILABLE) }
                } else {
                    val providers = api.providers(conn, directory, ::current)
                    ensureActive()
                    if (current()) {
                        catalogRevision = revision
                        _state.update { it.copy(providers = providers, providersLoaded = true,
                            availability = FeatureAvailability.AVAILABLE) }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) {
                    Log.e("WebSearch", "Web search operation failed", IllegalStateException(e.javaClass.simpleName))
                    _state.update { it.copy(error = true,
                        availability = apiFailureAvailability(e) ?: FeatureAvailability.UNKNOWN) }
                }
            } finally {
                // A superseded operation must not clear the next operation's progress state.
                if (token == generation) _state.update { it.copy(busy = false, searching = false) }
            }
        }
    }

    companion object {
        const val CONTENT_PAGE_CHARS = 4096
    }
}
