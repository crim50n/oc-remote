package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.FileTransfer
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Screen-local compatibility view. Only its collector dies with the VM; work is manager-owned. */
class GlobalDocumentTransferController(
    scope: CoroutineScope,
    private val manager: GlobalFileTransferManager,
    val ownerId: String,
) {
    private val _state = MutableStateFlow<FileTransfer?>(null)
    val state = _state.asStateFlow()
    init {
        scope.launch {
            manager.transfers.collect { transfers ->
                _state.value = transfers.lastOrNull { it.ownerId == ownerId }
                    ?.takeUnless { it.status == GlobalTransferStatus.CANCELED }?.file
            }
        }
    }
    fun retry() { latestId()?.let { manager.retry(it) } }
    fun cancel() { latestId()?.let(manager::cancel) }
    fun dismiss() { latestId()?.let(manager::dismiss) }
    private fun latestId() = manager.transfers.value.lastOrNull { it.ownerId == ownerId }?.id
}
