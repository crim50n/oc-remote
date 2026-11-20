package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable

/** Last server snapshot actually read on this device; never a phone wall-clock timestamp. */
@Serializable
data class SessionReadMarker(
    val createdAt: Long,
    val readThroughUpdatedAt: Long,
)
