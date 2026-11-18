package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.Session

/** Keep internal sessions in the event store for ownership, but out of ordinary chat discovery. */
internal fun visibleRootSessions(
    sessions: List<Session>,
    serverSessionIds: Set<String>,
    archived: Boolean,
): List<Session> = sessions.filter {
    it.id in serverSessionIds && it.isArchived == archived && it.parentId == null && !it.isVoiceReasoning
}
