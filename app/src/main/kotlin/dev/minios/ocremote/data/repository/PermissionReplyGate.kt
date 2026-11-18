package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.ServerConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * One process-wide permission submission gate shared by chat and notification entry points.
 * The caller supplies its already-captured connection, including authentication; this gate never
 * resolves a newer configuration or retains a client. Duplicates are rejected, never queued/replayed.
 */
internal object PermissionReplyGate {
    private data class Key(
        val serverId: String,
        val connection: ServerConnection,
        val sessionId: String,
        val requestId: String,
    )

    private val active = ConcurrentHashMap.newKeySet<Key>()

    suspend fun <T : Any> runIfAvailable(
        serverId: String,
        connection: ServerConnection,
        sessionId: String,
        requestId: String,
        action: suspend () -> T,
    ): T? {
        val key = Key(serverId, connection, sessionId, requestId)
        if (!active.add(key)) return null
        try {
            return action()
        } finally {
            active.remove(key)
        }
    }
}
