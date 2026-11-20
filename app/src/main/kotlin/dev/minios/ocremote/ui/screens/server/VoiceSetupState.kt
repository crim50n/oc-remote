package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.data.voice.VoiceCodingTarget
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import dev.minios.ocremote.data.voice.VoiceAssistantScope
import dev.minios.ocremote.data.voice.VoiceAssistantGrant

/** Immutable authorization from the session menu, not a saved/global "last target". No credentials. */
data class VoiceSessionLaunch(
    val serverId: String,
    val sessionId: String,
    val directory: String,
    val workspaceId: String?,
    val configurationRevision: Long,
    val locationRevision: Long,
    val processIdentity: String = VoiceLaunchProcess.identity,
    val sessionCreatedAt: Long? = null,
    val sessionProjectId: String? = null,
)

/** Epochs are process-local. A restored old route must not match a new process's recycled epochs. */
internal object VoiceLaunchProcess {
    val identity: String = java.util.UUID.randomUUID().toString()
}

data class VoiceScopeServer(val id: String, val name: String, val connected: Boolean)
data class VoiceScopeProject(val directory: String, val name: String)

data class VoiceSetupState(
    val mediaServerName: String? = null,
    val launch: VoiceSessionLaunch? = null,
    val scope: VoiceAssistantScope = if (launch == null) VoiceAssistantScope.APPLICATION else VoiceAssistantScope.SESSION,
    val scopeServerId: String? = launch?.serverId,
    val scopeDirectory: String? = launch?.directory,
    val availableServers: List<VoiceScopeServer> = emptyList(),
    val availableProjects: List<VoiceScopeProject> = emptyList(),
    val projectsLoading: Boolean = false,
    val projectsFailed: Boolean = false,
    val sessionTitle: String? = null,
    val targetLoading: Boolean = false,
    val targetProblem: VoiceCodingProblem? = null,
    val preferencesLoaded: Boolean = false,
    val preferenceError: Boolean = false,
    val preferredModel: String? = null,
    val editing: Boolean = false,
    val proxyEditable: Boolean = true,
    val proxy: dev.minios.ocremote.data.voice.VoiceProxyStatus = dev.minios.ocremote.data.voice.VoiceProxyStatus(),
    val reasoning: VoiceReasoningSelection = VoiceReasoningSelection(),
    val reasoningLoaded: Boolean = false,
    val reasoningModels: VoiceReasoningModels = VoiceReasoningModels(),
    val subscription: dev.minios.ocremote.data.voice.PhoneSubscriptionState = dev.minios.ocremote.data.voice.PhoneSubscriptionState(),
)

/** The entry route only supplies a session option; scope is an explicit, immutable Start choice. */
internal fun voiceSetupGrant(setup: VoiceSetupState): VoiceAssistantGrant? = runCatching { when (setup.scope) {
    VoiceAssistantScope.APPLICATION -> VoiceAssistantGrant(VoiceAssistantScope.APPLICATION)
    VoiceAssistantScope.SERVER -> setup.scopeServerId?.takeIf { id ->
        setup.availableServers.any { it.id == id }
    }?.let { VoiceAssistantGrant(VoiceAssistantScope.SERVER, it) }
    VoiceAssistantScope.SESSION -> setup.launch?.let {
        VoiceAssistantGrant(VoiceAssistantScope.SESSION, it.serverId, it.sessionId)
    }
} }.getOrNull()

internal fun voiceScopeReasoningReady(setup: VoiceSetupState): Boolean {
    if (voiceSetupGrant(setup) == null) return false
    if (setup.scope == VoiceAssistantScope.APPLICATION &&
        setup.reasoning.source == VoiceReasoningSource.SERVER_MODEL) return false
    if (setup.reasoning.source == VoiceReasoningSource.SERVER_MODEL && setup.scope != VoiceAssistantScope.SESSION) {
        if (setup.scopeDirectory.isNullOrBlank() ||
            setup.availableProjects.none { it.directory == setup.scopeDirectory }) return false
    }
    return true
}

