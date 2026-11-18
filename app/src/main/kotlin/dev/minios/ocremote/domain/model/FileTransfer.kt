package dev.minios.ocremote.domain.model

enum class TransferKind { DOWNLOAD, UPLOAD, EXPORT, SAVE }
enum class TransferPhase { PREPARING, RUNNING, COMPLETED, FAILED }

data class FileTransfer(
    val name: String,
    val kind: TransferKind,
    val phase: TransferPhase = TransferPhase.PREPARING,
    val bytes: Long = 0,
    val total: Long? = null,
    val uri: String? = null,
    val mime: String? = null,
) {
    val active: Boolean get() = phase == TransferPhase.PREPARING || phase == TransferPhase.RUNNING
    val percent: Int? get() = total?.takeIf { it > 0 }?.let {
        (bytes.toDouble() / it * 100).toInt().coerceIn(0, 100)
    }
}
