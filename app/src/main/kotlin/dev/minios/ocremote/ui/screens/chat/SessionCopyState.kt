package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.navigation.SessionWebLink
import dev.minios.ocremote.ui.navigation.sessionWebLink
import dev.minios.ocremote.logging.AppLogger as Log

/** The web destination is only for Open in Web; the clipboard accepts the displayed ID alone. */
internal data class SessionCopyState(val sessionId: String? = null, val webLink: SessionWebLink? = null)

/** Immutable navigation ID remains copyable before a load or while disconnected. */
internal fun sessionCopyState(
    displayedSessionId: String,
    session: Session?,
    baseUrl: String,
    protocol: ServerProtocol?,
    matchesConfiguration: Boolean,
): SessionCopyState {
    val id = displayedSessionId.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
    return SessionCopyState(id, if (id != null && session?.id == id && matchesConfiguration) {
        sessionWebLink(baseUrl, protocol, id)
    } else null)
}

internal enum class SessionCopyResult { COPIED, UNAVAILABLE, FAILED }

/** Used by both menu layouts. No API calls; failures never expose clipboard contents in logs. */
internal fun copySessionValue(
    action: SessionMenuAction,
    state: SessionCopyState,
    write: (String) -> Unit,
): SessionCopyResult {
    val value = when (action) {
        SessionMenuAction.COPY_ID -> state.sessionId
        else -> null
    } ?: return SessionCopyResult.UNAVAILABLE
    return try {
        write(value)
        SessionCopyResult.COPIED
    } catch (e: Exception) {
        Log.e("SessionCopy", "Unable to write session reference to clipboard", e)
        SessionCopyResult.FAILED
    }
}
