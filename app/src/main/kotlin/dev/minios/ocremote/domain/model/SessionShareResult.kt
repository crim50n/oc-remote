package dev.minios.ocremote.domain.model

/** A public link is not a session snapshot. Only actual server snapshots may replace session fields. */
sealed interface SessionShareResult {
    data class Published(val url: String, val session: Session? = null) : SessionShareResult
    data class Unpublished(val session: Session) : SessionShareResult
}
