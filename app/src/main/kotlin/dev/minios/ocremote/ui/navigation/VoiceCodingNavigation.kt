package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import dev.minios.ocremote.ui.screens.server.voiceLaunchProblem

internal sealed interface VoiceCodingNavigation {
    data object Pop : VoiceCodingNavigation
    class Open(val route: String) : VoiceCodingNavigation
}

/** The caller's retained guard authorizes this launch; never substitute a current/global session. */
internal fun voiceCodingNavigation(
    launch: VoiceSessionLaunch,
    server: ServerConfig?,
    sessions: List<Session>,
    previousMatches: Boolean,
    targetCurrent: Boolean,
): VoiceCodingNavigation? {
    if (!targetCurrent || server == null || server.id != launch.serverId) return null
    if (voiceLaunchProblem(launch, sessions, launch.configurationRevision, launch.locationRevision) != null) return null
    if (previousMatches) return VoiceCodingNavigation.Pop
    return VoiceCodingNavigation.Open(Screen.Chat.createRoute(
        server.url, server.username, server.password.orEmpty(), server.displayName, server.id, launch.sessionId))
}
