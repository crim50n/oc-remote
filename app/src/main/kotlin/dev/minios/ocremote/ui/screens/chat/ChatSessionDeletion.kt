package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ChatSessionDeleteTarget(
    val serverId: String,
    val session: Session,
    val connection: ServerConnectionSnapshot,
    val locationRevision: Long,
    val directory: String?,
) {
    // Titles, work status and other metadata may change while the prompt is open.
    fun matches(other: ChatSessionDeleteTarget?): Boolean = other != null &&
        serverId == other.serverId && session.id == other.session.id && session.time.created == other.session.time.created &&
        session.projectId == other.session.projectId && session.parentId == other.session.parentId &&
        session.workspaceId == other.session.workspaceId && directory == other.directory &&
        connection == other.connection && locationRevision == other.locationRevision
}

internal class ChatSessionDeleteConfirmation(val target: ChatSessionDeleteTarget)

internal data class ChatSessionDeletionState(
    val confirmation: ChatSessionDeleteConfirmation? = null,
    val deleting: Boolean = false,
    val failed: Boolean = false,
    val deleted: Boolean = false,
)

/** One ViewModel's delete flow; a rendered confirmation is valid only for its captured target. */
internal class ChatSessionDeletion(
    private val scope: CoroutineScope,
    private val currentTarget: () -> ChatSessionDeleteTarget?,
    private val delete: suspend (ChatSessionDeleteTarget, current: () -> Boolean) -> Boolean,
    private val applySuccess: suspend (ChatSessionDeleteTarget) -> Boolean,
) {
    private val _state = MutableStateFlow(ChatSessionDeletionState())
    val state = _state.asStateFlow()

    fun request(): Boolean {
        if (_state.value.confirmation != null || _state.value.deleted) return true
        val target = currentTarget() ?: return false
        _state.value = ChatSessionDeletionState(confirmation = ChatSessionDeleteConfirmation(target))
        return true
    }

    fun dismiss(confirmation: ChatSessionDeleteConfirmation) {
        val current = _state.value
        if (current.confirmation === confirmation && !current.deleting) _state.value = ChatSessionDeletionState()
    }

    fun confirm(confirmation: ChatSessionDeleteConfirmation, isCurrentEntry: () -> Boolean) {
        val current = _state.value
        if (current.confirmation !== confirmation || current.deleting || !isCurrentEntry()) return
        val target = confirmation.target
        fun mayDispatch() = isCurrentEntry() && target.matches(currentTarget())
        if (!mayDispatch()) {
            _state.value = current.copy(failed = true)
            return
        }
        // Rotate the confirmation token on failure. A click queued for the first
        // button must not silently become a retry after a fast server rejection.
        val retry = ChatSessionDeletionState(confirmation = ChatSessionDeleteConfirmation(target), failed = true)
        _state.value = current.copy(deleting = true, failed = false)
        scope.launch {
            val success = try {
                // A dispatched DELETE cannot be undone by leaving this chat. Apply its bounded
                // response to the old session even if the originating entry has been popped.
                withContext(NonCancellable) {
                    mayDispatch() && delete(target, ::mayDispatch) && applySuccess(target)
                }
            } catch (e: CancellationException) {
                _state.value = current
                throw e
            } catch (e: Exception) {
                Log.e("ChatSessionDeletion", "Unable to delete the session", e)
                false
            }
            _state.value = if (success) ChatSessionDeletionState(deleted = true) else retry
        }
    }
}
