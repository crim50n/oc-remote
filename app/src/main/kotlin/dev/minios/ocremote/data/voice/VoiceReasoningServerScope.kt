package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot

/** Explicit server/project access for a helper model, with no implied user coding session. */
internal class VoiceReasoningServerScope(
    val serverId: String,
    val connection: ServerConnection,
    val directory: String,
    val revision: ServerConnectionSnapshot,
    val projectId: String? = null,
) {
    init {
        require(serverId.length in 1..256 && serverId.none(Char::isISOControl))
        require(directory.isNotBlank() && directory.length <= 4096 && directory.none(Char::isISOControl))
        require(projectId == null || projectId.length in 1..256)
    }
    override fun toString() = "VoiceReasoningServerScope(redacted)"
}
