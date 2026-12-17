package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Exact connection identity plus monotonic epochs, including conflated configuration/location ABA. */
internal data class SessionMenuTarget(
    val connection: ServerConnection,
    val configurationRevision: Long,
    val connectionRevision: Long,
    val sessionId: String,
    val directory: String,
    val workspaceId: String?,
    val locationRevision: Long,
    val catalogRevision: Long,
    val protocol: ServerProtocol?,
    val connected: Boolean,
    val sessionCreatedAt: Long? = null,
    val sessionProjectId: String? = null,
    val isVoiceReasoning: Boolean = false,
)

/** Missing origin identity stays missing; the voice screen must not adopt a later cache baseline. */
internal fun SessionMenuTarget?.voiceSessionLaunch(serverId: String, sessionId: String):
    dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch? {
    if (this?.isVoiceReasoning == true) return null
    return dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch(
        serverId, sessionId, this?.directory.orEmpty(), this?.workspaceId,
        this?.configurationRevision ?: -1L, this?.locationRevision ?: -1L,
        sessionCreatedAt = this?.sessionCreatedAt, sessionProjectId = this?.sessionProjectId,
    )
}

internal data class SessionMenuCapabilities(
    val target: SessionMenuTarget? = null,
    val schedules: FeatureAvailability = FeatureAvailability.UNKNOWN,
    val artifacts: FeatureAvailability = FeatureAvailability.UNKNOWN,
    val refreshing: Boolean = false,
) {
    fun availability(feature: ApiFeature): FeatureAvailability = when (feature) {
        ApiFeature.SCHEDULES -> schedules
        ApiFeature.ARTIFACTS -> artifacts
        else -> FeatureAvailability.UNKNOWN
    }
}

/** One-entry, ViewModel-lifetime cache. Observation/opening is local; only Refresh performs reads. */
internal class SessionMenuState(
    private val scope: CoroutineScope,
    private val currentTarget: () -> SessionMenuTarget?,
    private val additionalFeatures: () -> Boolean = { false },
    private val probe: suspend (SessionMenuTarget, ApiFeature) -> FeatureAvailability,
) {
    private val _state = MutableStateFlow(initial(currentTarget()))
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0L

    // Protocol discovery may complete during this explicit read; it is not a configuration change.
    private fun sameScope(a: SessionMenuTarget?, b: SessionMenuTarget?): Boolean =
        a == b || (a != null && b != null && a.copy(protocol = b.protocol) == b)

    private fun initial(target: SessionMenuTarget?): SessionMenuCapabilities {
        val availability = when {
            target?.protocol == ServerProtocol.V1 -> FeatureAvailability.UNSUPPORTED
            target != null && !target.connected -> FeatureAvailability.NETWORK_UNAVAILABLE
            else -> FeatureAvailability.UNKNOWN
        }
        return SessionMenuCapabilities(target, availability, availability)
    }

    fun contextChanged() {
        val next = currentTarget()
        if (_state.value.target == next) return
        if (sameScope(_state.value.target, next)) {
            _state.value = if (next?.protocol == ServerProtocol.V1 && !_state.value.refreshing) initial(next)
                else _state.value.copy(target = next)
            return
        }
        generation++
        job?.cancel()
        job = null
        _state.value = initial(next)
    }

    /** Also guards callbacks from an already-rendered panel after a move/configuration change. */
    fun canOpen(feature: ApiFeature): Boolean {
        contextChanged()
        return additionalFeatures() && _state.value.target?.protocol == ServerProtocol.V2 &&
            _state.value.target?.connected == true && !state.value.refreshing &&
            _state.value.availability(feature) == FeatureAvailability.AVAILABLE
    }

    fun refresh() {
        contextChanged()
        val target = _state.value.target ?: return
        if (!additionalFeatures() || !target.connected || target.protocol != ServerProtocol.V2 || _state.value.refreshing) return
        val token = ++generation
        // Reserve synchronously, so repeated clicks cannot start additional probes.
        _state.value = _state.value.copy(refreshing = true)
        job = scope.launch {
            suspend fun read(feature: ApiFeature): FeatureAvailability = try {
                withTimeout(10_000) { probe(target, feature) }
            } catch (e: TimeoutCancellationException) {
                Log.e("SessionMenu", "Capability read timed out", e)
                FeatureAvailability.NETWORK_UNAVAILABLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SessionMenu", "Unable to read session capability", e)
                apiFailureAvailability(e) ?: FeatureAvailability.UNKNOWN
            }
            val result = coroutineScope {
                val schedules = async { read(ApiFeature.SCHEDULES) }
                val artifacts = async { read(ApiFeature.ARTIFACTS) }
                schedules.await() to artifacts.await()
            }
            coroutineContext.ensureActive()
            val current = currentTarget()
            if (token == generation && sameScope(current, target)) {
                _state.value = SessionMenuCapabilities(current, result.first, result.second)
            } else if (token == generation) {
                contextChanged()
            }
        }
    }

    fun cancelRefresh() {
        generation++
        job?.cancel()
        job = null
        _state.value = _state.value.copy(refreshing = false)
        contextChanged()
    }
}

