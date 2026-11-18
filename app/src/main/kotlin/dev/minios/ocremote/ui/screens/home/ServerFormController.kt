package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class ServerFormSaveStatus { IDLE, SAVING, ERROR, SUCCESS }

data class ServerFormValues(
    val name: String,
    val url: String,
    val username: String,
    val password: String,
    val autoConnect: Boolean,
)

data class ServerFormTicket(val attempt: Long, val generation: Long, val serverId: String?)

data class ServerFormState(
    val generation: Long = 0,
    val visible: Boolean = false,
    val editingServer: ServerConfig? = null,
    val saveStatus: ServerFormSaveStatus = ServerFormSaveStatus.IDLE,
    val pending: ServerFormTicket? = null,
) {
    // A dismissed request can still be persisting. A new form waits for it rather than racing it.
    val isSaving: Boolean get() = pending != null
}

/** UI-dispatcher owned. Persistence inputs and target are captured before launching any coroutine. */
class ServerFormController(
    private val scope: CoroutineScope,
    private val persist: suspend (ServerConfig?, ServerFormValues) -> Unit,
    private val logFailure: (Exception) -> Unit,
) {
    private val _state = MutableStateFlow(ServerFormState())
    val state = _state.asStateFlow()
    private var nextAttempt = 0L

    fun open(server: ServerConfig? = null) {
        _state.value = _state.value.copy(generation = _state.value.generation + 1,
            visible = true, editingServer = server, saveStatus = ServerFormSaveStatus.IDLE)
    }

    fun close(generation: Long = _state.value.generation) {
        val state = _state.value
        if (state.generation != generation) return
        _state.value = state.copy(generation = state.generation + 1, visible = false,
            editingServer = null, saveStatus = ServerFormSaveStatus.IDLE)
    }

    fun submit(generation: Long, values: ServerFormValues) {
        val state = _state.value
        if (!state.visible || generation != state.generation || state.isSaving) return
        val edited = state.editingServer
        val ticket = ServerFormTicket(++nextAttempt, generation, edited?.id)
        _state.value = state.copy(saveStatus = ServerFormSaveStatus.SAVING, pending = ticket)
        scope.launch {
            try {
                persist(edited, values)
                ensureActive()
                finish(ticket, edited, success = true)
            } catch (e: CancellationException) {
                finish(ticket, edited, success = false)
                throw e
            } catch (e: Exception) {
                logFailure(e)
                finish(ticket, edited, success = false)
            }
        }
    }

    private fun finish(ticket: ServerFormTicket, edited: ServerConfig?, success: Boolean) {
        val state = _state.value
        if (state.pending != ticket) return
        val exactForm = state.visible && state.generation == ticket.generation && state.editingServer == edited
        _state.value = if (exactForm) state.copy(
            pending = null,
            visible = !success,
            editingServer = if (success) null else state.editingServer,
            saveStatus = if (success) ServerFormSaveStatus.SUCCESS else ServerFormSaveStatus.ERROR,
        ) else state.copy(pending = null)
    }
}
