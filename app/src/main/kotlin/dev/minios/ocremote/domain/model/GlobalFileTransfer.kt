package dev.minios.ocremote.domain.model

enum class GlobalTransferStatus { QUEUED, RUNNING, COMPLETED, FAILED, CANCELED, PAUSED, INTERRUPTED, RESTART_REQUIRED }
enum class TransferFailure { START_REJECTED, SERVICE_STOPPED, TIME_LIMIT, CONNECTION_CHANGED, IO, REPRESENTATION_CHANGED, DESTINATION_REQUIRED, STORAGE_LIMIT, CACHE_LIMIT }
enum class GlobalTransferStage { TRANSFERRING, SAVING }

/** Public presentation contains no connection, credentials or retained operation callbacks. */
data class GlobalFileTransfer(
    val id: String,
    val ownerId: String,
    val file: FileTransfer,
    val status: GlobalTransferStatus = GlobalTransferStatus.QUEUED,
    val attempt: Int = 1,
    val failure: TransferFailure? = null,
    val requiresDestination: Boolean = false,
    val canRetry: Boolean = false,
    val cancelRequested: Boolean = false,
    val pauseRequested: Boolean = false,
    val durable: Boolean = false,
    val durableBytes: Long = 0,
    val canPause: Boolean = false,
    val canResume: Boolean = false,
    val canRestart: Boolean = false,
    val localComplete: Boolean = false,
    val remoteMutationUncertain: Boolean = false,
    val stage: GlobalTransferStage = GlobalTransferStage.TRANSFERRING,
    val cleanupIncomplete: Boolean = false,
    val editorOnly: Boolean = false,
) {
    val active: Boolean get() = status == GlobalTransferStatus.QUEUED || status == GlobalTransferStatus.RUNNING
    // Receiving all bytes does not finish the subsequent local save.
    val progressPercent: Int? get() = if (active && stage == GlobalTransferStage.SAVING) null else file.percent
}
