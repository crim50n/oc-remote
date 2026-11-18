package dev.minios.ocremote.ui.screens.guiplugin

import dev.minios.ocremote.data.api.GuiPluginBundle
import dev.minios.ocremote.data.api.GuiPluginSource
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerAuthenticationException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class GuiPluginTarget(val sessionId: String, val directory: String, val workspaceId: String?, val revision: Long)
internal enum class GuiPluginError { CONTEXT, UNSUPPORTED, AUTH, MISSING, RESPONSE }
internal data class GuiPluginUiState(
    val serverMode: Boolean = false,
    val catalog: List<String> = emptyList(),
    val selected: String? = null,
    val loaded: GuiPluginBundle? = null,
    val busy: Boolean = false,
    val catalogLoaded: Boolean = false,
    val error: GuiPluginError? = null,
)

/** Main-thread controller. All requests are explicit; close/stop retires both requests and realms. */
internal class GuiPluginController(
    private val scope: CoroutineScope,
    private val api: GuiPluginSource,
    private val conn: ServerConnection,
    private val connected: () -> Boolean,
    private val configurationRevision: () -> Long,
    private val target: () -> GuiPluginTarget?,
    private val canOpen: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(GuiPluginUiState())
    val state = _state.asStateFlow()
    private var visible = false
    private var foreground = false
    private var captured: GuiPluginTarget? = null
    private var configuration = 0L
    private var generation = 0L
    private var job: Job? = null
    private var retireRuntime: (() -> Unit)? = null

    fun open(invalidate: () -> Unit) {
        if (!visible && !canOpen()) return
        close()
        captured = target()
        configuration = configurationRevision()
        visible = true
        foreground = true
        retireRuntime = invalidate
        _state.value = GuiPluginUiState()
    }

    fun close() {
        retire()
        retireRuntime = null
        visible = false
        foreground = false
        captured = null
        _state.value = GuiPluginUiState()
    }

    fun foreground(value: Boolean) {
        foreground = value
        if (!value) {
            retire()
            _state.value = _state.value.copy(loaded = null, busy = false)
        }
    }

    fun contextChanged() {
        if (!visible || captured == target() && configuration == configurationRevision() && connected()) return
        retire()
        _state.value = _state.value.copy(catalog = emptyList(), selected = null, loaded = null,
            busy = false, catalogLoaded = false, error = GuiPluginError.CONTEXT)
    }

    fun current(): Boolean = visible && foreground && connected() && captured != null &&
        captured == target() && configuration == configurationRevision() && _state.value.error != GuiPluginError.CONTEXT

    fun mode(server: Boolean) {
        if (server && !dev.minios.ocremote.distribution.DistributionPolicy.SERVER_GUI) return
        retire()
        _state.value = _state.value.copy(serverMode = server, loaded = null, busy = false)
    }

    fun select(id: String) {
        if (id !in _state.value.catalog) return
        retire()
        _state.value = _state.value.copy(selected = id, loaded = null, busy = false, error = null)
    }

    fun refresh() = request(load = false)
    fun load() = request(load = true)
    fun disable() {
        retire()
        _state.value = _state.value.copy(loaded = null, busy = false)
    }

    private fun retire() {
        generation++
        job?.cancel()
        job = null
        retireRuntime?.invoke()
    }

    private fun request(load: Boolean) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.SERVER_GUI) return
        if (!current() || !_state.value.serverMode) { contextChanged(); return }
        val at = captured ?: return
        val id = _state.value.selected
        if (load && (id == null || id !in _state.value.catalog)) return
        retire()
        val epoch = generation
        _state.value = _state.value.copy(loaded = null, busy = true, error = null)
        job = scope.launch {
            fun accepted() = epoch == generation && current()
            try {
                // Recheck active eligibility even on reload; never run a removed/disabled plugin from an old catalog.
                val catalog = api.catalog(conn, at.directory, ::accepted)
                ensureActive()
                if (!accepted()) { contextChanged(); return@launch }
                _state.value = _state.value.copy(catalog = catalog, catalogLoaded = true,
                    selected = id?.takeIf { it in catalog })
                val bundle = if (load && id in catalog) api.bundle(conn, at.directory, id!!, ::accepted) else null
                ensureActive()
                if (accepted()) _state.value = _state.value.copy(loaded = bundle, busy = false,
                    error = if (load && bundle == null) GuiPluginError.MISSING else null)
                else contextChanged()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Neither exception chains nor response/bundle/options text enter logs or UI.
                Log.e("GuiPluginController", "GUI plugin read failed (${e.javaClass.simpleName})")
                if (accepted()) _state.value = _state.value.copy(busy = false, error = when (e) {
                    is UnsupportedOperationException -> GuiPluginError.UNSUPPORTED
                    is ServerAuthenticationException -> GuiPluginError.AUTH
                    is OpenCodeHttpException -> if (e.statusCode == 404) GuiPluginError.MISSING else GuiPluginError.RESPONSE
                    else -> GuiPluginError.RESPONSE
                }) else contextChanged()
            }
        }
    }
}
