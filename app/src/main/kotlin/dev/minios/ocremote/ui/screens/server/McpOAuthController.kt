package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.oauthAuthorizationCode
import dev.minios.ocremote.domain.model.McpOAuthChallenge
import dev.minios.ocremote.domain.model.McpOAuthMethod
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

enum class IntegrationAuthTarget { MCP, PROVIDER, INTEGRATION }

data class McpOAuthUiState(
    val visible: Boolean = false, val name: String = "", val directory: String? = null,
    val integrationId: String? = null, val methods: List<McpOAuthMethod> = emptyList(),
    val selected: McpOAuthMethod? = null, val challenge: McpOAuthChallenge? = null,
    val busy: Boolean = false, val error: Boolean = false, val status: String = "pending",
    val providerId: String? = null,
    val target: IntegrationAuthTarget = IntegrationAuthTarget.MCP,
    val message: String? = null,
    val availability: dev.minios.ocremote.domain.model.FeatureAvailability? = null,
)

class McpOAuthController(private val scope: CoroutineScope, private val api: OpenCodeApi,
    private val conn: ServerConnection, private val connected: () -> Boolean, private val onCompleted: () -> Unit,
    private val configurationRevision: () -> Long = { 0L },
) {
    private val _state = MutableStateFlow(McpOAuthUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var poll: Job? = null
    private var generation = 0
    private var active = false
    private var openedRevision = 0L
    private fun current(token: Int) = token == generation && connected() && openedRevision == configurationRevision()

    fun open(name: String, directory: String?, providerId: String? = null) {
        openTarget(name, directory, providerId, null)
    }

    fun openIntegration(name: String, integrationId: String, directory: String?) {
        openTarget(name, directory, null, integrationId)
    }

    fun retryMethods() {
        val state = _state.value
        if (!state.busy && connected()) openTarget(state.name, state.directory, state.providerId,
            state.integrationId.takeIf { state.target == IntegrationAuthTarget.INTEGRATION })
    }

    private fun openTarget(name: String, directory: String?, providerId: String?, integrationId: String?) {
        close()
        openedRevision = configurationRevision()
        val target = when {
            integrationId != null -> IntegrationAuthTarget.INTEGRATION
            providerId != null -> IntegrationAuthTarget.PROVIDER
            else -> IntegrationAuthTarget.MCP
        }
        _state.value = McpOAuthUiState(visible = true, name = name, directory = directory, busy = connected(),
            providerId = providerId, integrationId = integrationId, target = target)
        if (!connected()) return
        val token = generation
        job = scope.launch {
            try {
                val methods = when (target) {
                    IntegrationAuthTarget.INTEGRATION -> api.integrationMethods(conn, requireNotNull(integrationId), directory)
                    IntegrationAuthTarget.PROVIDER -> api.providerIntegrationMethods(conn, requireNotNull(providerId), directory)
                    IntegrationAuthTarget.MCP -> api.mcpOAuthMethods(conn, name, directory)
                }
                if (current(token)) _state.update { it.copy(integrationId = methods.integrationId, methods = methods.methods) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(token)) failed(e) }
            finally { if (token == generation) _state.update { it.copy(busy = false) } }
        }
    }

    fun close() {
        val old = _state.value
        generation++; job?.cancel(); poll?.cancel()
        _state.update { it.copy(visible = false, busy = false, selected = null, challenge = null, message = null) }
        val attempt = old.challenge?.attemptId
        if (attempt != null && old.integrationId != null && old.status == "pending") scope.launch {
            try { withTimeout(5000) {
                if (old.challenge.mode == "command") api.cancelIntegrationCommand(conn, old.integrationId, attempt, old.directory)
                else api.cancelMcpOAuth(conn, old.integrationId, attempt, old.directory)
            } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { report(e) }
        }
    }

    fun select(method: McpOAuthMethod) {
        if (_state.value.busy || _state.value.challenge != null || !current(generation) ||
            method !in _state.value.methods || method.type !in setOf("key", "oauth", "external", "command")) return
        _state.update { it.copy(selected = method, error = false, message = null, availability = null) }
        if (method.form.isNullOrEmpty() && method.type != "key") begin(null)
    }
    fun cancelMethod() { if (!_state.value.busy) _state.update { it.copy(selected = null, error = false) } }

    fun begin(answer: JsonObject?, onResult: (Boolean) -> Unit = {}, key: String? = null) {
        val state = _state.value
        val method = state.selected ?: return
        if (state.busy || !current(generation)) { onResult(false); return }
        _state.update { it.copy(busy = true, error = false, availability = null) }
        val token = generation
        job = scope.launch {
            var success = false
            try {
                val challenge = if (state.target == IntegrationAuthTarget.MCP) api.beginMcpOAuth(conn, state.name, state.integrationId, method.id, answer, state.directory)
                    else api.connectIntegrationMethod(conn, requireNotNull(state.integrationId), method, answer, key, state.directory)
                if (!current(token)) {
                    if (state.integrationId != null && challenge.attemptId != null) withContext(NonCancellable) {
                        withTimeoutOrNull(5000) {
                            if (challenge.mode == "command") api.cancelIntegrationCommand(conn, state.integrationId, challenge.attemptId, state.directory)
                            else api.cancelMcpOAuth(conn, state.integrationId, challenge.attemptId, state.directory)
                        }
                    }
                    return@launch
                }
                _state.update { it.copy(challenge = challenge, status = if (challenge.mode == "complete") "complete" else "pending") }
                if (challenge.mode == "complete") {
                    api.invalidateProviderCatalog(conn, state.directory)
                    onCompleted()
                }
                success = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(token)) failed(e) }
            finally {
                if (token == generation) { _state.update { it.copy(busy = false) }; startPolling() }
                onResult(success)
            }
        }
    }

    fun setActive(value: Boolean) { active = value; if (value) startPolling() else poll?.cancel() }
    private fun startPolling() {
        poll?.cancel()
        val state = _state.value
        if (!active || !state.visible || state.busy || state.status != "pending" || state.challenge?.mode !in setOf("auto", "legacy", "command") || !current(generation)) return
        val token = generation
        poll = scope.launch {
            try {
                while (active && current(token) && _state.value.status == "pending") {
                    checkStatus(state, token)
                    delay(2000)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(token)) failed(e) }
        }
    }

    fun complete(input: String) {
        val state = _state.value
        val challenge = state.challenge ?: return
        if (state.busy || state.status == "complete" || !current(generation)) return
        val code = if (input.isBlank() && challenge.mode == "auto") null else try {
            oauthAuthorizationCode(input, challenge.state ?: runCatching {
                java.net.URI(challenge.url).rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("state=") }
                    ?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            }.getOrNull())
        } catch (_: Exception) { _state.update { it.copy(error = true) }; return }
        poll?.cancel()
        _state.update { it.copy(busy = true, error = false, availability = null) }
        val token = generation
        job = scope.launch {
            try {
                if (code != null) api.completeMcpOAuth(conn, state.name, state.integrationId, challenge.attemptId, code, state.directory)
                checkStatus(state, token)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(token)) failed(e) }
            finally { if (token == generation) { _state.update { it.copy(busy = false) }; startPolling() } }
        }
    }

    private suspend fun checkStatus(state: McpOAuthUiState, token: Int) {
        val challenge = state.challenge ?: return
        val result = if (state.integrationId != null && challenge.attemptId != null) {
            if (challenge.mode == "command") api.integrationCommandStatus(conn, state.integrationId, challenge.attemptId, state.directory)
            else api.mcpOAuthStatus(conn, state.integrationId, challenge.attemptId, state.directory)
        }
        else dev.minios.ocremote.domain.model.McpOAuthStatus(when (api.getMcpStatus(conn, state.directory)[state.name]?.status) {
            "connected" -> "complete"
            "failed", "needs_client_registration" -> "failed"
            else -> "pending"
        })
        val status = result.status
        if (!current(token)) return
        val terminalFailure = status == "failed" || status == "expired"
        _state.update { it.copy(status = status, message = result.message?.take(16_384),
            error = if (terminalFailure) true else if (status == "complete") false else it.error,
            challenge = if (terminalFailure) null else it.challenge,
            selected = if (terminalFailure) null else it.selected) }
        if (status == "complete") {
            if (state.target != IntegrationAuthTarget.MCP) api.invalidateProviderCatalog(conn, state.directory)
            else if (state.integrationId != null && api.getMcpStatus(conn, state.directory)[state.name]?.status !in setOf("connected", "pending"))
                api.connectMcp(conn, state.name, state.directory)
        }
        if (status != "pending" && token == generation) onCompleted()
    }
    private fun report(error: Exception) { Log.e("McpOAuth", "OAuth operation failed", java.io.IOException(error.javaClass.simpleName)) }
    private fun failed(error: Exception) {
        report(error)
        val availability = dev.minios.ocremote.data.api.apiFailureAvailability(error)
        val expiredAttempt = (error as? dev.minios.ocremote.data.api.OpenCodeHttpException)?.kind == "IntegrationAttemptNotFoundError"
        _state.update { it.copy(error = true, availability = availability,
            challenge = if (expiredAttempt) null else it.challenge,
            selected = if (expiredAttempt) null else it.selected,
            status = if (expiredAttempt) "failed" else it.status) }
    }
}
