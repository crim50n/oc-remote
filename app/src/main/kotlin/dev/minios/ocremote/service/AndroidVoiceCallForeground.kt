package dev.minios.ocremote.service

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.voice.VoiceCallForeground
import dev.minios.ocremote.data.voice.VoiceCallStartFailure
import kotlinx.coroutines.CompletableDeferred
import javax.inject.Inject
import javax.inject.Singleton

/** Process-local acknowledgement only. No pending call is persisted or reconstructed by a service. */
@Singleton
class AndroidVoiceCallForeground @Inject constructor(
    @ApplicationContext private val context: Context,
) : VoiceCallForeground {
    private data class Pending(val id: String, val ready: CompletableDeferred<Unit>, var owner: String? = null)
    private var pending: Pending? = null

    @Synchronized
    override fun start(id: String) {
        if (pending != null) throw VoiceCallStartFailure(VoiceCallStartFailure.Reason.ALREADY_ACTIVE)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw VoiceCallStartFailure(VoiceCallStartFailure.Reason.MICROPHONE_PERMISSION)
        VoiceCallNotifications.createChannel(context)
        val notifications = context.getSystemService(NotificationManager::class.java)
        // A call without visible End/Mute controls would violate this feature's explicit contract.
        if (!notifications.areNotificationsEnabled() ||
            notifications.getNotificationChannel(VoiceCallNotifications.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
            throw VoiceCallStartFailure(VoiceCallStartFailure.Reason.NOTIFICATION_UNAVAILABLE)
        val entry = Pending(id, CompletableDeferred())
        pending = entry
        try {
            // Must be invoked by the accepted foreground Start, not boot/push/background settings.
            ContextCompat.startForegroundService(context, VoiceCallNotifications.serviceIntent(context, id, VoiceCallService.ACTION_START))
        } catch (error: Exception) {
            pending = null
            throw VoiceCallStartFailure(VoiceCallStartFailure.Reason.FOREGROUND_REJECTED)
        }
    }

    override suspend fun awaitReady(id: String) {
        val deferred = synchronized(this) { pending?.takeIf { it.id == id }?.ready }
            ?: throw VoiceCallStartFailure(VoiceCallStartFailure.Reason.FOREGROUND_REJECTED)
        deferred.await()
    }

    @Synchronized
    internal fun ready(id: String, owner: String): Boolean {
        val entry = pending?.takeIf { it.id == id } ?: return false
        if (entry.owner != null && entry.owner != owner) return false
        entry.owner = owner
        entry.ready.complete(Unit)
        return true
    }

    @Synchronized
    internal fun rejected(id: String) {
        pending?.takeIf { it.id == id }?.ready?.completeExceptionally(
            VoiceCallStartFailure(VoiceCallStartFailure.Reason.FOREGROUND_REJECTED),
        )
    }

    @Synchronized
    internal fun accepts(id: String): Boolean = pending?.id == id

    @Synchronized
    internal fun ownedBy(id: String, owner: String): Boolean = pending?.let { it.id == id && it.owner == owner } == true

    @Synchronized
    override fun finished(id: String) {
        if (pending?.id != id) return
        pending = null
        // The service observes the runtime's null state and uses stopSelfResult(startId).
        // stopService here could race a newer explicit Start and destroy that call's service.
    }
}