/** A completed setup can start its explicitly chosen scope without borrowing another session. */
internal fun voiceCanFinishSetup(
    setup: VoiceSetupState,
    state: VoiceUiState,
    phone: VoicePhoneAccessState,
    reasoningPhone: VoicePhoneAccessState = VoicePhoneAccessState(),
): Boolean {
    if (!setup.preferencesLoaded || setup.targetLoading || setup.subscription.busy || state.phase != VoicePhase.IDLE) return false
    if (!voiceScopeReasoningReady(setup)) return false
    if (state.credentialSource == VoiceCredentialSource.SERVER_BROKER &&
        setup.scope != VoiceAssistantScope.SESSION &&
        setup.availableServers.none { it.id == setup.scopeServerId }) return false
    if (setup.scope != VoiceAssistantScope.SESSION && VoiceEngine.of(state.selected.orEmpty()) != VoiceEngine.LIVE) return false
    if (!state.loaded || state.selected == null || state.transport !in state.transports ||
        setup.preferredModel != null && setup.preferredModel != state.selected) return false
    if (state.models.none { it.model == state.selected && it.available && VoiceEngine.of(it.model) != null }) return false
    if (VoiceEngine.of(state.selected.orEmpty()) == VoiceEngine.LIVE) {
        if (!setup.reasoningLoaded) return false
        if (!voiceReasoningSelectionReady(setup.reasoning, setup.reasoningModels, reasoningPhone, setup.subscription)) return false
    }
    return state.credentialSource != VoiceCredentialSource.PHONE_OPENAI_KEY || phone.ready && state.credentialReady
}

/** Imported IDs may collide across servers. Never infer a current/first session as a substitute. */
internal fun selectedVoiceSession(serverId: String, sessionId: String, sessions: List<Session>): Session? =
    sessions.singleOrNull { it.serverId == serverId && it.id == sessionId && it.time.archived == null }

internal fun voiceLaunchProblem(
    launch: VoiceSessionLaunch,
    sessions: List<Session>,
    configurationRevision: Long,
    locationRevision: Long,
): VoiceCodingProblem? {
    if (!launch.hasOriginalIdentity()) return VoiceCodingProblem.CHANGED
    if (launch.processIdentity != VoiceLaunchProcess.identity) return VoiceCodingProblem.CHANGED
    val session = selectedVoiceSession(launch.serverId, launch.sessionId, sessions)
        ?: return VoiceCodingProblem.DELETED
    if (session.isVoiceReasoning) return VoiceCodingProblem.UNSUPPORTED
    return if (launch.directory.isBlank() || launch.configurationRevision != configurationRevision ||
        launch.locationRevision != locationRevision || session.directory != launch.directory ||
        session.workspaceId != launch.workspaceId || session.time.created != launch.sessionCreatedAt ||
        session.projectId != launch.sessionProjectId) VoiceCodingProblem.CHANGED else null
}

private fun VoiceSessionLaunch.hasOriginalIdentity() =
    sessionCreatedAt != null && sessionCreatedAt >= 0 && !sessionProjectId.isNullOrBlank()

/** A missing/moved/replaced target is retired, even if the same ID/path later reappears. */
internal class VoiceSessionGuard(private val launch: VoiceSessionLaunch) {
    private var retired: VoiceCodingProblem? = null

    @Synchronized
    fun retire(problem: VoiceCodingProblem): VoiceCodingProblem {
        if (problem in setOf(VoiceCodingProblem.CHANGED, VoiceCodingProblem.DELETED)) retired = problem
        return retired ?: problem
    }

    @Synchronized
    fun check(sessions: List<Session>, configurationRevision: Long, locationRevision: Long): VoiceCodingProblem? {
        retired?.let { return it }
        voiceLaunchProblem(launch, sessions, configurationRevision, locationRevision)?.let { return retire(it) }
        return null
    }

    /** Authoritative selection must match the menu's original identity, not just its own preflight. */
    @Synchronized
    fun checkSelected(target: VoiceCodingTarget): VoiceCodingProblem? {
        retired?.let { return it }
        if (!launch.hasOriginalIdentity() || launch.processIdentity != VoiceLaunchProcess.identity ||
            target.serverId != launch.serverId || target.sessionId != launch.sessionId ||
            target.directory != launch.directory || target.revision.configurationRevision != launch.configurationRevision ||
            !target.revision.matchesConfiguration || !target.revision.connected ||
            target.identity.created != launch.sessionCreatedAt || target.identity.projectId != launch.sessionProjectId)
            return retire(VoiceCodingProblem.CHANGED)
        return null
    }
}