internal enum class SessionMenuSection { MESSAGE, WORKSPACE, ACTIVITY, SESSION, DATA, EXPERIMENTAL, APP }

internal fun sessionMenuActionEnabled(action: SessionMenuAction, connected: Boolean): Boolean = when (action) {
    SessionMenuAction.RELOAD, SessionMenuAction.RENAME, SessionMenuAction.DELETE, SessionMenuAction.NEW, SessionMenuAction.FORK,
    SessionMenuAction.COMPACT, SessionMenuAction.REVIEW, SessionMenuAction.EXPORT, SessionMenuAction.BACKGROUND,
    SessionMenuAction.MCP, SessionMenuAction.EXTENSIONS, SessionMenuAction.SCHEDULES,
    SessionMenuAction.ARTIFACTS, SessionMenuAction.SESSION_DETAILS,
    SessionMenuAction.GENERATE_CONTEXT -> connected
    else -> true
}

/** Direct dropdown actions. Empty sections are omitted by the presentation. */
internal fun sessionMenuActions(
    section: SessionMenuSection,
    sessionActions: Boolean,
    desktop: Boolean,
    v2Supported: Boolean,
    persistentSupported: Boolean,
    capabilities: SessionMenuCapabilities,
    additionalFeatures: Boolean = false,
    deleteVisible: Boolean = sessionActions,
    backgroundWorkVisible: Boolean = sessionActions,
    mcpVisible: Boolean = sessionActions,
): List<SessionMenuAction> = buildList {
    if (section == SessionMenuSection.DATA) {
        add(SessionMenuAction.COPY_ID)
    }
    if (!sessionActions && section != SessionMenuSection.APP) {
        if (section == SessionMenuSection.SESSION && deleteVisible) add(SessionMenuAction.DELETE)
        if (section == SessionMenuSection.ACTIVITY && backgroundWorkVisible) add(SessionMenuAction.BACKGROUND_WORK)
        if (section == SessionMenuSection.WORKSPACE && mcpVisible) add(SessionMenuAction.MCP)
        return@buildList
    }
    when (section) {
        SessionMenuSection.MESSAGE -> {
            add(SessionMenuAction.COMPRESS_IMAGES)
            if (v2Supported) add(SessionMenuAction.GENERATE_CONTEXT)
        }
        SessionMenuSection.WORKSPACE -> {
            add(SessionMenuAction.FILES)
            add(SessionMenuAction.TERMINAL)
            if (mcpVisible) add(SessionMenuAction.MCP)
            add(SessionMenuAction.EXTENSIONS)
        }
        SessionMenuSection.ACTIVITY -> {
            if (v2Supported && capabilities.schedules == FeatureAvailability.AVAILABLE) add(SessionMenuAction.SCHEDULES)
            if (v2Supported && capabilities.artifacts == FeatureAvailability.AVAILABLE) add(SessionMenuAction.ARTIFACTS)
            if (v2Supported) add(SessionMenuAction.SESSION_DETAILS)
            if (backgroundWorkVisible) add(SessionMenuAction.BACKGROUND_WORK)
            add(SessionMenuAction.BACKGROUND)
            add(SessionMenuAction.CAPABILITIES)
        }
        SessionMenuSection.SESSION -> {
            addAll(listOf(SessionMenuAction.NEW, SessionMenuAction.RENAME, SessionMenuAction.FORK, SessionMenuAction.RELOAD,
                SessionMenuAction.COMPACT, SessionMenuAction.REVIEW))
            if (deleteVisible) add(SessionMenuAction.DELETE)
        }
        SessionMenuSection.DATA -> {
            add(SessionMenuAction.EXPORT)
            add(SessionMenuAction.WEB)
        }
        SessionMenuSection.EXPERIMENTAL -> add(SessionMenuAction.GUI_PROTOTYPE)
        SessionMenuSection.APP -> if (desktop) addAll(listOf(
            SessionMenuAction.FULL_WIDTH, SessionMenuAction.SERVERS, SessionMenuAction.ADD_SERVER,
            SessionMenuAction.SETTINGS, SessionMenuAction.ABOUT,
        ))
    }
}.filter { additionalFeatures || !it.isAdditionalApiAction() }

internal fun SessionMenuAction.isAdditionalApiAction(): Boolean = this in setOf(
    SessionMenuAction.SCHEDULES, SessionMenuAction.ARTIFACTS, SessionMenuAction.SESSION_DETAILS,
    SessionMenuAction.GUI_PROTOTYPE, SessionMenuAction.CAPABILITIES,
)
