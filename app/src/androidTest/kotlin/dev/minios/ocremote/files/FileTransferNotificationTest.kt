package dev.minios.ocremote.files

import android.app.Notification
import android.text.format.Formatter
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FileTransfer
import dev.minios.ocremote.domain.model.GlobalFileTransfer
import dev.minios.ocremote.domain.model.GlobalTransferStage
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase
import dev.minios.ocremote.service.fileTransferNotification
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Inspect the actual production Notification extras; no service or transfer is started. */
@RunWith(AndroidJUnit4::class)
class FileTransferNotificationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun knownLengthShowsBytesInCollapsedContentAndFileNameWhenExpanded() {
        val item = transfer(20_000_000, 80_000_000).copy(canPause = true)
        val notification = fileTransferNotification(context, listOf(item))

        assertTrue(content(notification).contains(bytes(20_000_000) + " / " + bytes(80_000_000)))
        assertTrue(content(notification).contains(context.getString(R.string.transfer_downloading)))
        assertTrue(expanded(notification).contains(item.file.name))
        assertTrue(expanded(notification).contains(content(notification)))
        assertEquals(25, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(100, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(listOf(context.getString(R.string.global_transfers_pause), context.getString(R.string.cancel)),
            notification.actions.orEmpty().map { it.title.toString() })
        assertNotNull(notification.contentIntent)
    }

    @Test fun unknownLengthRetainsReceivedByteCountAndAnIndeterminateBar() {
        val notification = fileTransferNotification(context, listOf(transfer(23_000_000, null)))

        assertTrue(content(notification).contains(bytes(23_000_000)))
        assertFalse(content(notification).contains(" / "))
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    @Test fun completeDownloadStillSavingDoesNotClaimDeterminateCompletion() {
        val item = transfer(79_000_000, 79_000_000).copy(
            durable = true, durableBytes = 79_000_000, localComplete = true, stage = GlobalTransferStage.SAVING)
        val notification = fileTransferNotification(context, listOf(item))

        assertTrue(content(notification).contains(bytes(79_000_000) + " / " + bytes(79_000_000)))
        assertTrue(content(notification).contains(context.getString(R.string.transfer_saving)))
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    @Test fun resumedTransferUsesCumulativeBytesInsteadOfRestartingItsCounter() {
        val item = transfer(65_000_000, 100_000_000).copy(
            attempt = 2, durable = true, durableBytes = 60_000_000)
        val notification = fileTransferNotification(context, listOf(item))

        assertTrue(content(notification).contains(bytes(65_000_000) + " / " + bytes(100_000_000)))
        assertEquals(65, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test fun runningTransferOwnsTheDisplayedProgressAheadOfQueuedItems() {
        val queued = transfer(0, null).copy(
            id = "queued", status = GlobalTransferStatus.QUEUED,
            file = FileTransfer("next.apk", TransferKind.DOWNLOAD))
        val running = transfer(40_000_000, 80_000_000)
        val notification = fileTransferNotification(context, listOf(queued, running))

        assertTrue(content(notification).contains(bytes(40_000_000) + " / " + bytes(80_000_000)))
        assertTrue(expanded(notification).contains(running.file.name))
        assertFalse(expanded(notification).contains(queued.file.name))
        assertEquals(50, notification.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    private fun transfer(bytes: Long, total: Long?) = GlobalFileTransfer(
        id = "notification-fixture", ownerId = "notification-fixture",
        file = FileTransfer("app-gms-debug-with-a-long-filename.apk", TransferKind.DOWNLOAD,
            phase = TransferPhase.RUNNING, bytes = bytes, total = total),
        status = GlobalTransferStatus.RUNNING,
    )

    private fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)
    private fun content(notification: Notification) =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
    private fun expanded(notification: Notification) =
        notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
}
