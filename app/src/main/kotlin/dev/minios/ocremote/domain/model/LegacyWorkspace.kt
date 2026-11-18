package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object LegacyWorkspace {
    @Serializable data class Adapter(val type: String, val name: String, val description: String)
    @Serializable data class Status(@SerialName("workspaceID") val workspaceId: String, val status: String)
}
