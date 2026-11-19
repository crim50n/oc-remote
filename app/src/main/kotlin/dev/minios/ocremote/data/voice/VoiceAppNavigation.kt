package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

internal data class VoiceAppOpenCommand(
    val id: String,
    val serverId: String,
    val sessionId: String,
    // Only populated after a fresh authenticated server-side root-session check.
    val verifiedRemoteRoot: Boolean = false,
)

/**
 * Call-independent bridge to NavGraph. The model never receives a NavController, route, URL,
 * credentials, or arbitrary intent. Commands are not replayed on Activity restart.
 */
@Singleton
class VoiceAppNavigation @Inject constructor() {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val changes = MutableSharedFlow<VoiceAppOpenCommand>(extraBufferCapacity = 8)
    internal val commands = changes.asSharedFlow()

    internal suspend fun open(serverId: String, sessionId: String, verifiedRemoteRoot: Boolean = false): Boolean? {
        require(serverId.isNotBlank() && sessionId.startsWith("ses_"))
        val command = VoiceAppOpenCommand(UUID.randomUUID().toString(), serverId, sessionId,
            verifiedRemoteRoot)
        val reply = CompletableDeferred<Boolean>()
        pending[command.id] = reply
        try {
            if (!changes.tryEmit(command)) return false
            // Null means no acknowledgement. Never claim navigation succeeded or silently retry.
            return withTimeoutOrNull(5_000) { reply.await() }
        } finally {
            pending.remove(command.id)
        }
    }

    internal fun isPending(id: String): Boolean = pending.containsKey(id)

    internal fun acknowledge(id: String, succeeded: Boolean) {
        pending[id]?.complete(succeeded)
    }
}
