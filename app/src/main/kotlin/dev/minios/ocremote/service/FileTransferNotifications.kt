package dev.minios.ocremote.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.GlobalFileTransfer
import dev.minios.ocremote.domain.model.GlobalTransferStage
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase

/** The foreground service and notification regressions use this same Android builder. */
internal fun fileTransferNotification(context: Context, items: List<GlobalFileTransfer>): Notification {
    val active = items.filter { it.active }
    val current = active.firstOrNull { it.status == GlobalTransferStatus.RUNNING } ?: active.firstOrNull()
    val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
        .setAction(FileTransferService.ACTION_SHOW_FILE_TRANSFERS)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val summary = current?.let { item ->
        val size = buildString {
            append(Formatter.formatShortFileSize(context, item.file.bytes.coerceAtLeast(0)))
            item.file.total?.takeIf { it >= 0 }?.let { total ->
                append(" / "); append(Formatter.formatShortFileSize(context, total))
            }
        }
        val stage = context.getString(when {
            item.cancelRequested -> R.string.global_transfers_canceling
            item.pauseRequested -> R.string.global_transfers_pausing
            item.stage == GlobalTransferStage.SAVING -> R.string.transfer_saving
            item.status == GlobalTransferStatus.QUEUED -> R.string.global_transfers_queued
            item.file.phase == TransferPhase.PREPARING -> R.string.transfer_preparing
            item.file.kind == TransferKind.SAVE -> R.string.transfer_saving
            item.file.kind == TransferKind.UPLOAD -> R.string.transfer_uploading
            else -> R.string.transfer_downloading
        })
        "$size · $stage"
    } ?: context.getString(R.string.transfer_preparing)
    val builder = NotificationCompat.Builder(context, FileTransferService.CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(context.getString(R.string.global_transfers_notification_title, active.size))
        // Keep byte counts visible even when a long file name would consume the collapsed line.
        .setContentText(summary)
        .setStyle(NotificationCompat.BigTextStyle().bigText(
            current?.let { "${it.file.name}\n$summary" } ?: summary))
        .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
    val percent = current?.progressPercent
    builder.setProgress(100, percent ?: 0, percent == null)
    if (current != null) {
        if (current.canPause && !current.pauseRequested && !current.cancelRequested) {
            val pause = PendingIntent.getService(context, 0, Intent(context, FileTransferService::class.java)
                .setAction(FileTransferService.ACTION_PAUSE).setData(Uri.parse("ocremote-transfer-pause:${current.id}"))
                .putExtra(FileTransferService.EXTRA_TRANSFER_ID, current.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(0, context.getString(R.string.global_transfers_pause), pause)
        }
        val cancel = PendingIntent.getService(context, 0, Intent(context, FileTransferService::class.java)
            .setAction(FileTransferService.ACTION_CANCEL).setData(Uri.parse("ocremote-transfer:${current.id}"))
            .putExtra(FileTransferService.EXTRA_TRANSFER_ID, current.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        builder.addAction(0, context.getString(R.string.cancel), cancel)
    }
    return builder.build()
}
