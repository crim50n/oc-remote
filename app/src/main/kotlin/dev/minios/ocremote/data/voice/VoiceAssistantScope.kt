package dev.minios.ocremote.data.voice

/** The user's explicit call-level access choice, independent of the viewed screen. */
enum class VoiceAssistantScope { APPLICATION, SERVER, SESSION }

/** Immutable authority captured at Start; navigation cannot widen it. Contains no credentials. */
data class VoiceAssistantGrant(
    val scope: VoiceAssistantScope,
    val serverId: String? = null,
    val sessionId: String? = null,
) {
    init {
        fun valid(value: String?) = value != null && value.length in 1..256 && value.none(Char::isISOControl)
        when (scope) {
            VoiceAssistantScope.APPLICATION -> require(serverId == null && sessionId == null)
            VoiceAssistantScope.SERVER -> require(valid(serverId) && sessionId == null)
            VoiceAssistantScope.SESSION -> require(valid(serverId) && valid(sessionId) && sessionId!!.startsWith("ses_"))
        }
    }
    fun allowsServer(id: String): Boolean = id.isNotBlank() &&
        (scope == VoiceAssistantScope.APPLICATION || id == serverId)

    fun allowsSession(server: String, session: String): Boolean = allowsServer(server) &&
        session.startsWith("ses_") && (scope != VoiceAssistantScope.SESSION || session == sessionId)

    val allowsApplicationActions: Boolean get() = scope == VoiceAssistantScope.APPLICATION
    val allowsSessionCreation: Boolean get() = scope != VoiceAssistantScope.SESSION
}


/** Keep navigation useful without allowing it to widen the captured call authority. */
internal fun scopedVoiceAppLocation(location: VoiceAppLocation, grant: VoiceAssistantGrant,
    originalCurrent: Boolean = true): VoiceAppLocation {
    if (grant.scope == VoiceAssistantScope.SESSION && !originalCurrent)
        return voiceLocationWithoutSessions(location)
    fun allowed(session: VoiceViewedSession?) = session?.takeIf {
        grant.allowsSession(it.serverId, it.sessionId)
    }
    val visible = allowed(location.visibleSession)
    val last = allowed(location.lastViewedSession)
    val previous = allowed(location.previousViewedSession)
    val contextAllowed = if (location.visibleSession != null) visible != null
        else location.page == VoiceAppPage.VOICE && last != null
    return location.copy(
        visibleSession = visible,
        lastViewedSession = last,
        previousViewedSession = previous,
        recentMessagesNewestFirst = if (contextAllowed) location.recentMessagesNewestFirst else emptyList(),
        recentHistoryLoaded = contextAllowed && location.recentHistoryLoaded,
        previousTail = if (previous != null) location.previousTail else emptyList(),
        viewedStatus = location.viewedStatus.takeIf { contextAllowed },
        viewedNeedsInput = location.viewedNeedsInput.takeIf { contextAllowed },
        isNewSession = location.isNewSession.takeIf { contextAllowed },
        managesSessions = grant.allowsSessionCreation && location.managesSessions,
        navigationReason = location.navigationReason.takeIf { contextAllowed },
    )
}


/** Retire session context while keeping the surrounding voice conversation alive. */
internal fun voiceLocationWithoutSessions(location: VoiceAppLocation): VoiceAppLocation = location.copy(
    visibleSession = null, lastViewedSession = null, previousViewedSession = null,
    recentMessagesNewestFirst = emptyList(), recentHistoryLoaded = false, previousTail = emptyList(),
    viewedStatus = null, viewedNeedsInput = null, isNewSession = null, managesSessions = false,
    navigationReason = null,
)
