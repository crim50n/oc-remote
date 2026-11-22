package dev.minios.ocremote.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallPhase
import dev.minios.ocremote.data.voice.VoiceCallSnapshot

/** Notification intents carry an opaque process-local call UUID only, never auth or a saved call. */
internal object VoiceCallNotifications {
    const val CHANNEL = "voice_calls"
    const val NOTIFICATION_ID = 8104
    const val EXTRA_CALL_ID = "voice_call_id"
    const val EXTRA_EXPECTED_MUTED = "voice_call_expected_muted"
    const val ACTION_OPEN = "dev.minios.ocremote.OPEN_ACTIVE_VOICE_CALL"

    fun createChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.voice_control), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    fun serviceIntent(context: Context, id: String, action: String): Intent =
        Intent(context, VoiceCallService::class.java)
            .setAction(action)
            .setData(identity(id, action))
            .putExtra(EXTRA_CALL_ID, id)

    fun openIntent(context: Context, id: String): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN)
            .setData(identity(id, ACTION_OPEN))
            .putExtra(EXTRA_CALL_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun build(context: Context, call: VoiceCallSnapshot): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(context, 0, openIntent(context, call.id), flags)
        val end = PendingIntent.getService(context, 0, serviceIntent(context, call.id, VoiceCallService.ACTION_END), flags)
        val text = when (call.status.phase) {
            VoiceCallPhase.CONNECTING -> R.string.voice_connecting
            VoiceCallPhase.STOPPING -> R.string.voice_stopping
            VoiceCallPhase.ACTIVE -> when {
                call.status.muted -> R.string.voice_muted
                call.status.standby -> R.string.voice_standby_short
                else -> R.string.voice_active
            }
        }
        val avatarDrawable = requireNotNull(ContextCompat.getDrawable(context, R.drawable.ic_voice_call_avatar))
        val avatarSize = (48 * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val avatar = Bitmap.createBitmap(avatarSize, avatarSize, Bitmap.Config.ARGB_8888)
        avatarDrawable.setBounds(0, 0, avatarSize, avatarSize)
        avatarDrawable.draw(Canvas(avatar))
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_voice_call_notification)
            .setLargeIcon(avatar)
            .setContentTitle(context.getString(R.string.voice_control))
            .setContentText(context.getString(text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (call.status.phase != VoiceCallPhase.STOPPING) {
            // Android/OEM decides the final call-card/lock-screen appearance, not this application.
            builder.setStyle(NotificationCompat.CallStyle.forOngoingCall(
                Person.Builder()
                    .setName(context.getString(R.string.voice_control))
                    .setIcon(IconCompat.createWithBitmap(avatar))
                    .setImportant(true)
                    .build(),
                end,
            ))
        }
        if (call.status.phase == VoiceCallPhase.ACTIVE) {
            val intent = serviceIntent(context, call.id, VoiceCallService.ACTION_MUTE)
                .setData(identity(call.id, "${VoiceCallService.ACTION_MUTE}/${call.status.muted}"))
                .putExtra(EXTRA_EXPECTED_MUTED, call.status.muted)
            val mute = PendingIntent.getService(context, 0, intent, flags)
            builder.addAction(
                if (call.status.muted) android.R.drawable.ic_lock_silent_mode_off else android.R.drawable.ic_lock_silent_mode,
                context.getString(if (call.status.muted) R.string.voice_unmute else R.string.voice_mute),
                mute,
            )
        }
        return builder.build()
    }

    private fun identity(id: String, action: String): Uri = Uri.Builder()
        .scheme("ocremote-voice").authority("call").appendPath(id).appendPath(action).build()
}
