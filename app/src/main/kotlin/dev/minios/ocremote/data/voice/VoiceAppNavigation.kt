package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.DraftRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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

/** Only display metadata reaches Compose; project credentials stay in the action owner. */
internal data class VoiceAppDraft(
    val id: String,
    val serverId: String,
    val directory: String,
    val title: String,
    val submitting: Boolean = false,
    val attempted: Boolean = false,
    val failed: Boolean = false,
)

internal data class VoiceCreatedMessageNotice(
    val id: String,
    val serverId: String,
    val sessionId: String,
    val recovery: VoiceCreatedMessageRecovery,
)

/**
 * Call-independent bridge to NavGraph. The model never receives a NavController, route, URL,
 * credentials, or arbitrary intent. Commands are not replayed on Activity restart.
 */
@Singleton
class VoiceAppNavigation @Inject constructor(
    private val draftRepository: DraftRepository?,
) {
    constructor() : this(null)

    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val changes = MutableSharedFlow<VoiceAppOpenCommand>(extraBufferCapacity = 8)
    internal val commands = changes.asSharedFlow()
    private class DraftLease(
        val id: String,
        val valid: () -> Boolean,
        val submit: suspend (String, String?) -> Boolean,
        val dismissed: () -> Unit,
        val shown: CompletableDeferred<Boolean> = CompletableDeferred(),
    )
    private val draftLock = Any()
    private var draftLease: DraftLease? = null
    private val _draft = MutableStateFlow<VoiceAppDraft?>(null)
    internal val draft = _draft.asStateFlow()
    @Volatile private var foreground = false
    private val _createdMessageNotice = MutableStateFlow<VoiceCreatedMessageNotice?>(null)
    internal val createdMessageNotice = _createdMessageNotice.asStateFlow()

    /** Reuse the existing per-chat draft storage; no automatic resend or extra navigation path. */
    internal suspend fun retainCreatedMessage(
        serverId: String, sessionId: String, text: String, recovery: VoiceCreatedMessageRecovery,
    ): Boolean {
        require(serverId.isNotBlank() && sessionId.startsWith("ses_"))
        require(text.isNotBlank() && text.length <= VoiceDelegationProtocol.MAX_TEXT)
        val repository = draftRepository ?: return false
        return withContext(Dispatchers.Main.immediate) {
            val key = serverId + ":" + sessionId
            val previous = repository.getDraft(key) ?: Draft()
            val retained = if (previous.text == text) previous else previous.copy(
                text = listOf(previous.text, text).filter { it.isNotBlank() }.joinToString("\n\n"))
            repository.saveDraft(key, retained)
            _createdMessageNotice.value = VoiceCreatedMessageNotice(UUID.randomUUID().toString(),
                serverId, sessionId, recovery)
            true
        }
    }

    internal fun acknowledgeCreatedMessageNotice(id: String) {
        if (_createdMessageNotice.value?.id == id) _createdMessageNotice.value = null
    }

    internal fun setForeground(value: Boolean) {
        foreground = value
        if (!value) synchronized(draftLock) { draftLease?.shown?.complete(false) }
    }

    internal suspend fun showDraft(id: String, serverId: String, directory: String, title: String,
        valid: () -> Boolean, dismissed: () -> Unit = {},
        submit: suspend (String, String?) -> Boolean): Boolean {
        val lease = DraftLease(id, valid, submit, dismissed)
        synchronized(draftLock) {
            if (!foreground || !valid() || draftLease != null) return false
            draftLease = lease
            _draft.value = VoiceAppDraft(id, serverId, directory, title)
        }
        var accepted = false
        try {
            accepted = withTimeoutOrNull(5_000L) { lease.shown.await() } == true && foreground && valid()
            return accepted
        } finally { if (!accepted) dismissDraft(id) }
    }

    /** Called by the rendered native dialog after its first frame, not by the voice model. */
    internal fun draftShown(id: String) = synchronized(draftLock) {
        val lease = draftLease?.takeIf { it.id == id } ?: return@synchronized
        lease.shown.complete(foreground && lease.valid())
    }

    internal fun dismissDraft(id: String, notifyOwner: Boolean = true) = synchronized(draftLock) {
        if (draftLease?.id != id) return@synchronized
        draftLease?.shown?.complete(false)
        if (notifyOwner) draftLease?.dismissed?.invoke()
        draftLease = null
        _draft.value = null
    }

    /** Native button only; one attempt per visible draft, including uncertain/cancelled requests. */
    internal suspend fun submitDraft(id: String, title: String, text: String?) {
        val lease = synchronized(draftLock) {
            val active = draftLease?.takeIf { it.id == id } ?: return
            val state = _draft.value ?: return
            if (!foreground || !active.valid() || state.attempted) return
            _draft.value = state.copy(submitting = true, attempted = true, failed = false)
            active
        }
        var created = false
        try {
            created = lease.submit(title, text)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* The action ledger owns uncertainty; do not expose exception details. */ }
        finally {
            synchronized(draftLock) {
                if (draftLease === lease) {
                    if (created) { draftLease = null; _draft.value = null }
                    else _draft.value = _draft.value?.copy(submitting = false, failed = true)
                }
            }
        }
    }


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
