package dev.minios.ocremote.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dagger.hilt.android.EntryPointAccessors
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.service.VoiceCallNotifications
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Real microphone FGS, AudioRecord and audio focus. No provider/key, inference or audio export. */
@RunWith(AndroidJUnit4::class)
@androidx.test.filters.SdkSuppress(minSdkVersion = 34)
class VoiceBackgroundCallTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).use {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
    }
    private suspend fun waitUntil(stage: String, predicate: suspend () -> Boolean) {
        val reached = withTimeoutOrNull(15_000) {
            while (!predicate()) delay(50)
            true
        }
        assertTrue("Timed out waiting for $stage", reached == true)
    }

    @Test fun realMicrophoneServiceSurvivesStoppedUiRecreationAndScreenOffAndNotificationEndsIt(): Unit = runBlocking {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        shell("input keyevent 224")
        shell("wm dismiss-keyguard")
        val runtime = EntryPointAccessors.fromApplication(context, VoiceBackgroundTestAccess::class.java).voiceCallRuntime()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val status = MutableStateFlow(VoiceCallStatus())
        val samples = AtomicLong()
        val released = AtomicBoolean()
        val ready = CompletableDeferred<Unit>()
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        fun notification(): Notification? = notifications.activeNotifications.singleOrNull {
            // Completed downloads can have the same numeric notification ID under a file tag.
            it.id == VoiceCallNotifications.NOTIFICATION_ID && it.tag == null &&
                it.notification.channelId == VoiceCallNotifications.CHANNEL
        }?.notification
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val collidingTag = "voice-test-tagged-download"
        var work: Deferred<Unit>? = null
        var callId: String? = null
        try {
            scenario.moveToState(Lifecycle.State.RESUMED)
            withContext(Dispatchers.Main.immediate) { check(runtime.state.value == null) }
            notifications.createNotificationChannel(
                NotificationChannel(collidingTag, "Voice test fixture", NotificationManager.IMPORTANCE_LOW),
            )
            notifications.notify(collidingTag, VoiceCallNotifications.NOTIFICATION_ID,
                Notification.Builder(context, collidingTag).setSmallIcon(android.R.drawable.stat_sys_download_done).build())
            waitUntil("the tagged download fixture") {
                notifications.activeNotifications.any { it.tag == collidingTag }
            }
            work = scope.async {
                runtime.run(VoiceSessionLaunch("fixture", "fixture-session", "/fixture", null, 1, 0,
                    sessionCreatedAt = 1, sessionProjectId = "fixture"), status, {}, { muted ->
                    status.value = VoiceCallStatus(VoiceCallPhase.ACTIVE, muted)
                    muted
                }) { current ->
                    val focus = VoiceAudioFocus(context, VoiceAudioRouteControl(), current) {
                        runtime.state.value?.id?.let(runtime::end)
                    }
                    try {
                        focus.acquire(false)
                        focus.awaitInitialRoute()
                        withContext(Dispatchers.IO) {
                            val size = maxOf(4096, AudioRecord.getMinBufferSize(16000,
                                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))
                            val record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
                            try {
                                check(record.state == AudioRecord.STATE_INITIALIZED)
                                record.startRecording()
                                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                                status.value = VoiceCallStatus(VoiceCallPhase.ACTIVE)
                                ready.complete(Unit)
                                val buffer = ShortArray(800)
                                while (isActive && current()) {
                                    val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                                    check(count >= 0) { "AudioRecord stopped: $count" }
                                    samples.addAndGet(count.toLong())
                                    buffer.fill(0)
                                    delay(10)
                                }
                            } finally {
                                try { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
                                finally { record.release(); released.set(true) }
                            }
                        }
                    } finally { focus.close() }
                }
            }
            work!!.invokeOnCompletion { failure -> if (failure != null) ready.completeExceptionally(failure) }
            withTimeout(15_000) { ready.await() }
            waitUntil("first microphone samples") { samples.get() >= 1600 }
            waitUntil("the voice call notification") { notification() != null }
            callId = runtime.state.value!!.id
            suspend fun stillCapturing(stage: String) {
                val before = samples.get()
                delay(1200)
                withContext(Dispatchers.Main.immediate) {
                    assertTrue(stage, runtime.isAdmitted(callId!!))
                    assertTrue(stage, runtime.hasForegroundLease)
                }
                assertTrue("$stage: actual AudioRecord reads must continue", samples.get() > before + 1600)
                assertFalse(stage, released.get())
                assertNotNull(stage, notification())
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            stillCapturing("Activity ON_STOP")
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.recreate()
            lateinit var recreatedActivity: MainActivity
            scenario.onActivity { recreatedActivity = it }
            // ActivityScenario.state cannot represent the transient AndroidX RESTARTED stage.
            suspend fun activityAt(stage: Stage) = withContext(Dispatchers.Main.immediate) {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage).any { it === recreatedActivity }
            }
            stillCapturing("Activity recreation")
            shell("input keyevent 3")
            waitUntil("Home") { activityAt(Stage.STOPPED) }
            stillCapturing("Home / another window")
            shell("input keyevent 223")
            waitUntil("screen off") { !power.isInteractive }
            stillCapturing("screen off")
            shell("input keyevent 224")
            shell("wm dismiss-keyguard")
            waitUntil("screen unlock") { power.isInteractive }
            stillCapturing("screen unlock")
            // Return through the actual call notification PendingIntent, not the launcher.
            // The process-owned call and its target must remain identical.
            val originalCall = runtime.state.value!!.id
            // SystemUI grants user-initiated background launch rights when a real
            // notification is tapped. Instrumentation has no such privilege by default,
            // so explicitly model that sender privilege without changing app behavior.
            val options = if (Build.VERSION.SDK_INT >= 34)
                android.app.ActivityOptions.makeBasic().apply {
                    setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                }.toBundle() else null
            notification()!!.contentIntent.send(context, 0, null, null, null, null, options)
            waitUntil("return through the call notification") { activityAt(Stage.RESUMED) }
            assertEquals("Notification returned to the same call", originalCall, runtime.state.value!!.id)
            stillCapturing("return through notification")

            // Re-entering through the same ongoing notification a second time should neither
            // create new media nor release the original microphone foreground service.
            shell("input keyevent 3")
            waitUntil("second Home") { activityAt(Stage.STOPPED) }
            stillCapturing("second Home before notification")
            notification()!!.contentIntent.send(context, 0, null, null, null, null, options)
            waitUntil("second notification entry") { activityAt(Stage.RESUMED) }
            assertEquals("Repeated notification retained call identity", originalCall, runtime.state.value!!.id)
            stillCapturing("second notification entry")

            val muteLabel = context.getString(R.string.voice_mute)
            val mute = notification()!!.actions.single { it.title.toString() == muteLabel }.actionIntent
            mute.send()
            waitUntil("notification mute") { runtime.state.value?.status?.muted == true }
            mute.send() // A stale notification action must not accidentally unmute.
            delay(200)
            assertTrue(runtime.state.value!!.status.muted)
            val unmuteLabel = context.getString(R.string.voice_unmute)
            waitUntil("notification Unmute action") {
                notification()?.actions?.any { it.title.toString() == unmuteLabel } == true
            }
            val end = notification()!!.actions.filter { it.title.toString() != unmuteLabel }.single().actionIntent
            end.send()
            waitUntil("call release and notification removal") {
                runtime.state.value == null && released.get() && notification() == null
            }
            withContext(Dispatchers.Main.immediate) { assertFalse(runtime.hasForegroundLease) }
            assertTrue(work!!.isCancelled)
        } finally {
            shell("input keyevent 224")
            shell("wm dismiss-keyguard")
            withContext(Dispatchers.Main.immediate) { callId?.let(runtime::end) }
            withTimeoutOrNull(10_000) { work?.cancelAndJoin() }
            scope.cancel()
            notifications.cancel(collidingTag, VoiceCallNotifications.NOTIFICATION_ID)
            notifications.deleteNotificationChannel(collidingTag)
            scenario.close()
        }
    }
}
