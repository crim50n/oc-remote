package dev.minios.ocremote.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.GlobalFileTransferManager
import dev.minios.ocremote.domain.model.TransferFailure
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import javax.inject.Inject

/** Independent of SSE. Non-sticky: process death never silently resumes/reissues a transfer. */
@AndroidEntryPoint
class FileTransferService : Service() {
    @Inject lateinit var manager: GlobalFileTransferManager
    @Inject lateinit var foreground: FileTransferForeground
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stoppedNormally = false
    private var latestStartId = 0
    private var observer: Job? = null
    private val owner = java.util.UUID.randomUUID().toString()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.global_transfers_channel), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        stoppedNormally = false
        val id = intent?.getStringExtra(EXTRA_TRANSFER_ID)
        try {
            startForeground(NOTIFICATION_ID, fileTransferNotification(this, manager.transfers.value))
            when (intent?.action) {
                ACTION_CANCEL -> id?.let(manager::cancel)
                ACTION_PAUSE -> id?.let { manager.pause(it) }
                else -> id?.let { foreground.ready(it, owner) }
            }
            if (observer?.isActive != true) observer = scope.launch {
                manager.transfers.collect { items ->
                    if (items.any { it.active }) {
                        try {
                            val notifications = getSystemService(NotificationManager::class.java)
                            if (notifications.areNotificationsEnabled()) notifications.notify(NOTIFICATION_ID, fileTransferNotification(this@FileTransferService, items))
                        }
                        catch (e: Exception) {
                            // Notification permission/channel denial must not cancel legally admitted
                            // foreground work or prevent its in-app progress from remaining available.
                            Log.e("FileTransferService", "Could not update transfer notification", IllegalStateException(e.javaClass.simpleName))
                        }
                    } else {
                        val observingJob = currentCoroutineContext()[Job]
                        // Serialize retirement with queue admissions. A newer start can never lose its
                        // active item between this check and stopSelfResult; late starts acknowledge again.
                        manager.stopIfIdle {
                            if (stopSelfResult(latestStartId)) {
                                stoppedNormally = true
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                observingJob?.cancel()
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            id?.let { foreground.rejected(it, e) }
            manager.failActive(TransferFailure.START_REJECTED)
            // Cancellation completes stream close/partial cleanup before the idle observer retires us.
            if (observer?.isActive != true) observer = scope.launch {
                manager.transfers.collect { manager.stopIfIdle { stoppedNormally = true; stopSelf() } }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        manager.failActive(TransferFailure.TIME_LIMIT)
        // Android requires prompt stop after timeout; non-cancellable operation cleanup continues in
        // the process-owned manager. Its terminal failure is published after streams have closed.
        stoppedNormally = true
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!stoppedNormally) manager.fail(foreground.ownedBy(owner), TransferFailure.SERVICE_STOPPED)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_SHOW_FILE_TRANSFERS = "dev.minios.ocremote.SHOW_FILE_TRANSFERS"
        const val EXTRA_TRANSFER_ID = "transfer_id"
        internal const val ACTION_CANCEL = "dev.minios.ocremote.CANCEL_TRANSFER"
        internal const val ACTION_PAUSE = "dev.minios.ocremote.PAUSE_TRANSFER"
        internal const val CHANNEL = "global_file_transfers"
        private const val NOTIFICATION_ID = 8103
    }
}
