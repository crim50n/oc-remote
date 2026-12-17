package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.data.api.isIntegrationSourceUrl
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.ServerIntegration
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class IntegrationSourcesUiState(
    val visible: Boolean = false,
    val directory: String = "",
    val url: String = "",
    val busy: Boolean = false,
    val loaded: Boolean = false,
    val error: Boolean = false,
    val added: Boolean = false,
    val availability: FeatureAvailability = FeatureAvailability.UNKNOWN,
    val integrations: List<ServerIntegration> = emptyList(),
) {
    val validUrl: Boolean get() = isIntegrationSourceUrl(url)
}

/** Main-scope controller; input survives errors, cancellation and dismiss/reopen. */
class IntegrationSourcesController(
    private val scope: CoroutineScope,
    private val api: OpenCodeApi,
    private val conn: ServerConnection,
    private val connected: () -> Boolean,
    private val configurationRevision: () -> Long = { 0L },
    private val canOpen: () -> Boolean = { false },
    private val profileCurrent: () -> Boolean = { true },
) {
    private val _state = MutableStateFlow(IntegrationSourcesUiState())
    val state = _state.asStateFlow()
    private var generation = 0L
    private var job: Job? = null
    private var invalidated = false
    val auth = McpOAuthController(scope, api, conn, connected, onCompleted = { catalogChanged() },
        configurationRevision = configurationRevision, profileCurrent = profileCurrent)

    fun open() {
        if (!_state.value.visible && !canOpen()) return
        _state.update { it.copy(visible = true) }
        refresh()
    }

    fun close() {
        cancel()
        auth.close()
        _state.update { it.copy(visible = false) }
    }

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        _state.update { it.copy(busy = false) }
    }

    fun connectionChanged(available: Boolean) {
        auth.connectionChanged(available)
        if (!available) cancel()
        else if (_state.value.visible) refresh()
    }

    fun profileChanged() {
        cancel()
        auth.invalidate()
        _state.update { it.copy(loaded = false, integrations = emptyList(), error = false,
            added = false, availability = FeatureAvailability.UNKNOWN) }
    }

    fun setUrl(value: String) {
        if (!_state.value.busy && value.length <= 4096) _state.update { it.copy(url = value, added = false) }
    }

    fun setDirectory(value: String) {
        if (_state.value.busy || value.length > 4096 || value == _state.value.directory) return
        cancel()
        auth.close()
        _state.update { it.copy(directory = value, loaded = false, integrations = emptyList(), error = false,
            added = false, availability = FeatureAvailability.UNKNOWN) }
    }

    fun catalogChanged() {
        if (!_state.value.visible || !connected()) return
        if (_state.value.busy) invalidated = true else refresh()
    }

    fun connect(integration: ServerIntegration) {
        val state = _state.value
        if (!state.busy && connected() && state.availability.allowsActions && integration in state.integrations) {
            auth.openIntegration(integration.name, integration.id, state.directory.trim().ifEmpty { null })
        }
    }

    fun refresh() = load(add = false)
    fun add() { if (_state.value.validUrl) load(add = true) }

    private fun load(add: Boolean) {
        val snapshot = _state.value
        if (!snapshot.visible || snapshot.busy || !connected() || !profileCurrent()) return
        val token = ++generation
        val revision = configurationRevision()
        val directory = snapshot.directory.trim().ifEmpty { null }
        fun current() = token == generation && connected() && revision == configurationRevision() && profileCurrent()
        _state.update { it.copy(busy = true, error = false) }
        job = scope.launch {
            try {
                if (add) {
                    api.addIntegrationSource(conn, snapshot.url, directory)
                    ensureActive()
                    if (!current()) return@launch
                    // Acknowledged persistence is distinct from a subsequent catalog read failure.
                    _state.update { it.copy(added = true) }
                }
                do {
                    invalidated = false
                    val integrations = api.integrations(conn, directory)
                    ensureActive()
                    if (!current()) return@launch
                    if (!invalidated) _state.update { it.copy(integrations = integrations, loaded = true,
                        availability = FeatureAvailability.AVAILABLE) }
                } while (invalidated)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) {
                    Log.e("IntegrationSources", "Integration operation failed", IllegalStateException(e.javaClass.simpleName))
                    _state.update { it.copy(error = true,
                        availability = apiFailureAvailability(e) ?: FeatureAvailability.UNKNOWN) }
                }
            } finally {
                if (token == generation) _state.update { it.copy(busy = false) }
            }
        }
    }
}
