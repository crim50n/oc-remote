package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Only the app UI can confirm an actionable voice tool; the model cannot invoke accept(). */
internal data class VoiceApprovalRequest(
    val id: String,
    val serverId: String,
    val sessionId: String,
    val requestId: String,
    val operation: String,
    val details: String,
)

/** Activity-owned confirmation surface. No notifications, background approvals or auto-accept. */
@Singleton
class VoiceUserApproval @Inject constructor() {
    private val lock = Mutex()
    private val _pending = MutableStateFlow<VoiceApprovalRequest?>(null)
    internal val pending = _pending.asStateFlow()
    private var active: CompletableDeferred<Boolean>? = null
    @Volatile private var foreground = false

    fun setForeground(isForeground: Boolean) {
        foreground = isForeground
        if (!isForeground) rejectCurrent()
    }

    internal suspend fun request(serverId: String, sessionId: String, requestId: String,
        operation: String, details: String, valid: () -> Boolean): Boolean {
        if (!foreground || !valid()) return false
        val nonce = UUID.randomUUID().toString()
        val pendingReply = CompletableDeferred<Boolean>()
        val installed = lock.withLock {
            if (!foreground || _pending.value != null || !valid()) false else {
                active = pendingReply
                _pending.value = VoiceApprovalRequest(nonce, serverId, sessionId,
                    requestId, operation, details.take(1000))
                true
            }
        }
        if (!installed) return false
        return try {
            withTimeoutOrNull(25_000) { pendingReply.await() } == true &&
                foreground && valid()
        } finally {
            lock.withLock {
                if (_pending.value?.id == nonce) {
                    _pending.value = null
                    active = null
                }
            }
        }
    }

    /** Called only from the visible Compose confirmation dialog on the active Activity. */
    internal fun complete(id: String, confirmed: Boolean) {
        if (!foreground || _pending.value?.id != id) return
        active?.complete(confirmed)
    }

    private fun rejectCurrent() {
        active?.complete(false)
    }
}
