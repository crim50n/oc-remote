package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.oauthAuthorizationCode
import dev.minios.ocremote.data.api.oauthRedirectUrl
import dev.minios.ocremote.data.api.validNativeFormAnswer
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
    val awaitingStatus: Boolean = false,
)

class McpOAuthController(private val scope: CoroutineScope, private val api: OpenCodeApi,
    private val conn: ServerConnection, private val connected: () -> Boolean, private val onCompleted: () -> Unit,
    private val configurationRevision: () -> Long = { 0L },
    private val profileCurrent: () -> Boolean = { true },
) {
    private val _state = MutableStateFlow(McpOAuthUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var poll: Job? = null
    private var generation = 0
    private var active = false
    private var openedRevision = 0L
    private fun sameProfile(revision: Long) = revision == configurationRevision() && profileCurrent()
    private fun current(token: Int) = token == generation && sameProfile(openedRevision) && scope.isActive
    private fun canRequest(token: Int) = current(token) && connected()

    fun open(name: String, directory: String?, providerId: String? = null) {
        openTarget(name, directory, providerId, null)
    }

    fun openIntegration(name: String, integrationId: String, directory: String?) {
        openTarget(name, directory, null, integrationId)
    }

    fun retryMethods() {
        val state = _state.value
        if (state.visible && !state.busy && state.challenge == null && canRequest(generation)) openTarget(state.name, state.directory, state.providerId,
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
        if (!profileCurrent()) return
        _state.value = McpOAuthUiState(visible = true, name = name, directory = directory, busy = connected(),
            providerId = providerId, integrationId = integrationId, target = target)
        if (!connected()) return
        val token = generation
        job = scope.launch {
            try {
                if (!canRequest(token)) return@launch
                val methods = when (target) {
                    IntegrationAuthTarget.INTEGRATION -> api.integrationMethods(conn, requireNotNull(integrationId), directory)
                    IntegrationAuthTarget.PROVIDER -> api.providerIntegrationMethods(conn, requireNotNull(providerId), directory)
                    IntegrationAuthTarget.MCP -> api.mcpOAuthMethods(conn, name, directory)
                }
                if (!current(token)) return@launch
                val choices = if (target == IntegrationAuthTarget.MCP) methods.methods else methods.methods
                    .filter { it.type == "key" || (it.type in setOf("oauth", "external", "command") && it.id.isNotBlank()) }
                    .sortedBy { it.type == "key" }
                _state.update { it.copy(integrationId = methods.integrationId, methods = choices,
                    selected = choices.singleOrNull()?.takeIf { method -> method.type == "key" }) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(token)) failed(e) }
            finally { if (token == generation) _state.update { it.copy(busy = false) } }
        }
    }

    fun close() = dismiss(cancelLiveAttempt = true)

    /** A configuration or protocol change invalidates ownership; don't contact the replacement. */
    fun invalidate() = dismiss(cancelLiveAttempt = false)

    private fun dismiss(cancelLiveAttempt: Boolean) {
        val old = _state.value
        val revision = openedRevision
        generation++
        job?.cancel()
        stopPolling()
        _state.value = McpOAuthUiState()
        if (cancelLiveAttempt && old.visible && old.status == "pending") {
            val challenge = old.challenge ?: return
            scope.launch { cancelAttempt(old, challenge, revision) }
        }
    }

    private suspend fun cancelAttempt(state: McpOAuthUiState, challenge: McpOAuthChallenge, revision: Long) {
        val integrationId = state.integrationId ?: return
        val attemptId = challenge.attemptId ?: return
        if (!sameProfile(revision)) return
        try {
            withTimeoutOrNull(5000) {
                if (!sameProfile(revision)) return@withTimeoutOrNull
                if (challenge.mode == "command") api.cancelIntegrationCommand(conn, integrationId, attemptId, state.directory)
                else api.cancelMcpOAuth(conn, integrationId, attemptId, state.directory)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { report(e) }
    }

    fun select(method: McpOAuthMethod) {
        if (!_state.value.visible || _state.value.busy || _state.value.challenge != null || !canRequest(generation) ||
            method !in _state.value.methods || method.type !in setOf("key", "oauth", "external", "command")) return
        _state.update { it.copy(selected = method, error = false, message = null, availability = null) }
        if (method.form.isNullOrEmpty() && method.type != "key" &&
            !(method.type == "command" && method.command.isNotEmpty())) begin(null)
    }
    fun cancelMethod() { if (!_state.value.busy) _state.update { it.copy(selected = null, error = false) } }

    fun begin(answer: JsonObject?, onResult: (Boolean) -> Unit = {}, key: String? = null) {
        val state = _state.value
        val method = state.selected ?: return
        if (!state.visible || state.busy || state.challenge != null || !canRequest(generation)) { onResult(false); return }
        val secret = key?.trim()
        val missingKey = method.type == "key" && secret.isNullOrBlank()
        val invalidForm = method.form?.takeIf { it.isNotEmpty() }?.let {
            answer == null || !validNativeFormAnswer(it, answer)
        } == true
        if (state.target != IntegrationAuthTarget.MCP && (missingKey || invalidForm)) {
            _state.update { it.copy(error = true, availability = null) }
            onResult(false)
            return
        }
        _state.update { it.copy(busy = true, error = false, availability = null, status = "pending", message = null) }
        val token = generation
        val revision = openedRevision
        job = scope.launch {
            var success = false
            try {
                if (!canRequest(token)) return@launch
                val challenge = if (state.target == IntegrationAuthTarget.MCP) api.beginMcpOAuth(conn, state.name, state.integrationId, method.id, answer, state.directory)
                    else api.connectIntegrationMethod(conn, requireNotNull(state.integrationId), method, answer, secret, state.directory) {
                        canRequest(token)
                    }
                if (!current(token)) {
                    withContext(NonCancellable) { cancelAttempt(state, challenge, revision) }
                    return@launch
                }
                success = true
                if (challenge.mode == "complete") finishIntegration(state, token)
                else _state.update { it.copy(challenge = challenge) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(token)) failed(e) }
            finally {
                if (current(token)) {
                    _state.update { it.copy(busy = false) }
                    onResult(success)
                    startPolling()
                }
            }
        }
    }

    fun setActive(value: Boolean) {
        active = value
        if (value) startPolling() else stopPolling()
    }

    fun connectionChanged(available: Boolean) {
        if (available) startPolling() else stopPolling()
    }

    fun retryStatus() {
        val state = _state.value
        if (!canRequest(generation) || !state.canPoll()) return
        _state.update { it.copy(error = false, availability = null) }
        startPolling(allowFirstRead = true)
    }

    fun retryCommandStatus() {
        if (_state.value.challenge?.mode == "command") retryStatus()
    }

    private fun McpOAuthUiState.canPoll() =
        visible && !busy && status == "pending" && challenge != null &&
            (challenge.mode in setOf("auto", "legacy", "command") || awaitingStatus)

    private fun stopPolling() {
        poll?.cancel()
        poll = null
    }

    private fun startPolling(allowFirstRead: Boolean = false) {
        val state = _state.value
        if ((!active && !allowFirstRead) || poll?.isActive == true || !canRequest(generation) || !state.canPoll()) return
        val token = generation
        poll = scope.launch {
            var first = true
            var failures = 0
            while ((active || (first && allowFirstRead)) && canRequest(token) && _state.value.canPoll()) {
                first = false
                try {
                    checkStatus(state, token)
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!current(token)) return@launch
                    // Retry only status reads, never the sign-in or command itself.
                    if (!e.transient() || _state.value.status != "pending" || ++failures >= 4) {
                        failed(e, statusRead = state.challenge?.attemptId != null)
                        return@launch
                    }
                    report(e)
                }
                if (active && _state.value.canPoll()) delay(2000)
            }
        }
    }

    fun complete(input: String) {
        val state = _state.value
        val challenge = state.challenge ?: return
        if (!state.visible || state.busy || state.status != "pending" || state.awaitingStatus || !canRequest(generation)) return
        if (challenge.mode == "command") return
        if (challenge.mode == "auto" && !challenge.paste) {
            if (state.target == IntegrationAuthTarget.MCP && input.isBlank()) retryStatus()
            return
        }
        val code = try {
            val expectedState = challenge.state ?: runCatching {
                java.net.URI(challenge.url).rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("state=") }
                    ?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            }.getOrNull()
            if (challenge.mode == "auto") oauthRedirectUrl(input, expectedState)
            else oauthAuthorizationCode(input, expectedState)
        } catch (_: Exception) { _state.update { it.copy(error = true, availability = null) }; return }
        stopPolling()
        _state.update { it.copy(busy = true, error = false, availability = null) }
        val token = generation
        job = scope.launch {
            try {
                if (!canRequest(token)) return@launch
                api.completeMcpOAuth(conn, state.name, state.integrationId, challenge.attemptId, code, state.directory) {
                    canRequest(token)
                }
                if (current(token)) _state.update { it.copy(awaitingStatus = true) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current(token)) {
                    failed(e)
                    // A transport failure may have happened after delivery. Don't replay the POST.
                    if (challenge.attemptId != null && (e.transient() ||
                            (challenge.mode == "code" && (e as? OpenCodeHttpException)?.kind == "integration_authorization"))) {
                        _state.update { it.copy(awaitingStatus = true) }
                    }
                }
            } finally {
                if (current(token)) {
                    _state.update { it.copy(busy = false) }
                    startPolling(allowFirstRead = _state.value.awaitingStatus)
                }
            }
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
        currentCoroutineContext().ensureActive()
        if (!current(token)) return
        if (status == "complete" && state.target != IntegrationAuthTarget.MCP) {
            finishIntegration(state, token)
            return
        }
        val terminalFailure = status == "failed" || status == "expired"
        _state.update { it.copy(status = status, message = result.message?.take(16_384),
            error = if (terminalFailure) true else if (status == "complete") false else it.error,
            challenge = if (terminalFailure) null else it.challenge,
            selected = if (terminalFailure) null else it.selected,
            awaitingStatus = status == "pending" && it.awaitingStatus) }
        if (status == "complete") {
            if (state.integrationId != null && api.getMcpStatus(conn, state.directory)[state.name]?.status !in setOf("connected", "pending") && canRequest(token))
                api.connectMcp(conn, state.name, state.directory)
        }
        if (status != "pending" && current(token) && state.target == IntegrationAuthTarget.MCP) onCompleted()
    }

    private fun finishIntegration(state: McpOAuthUiState, token: Int) {
        _state.value = McpOAuthUiState(status = "complete")
        val revision = openedRevision
        // The dialog's disposal stops polling. Don't make its lifecycle own the catalog refresh.
        scope.launch {
            if (!sameProfile(revision)) return@launch
            api.invalidateProviderCatalog(conn, state.directory)
            if (canRequest(token)) onCompleted()
        }
    }

    private fun Exception.transient() = this is java.io.IOException ||
        (this is OpenCodeHttpException && (statusCode in setOf(408, 429) || statusCode in 500..599))

    private fun report(error: Exception) { Log.e("McpOAuth", "OAuth operation failed", java.io.IOException(error.javaClass.simpleName)) }
    private fun failed(error: Exception, statusRead: Boolean = false) {
        report(error)
        val availability = dev.minios.ocremote.data.api.apiFailureAvailability(error)
        val http = error as? OpenCodeHttpException
        val expiredAttempt = http?.kind == "IntegrationAttemptNotFoundError" || (statusRead && http?.statusCode == 404)
        _state.update { it.copy(error = true, availability = availability,
            challenge = if (expiredAttempt) null else it.challenge,
            selected = if (expiredAttempt) null else it.selected,
            awaitingStatus = !expiredAttempt && it.awaitingStatus,
            status = if (expiredAttempt) "failed" else it.status) }
    }
}
