package dev.minios.ocremote.service

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

@AndroidEntryPoint
class PushMessagingService : FirebaseMessagingService() {
    @Inject lateinit var transport: PushTransport
    @Inject lateinit var alerts: PushAlerts

    override fun onNewToken(token: String) {
        // Retire stale keys locally; let durable work finish registration even if the
        // process is evicted immediately after this callback.
        PushRefreshWorker.enqueue(this)
        runBlocking { withTimeoutOrNull(5_000) { transport.tokenChanged(token) } }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // FCM already dispatches on a worker thread. Finish local work before it releases the process.
        try {
            runBlocking { withTimeoutOrNull(8_000) { transport.receive(message.data, alerts) } }
        } catch (e: Exception) {
            Log.e("PushMessaging", "Unable to process encrypted notification: ${e.javaClass.simpleName}")
        }
    }
}
