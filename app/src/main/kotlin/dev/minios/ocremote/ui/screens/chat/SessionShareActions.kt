package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.SessionShareRevision
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionShareResult
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class SessionShareTarget(
    val connection: ServerConnection,
    val configurationRevision: Long,
    val connectionRevision: Long,
    val sessionId: String,
    val sessionDirectory: String,
    val requestDirectory: String,
    val workspaceId: String?,
    val locationRevision: Long,
    val sourceRevision: SessionShareRevision? = null,
)

/** A conflicting URL-only ACK is still acknowledged, but cannot assert the session is currently shared. */
internal fun publishSessionShareResult(
    reducer: EventReducer,
    serverId: String,
    sessionId: String,
    result: SessionShareResult,
    sourceRevision: SessionShareRevision? = null,
) {
    val updated = when (result) {
        is SessionShareResult.Published -> result.session ?: run {
            sourceRevision?.takeIf { it.serverId == serverId && it.sessionId == sessionId }?.let {
                reducer.updateSessionShareIfUnchanged(it, Session.Share(result.url))
            }
            return
        }
        is SessionShareResult.Unpublished -> result.session
    }
    require(updated.id == sessionId) { "Unexpected session share identity" }
    reducer.upsertSession(serverId, updated)
}

/** Retained legacy compatibility controller; no app menu or ViewModel wires publication to it. */
internal class SessionShareActions(
    private val scope: CoroutineScope,
    private val target: () -> SessionShareTarget?,
    private val mutate: suspend (SessionShareTarget, Boolean, () -> Boolean) -> SessionShareResult,
    private val publish: (SessionShareTarget, SessionShareResult) -> Unit,
) {
    private var busy = false

    fun execute(unshare: Boolean, onResult: (SessionShareResult?) -> Unit) {
        if (busy) return
        val captured = target() ?: run { onResult(null); return }
        // Source writes conflict only with a URL-only local patch, not with the remote acknowledgement
        // itself. Configuration/connection/location changes still suppress the entire completion.
        fun current() = target()?.copy(sourceRevision = captured.sourceRevision) == captured
        busy = true
        scope.launch {
            try {
                val result = try {
                    if (!current()) throw CancellationException("Session share context changed")
                    val response = mutate(captured, unshare, ::current)
                    ensureActive()
                    if (!current()) return@launch
                    require(unshare == (response is SessionShareResult.Unpublished)) { "Unexpected session share result" }
                    val session = when (response) {
                        is SessionShareResult.Published -> response.session
                        is SessionShareResult.Unpublished -> response.session
                    }
                    require(session == null || session.id == captured.sessionId &&
                        session.directory == captured.sessionDirectory && session.workspaceId == captured.workspaceId) {
                        "Session share response belongs to another context"
                    }
                    publish(captured, response)
                    response
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("ChatViewModel", if (unshare) "Failed to unshare session" else "Failed to share session", e)
                    null
                }
                // Clipboard/UI failures must never be treated as a reason to replay the mutation.
                if (current()) onResult(result)
            } finally {
                busy = false
            }
        }
    }
}
