package dev.minios.ocremote.service

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.data.voice.VoiceCallRuntime
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/**
 * Independent microphone FGS, not the SSE/dataSync service. A service intent never creates a call.
 * Promotion is allowed only for an already admitted, in-process foreground Start.
 */
@AndroidEntryPoint
class VoiceCallService : Service() {
    @Inject lateinit var runtime: VoiceCallRuntime
    @Inject lateinit var foreground: AndroidVoiceCallForeground
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val owner = UUID.randomUUID().toString()
    private var callId: String? = null
    private var latestStartId = 0
    private var observation: Job? = null
    private var permissionWatch: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeRenewedAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        VoiceCallNotifications.createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val id = intent?.getStringExtra(VoiceCallNotifications.EXTRA_CALL_ID)
        when (intent?.action) {
            ACTION_START -> {
                val call = runtime.state.value?.takeIf {
                    it.id == id && runtime.isCurrent(it.id) && foreground.accepts(it.id)
                }
                if (call == null) {
                    stopIfUnowned(startId)
                    return START_NOT_STICKY
                }
                try {
                    check(microphoneAllowed() && notificationAllowed())
                    ServiceCompat.startForeground(
                        this,
                        VoiceCallNotifications.NOTIFICATION_ID,
                        VoiceCallNotifications.build(this, call),
                        if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
                    )
                    callId = call.id
                    acquireWakeLock()
                    check(foreground.ready(call.id, owner))
                    observe()
                } catch (error: Exception) {
                    Log.e("VoiceCallService", "Microphone foreground service rejected", IllegalStateException(error.javaClass.simpleName))
                    if (foreground.ownedBy(call.id, owner)) runtime.serviceStopped(call.id)
                    else foreground.rejected(call.id)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    releaseWakeLock()
                    stopSelfResult(startId)
                }
            }
            ACTION_END -> {
                if (id != null && id == callId && foreground.ownedBy(id, owner)) runtime.end(id)
                else stopIfUnowned(startId)
            }
            ACTION_MUTE -> {
                if (id != null && id == callId && foreground.ownedBy(id, owner) &&
                    intent.hasExtra(VoiceCallNotifications.EXTRA_EXPECTED_MUTED)) {
                    runtime.toggleMute(id, intent.getBooleanExtra(VoiceCallNotifications.EXTRA_EXPECTED_MUTED, false))
                } else stopIfUnowned(startId)
            }
            // No sticky restart, boot receiver, push or cold notification can reopen the microphone.
            else -> stopIfUnowned(startId)
        }
        return START_NOT_STICKY
    }

    private fun observe() {
        if (observation?.isActive != true) observation = scope.launch {
            runtime.state.collect { state ->
                val id = callId
                if (state != null && state.id == id && foreground.ownedBy(state.id, owner)) {
                    try {
                        getSystemService(NotificationManager::class.java).notify(
                            VoiceCallNotifications.NOTIFICATION_ID, VoiceCallNotifications.build(this@VoiceCallService, state),
                        )
                    } catch (error: Exception) {
                        Log.e("VoiceCallService", "Voice notification update failed", IllegalStateException(error.javaClass.simpleName))
                        runtime.serviceStopped(state.id)
                    }
                } else if (state == null) {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(latestStartId)
                }
            }
        }
        if (permissionWatch?.isActive != true) permissionWatch = scope.launch {
            while (true) {
                delay(1_000)
                val id = callId ?: continue
                if (!foreground.ownedBy(id, owner)) continue
                if (!microphoneAllowed()) {
                    // Persist an actionable failure category, not audio, credentials or call IDs.
                    Log.e("VoiceCallService", "Unexpected call stop: microphone_permission_lost")
                    runtime.serviceStopped(id)
                } else if (!notificationAllowed()) {
                    Log.e("VoiceCallService", "Unexpected call stop: notifications_unavailable")
                    runtime.serviceStopped(id)
                }
                // Partial (CPU-only) wake lock: screen remains free to turn off normally.
                else if (SystemClock.elapsedRealtime() - wakeRenewedAt >= WAKE_RENEW_MS) {
                    try {
                        acquireWakeLock()
                    } catch (error: Exception) {
                        Log.e("VoiceCallService", "Voice CPU lease failed", IllegalStateException(error.javaClass.simpleName))
                        runtime.serviceStopped(id)
                    }
                }
            }
        }
    }

    private fun stopIfUnowned(startId: Int) {
        val id = callId
        if (id == null || !foreground.ownedBy(id, owner)) stopSelfResult(startId)
    }

    private fun microphoneAllowed() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun notificationAllowed(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(VoiceCallNotifications.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    @Suppress("WakelockTimeout")
    private fun acquireWakeLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:voice-call").also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
        lock.acquire(WAKE_TIMEOUT_MS)
        wakeRenewedAt = SystemClock.elapsedRealtime()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (callId?.let(runtime::isCurrent) == true)
            Log.e("VoiceCallService", "Unexpected call stop: microphone_fgs_timeout")
        callId?.let(runtime::serviceStopped)
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        val owned = callId?.takeIf { foreground.ownedBy(it, owner) }
        if (owned?.let(runtime::isCurrent) == true)
            Log.e("VoiceCallService", "Unexpected call stop: foreground_service_destroyed")
        owned?.let(runtime::serviceStopped)
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val ACTION_START = "dev.minios.ocremote.START_VOICE_CALL"
        internal const val ACTION_END = "dev.minios.ocremote.END_VOICE_CALL"
        internal const val ACTION_MUTE = "dev.minios.ocremote.MUTE_VOICE_CALL"
        private const val WAKE_TIMEOUT_MS = 10 * 60 * 1_000L
        private const val WAKE_RENEW_MS = 5 * 60 * 1_000L
    }
}
