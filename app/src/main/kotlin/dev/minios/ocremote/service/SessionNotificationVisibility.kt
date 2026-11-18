package dev.minios.ocremote.service

/** Holds visibility and delivery/cancellation together so an activation cannot race a late retry. */
internal class SessionNotificationVisibility {
    private var activeSession: Pair<String, String>? = null

    @Synchronized
    fun activate(serverId: String, sessionId: String, cancelVisible: () -> Unit) {
        activeSession = serverId to sessionId
        cancelVisible()
    }

    @Synchronized
    fun deactivate(serverId: String, sessionId: String) {
        if (activeSession == serverId to sessionId) activeSession = null
    }

    @Synchronized
    fun postUnlessActive(serverId: String, sessionId: String, post: () -> Unit): Boolean {
        if (!shouldPostSessionNotification(activeSession, serverId, sessionId)) return false
        post()
        return true
    }
}
