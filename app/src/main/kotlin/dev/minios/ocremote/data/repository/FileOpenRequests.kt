package dev.minios.ocremote.data.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class FileOpenAction { OPEN, SHARE, EDIT }
data class FileOpenRequest(val id: String, val action: FileOpenAction)

/** Process-only user intent. Screen visibility and navigation never retire an explicit request. */
internal class FileOpenRequests {
    private val pending = MutableStateFlow<List<FileOpenRequest>>(emptyList())
    val requests = pending.asStateFlow()
    @Synchronized fun request(id: String, action: FileOpenAction) {
        pending.value = pending.value.filterNot { it.id == id } + FileOpenRequest(id, action)
    }
    @Synchronized fun consume(request: FileOpenRequest): Boolean {
        if (request !in pending.value) return false
        pending.value = pending.value - request
        return true
    }
    suspend fun <T : Any> dispatch(
        request: FileOpenRequest,
        prepare: suspend () -> T?,
        resumed: () -> Boolean,
        launch: (T) -> Unit,
    ): Boolean {
        val prepared = prepare() ?: return false
        currentCoroutineContext().ensureActive()
        // No suspension between the lifecycle check, claim, and actual activity dispatch.
        if (!resumed() || !consume(request)) return false
        launch(prepared)
        return true
    }
}
