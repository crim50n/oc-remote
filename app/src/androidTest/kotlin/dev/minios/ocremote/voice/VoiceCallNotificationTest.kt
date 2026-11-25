package dev.minios.ocremote.voice

import android.app.Notification
import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallPhase
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.data.voice.VoiceCallStatus
import dev.minios.ocremote.service.VoiceCallNotifications
import dev.minios.ocremote.service.VoiceCallService
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Construction only: no service, recording, network, provider or notification permission request. */
@RunWith(AndroidJUnit4::class)
class VoiceCallNotificationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val target = VoiceSessionLaunch("server", "session", "/private/project", null, 3, 7, "process", 10, "project")

    @Test fun contentIntentContainsOnlyOpaqueCallIdentityAndExplicitActivity() {
        val first = VoiceCallNotifications.openIntent(context, "first-call")
        val second = VoiceCallNotifications.openIntent(context, "second-call")
        assertEquals(MainActivity::class.java.name, first.component!!.className)
        assertEquals(VoiceCallNotifications.ACTION_OPEN, first.action)
        assertEquals(setOf(VoiceCallNotifications.EXTRA_CALL_ID), first.extras!!.keySet())
        assertEquals("first-call", first.getStringExtra(VoiceCallNotifications.EXTRA_CALL_ID))
        assertNotEquals(first.data, second.data)
        assertFalse(first.toUri(0).contains(target.directory))
        assertFalse(first.toUri(0).contains(target.sessionId))
    }

    @Test fun controlIntentsArePrivateExplicitAndDifferentAcrossActionsAndCalls() {
        val end = VoiceCallNotifications.serviceIntent(context, "call", VoiceCallService.ACTION_END)
        val mute = VoiceCallNotifications.serviceIntent(context, "call", VoiceCallService.ACTION_MUTE)
        val next = VoiceCallNotifications.serviceIntent(context, "next", VoiceCallService.ACTION_END)
        assertEquals(VoiceCallService::class.java.name, end.component!!.className)
        assertEquals(setOf(VoiceCallNotifications.EXTRA_CALL_ID), end.extras!!.keySet())
        assertNotEquals(end.data, mute.data)
        assertNotEquals(end.data, next.data)
        assertFalse(end.toUri(0).contains(target.directory))
    }

    @Test fun standbyUpdatesStatusWithoutLosingTheAdmittedCallOrItsNativeControls() {
        fun notification(standby: Boolean, muted: Boolean = false) = VoiceCallNotifications.build(context,
            VoiceCallSnapshot("standby-call", target, VoiceCallStatus(VoiceCallPhase.ACTIVE, muted, standby = standby)))
        val active = notification(false)
        val standby = notification(true)
        val mutedStandby = notification(true, muted = true)
        assertEquals(context.getString(R.string.voice_standby_short), standby.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(context.getString(R.string.voice_muted), mutedStandby.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(active.contentIntent, standby.contentIntent)
        assertEquals(active.contentIntent, mutedStandby.contentIntent)
        assertEquals(Notification.CATEGORY_CALL, standby.category)
        assertTrue(standby.flags and Notification.FLAG_ONGOING_EVENT != 0)
        val end = PendingIntent.getService(context, 0,
            VoiceCallNotifications.serviceIntent(context, "standby-call", VoiceCallService.ACTION_END),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        assertTrue(standby.actions.any { it.actionIntent == end })
        assertTrue(mutedStandby.actions.any { it.actionIntent == end })
        assertEquals(active.actions.map { it.actionIntent }, standby.actions.map { it.actionIntent })
        assertTrue(standby.actions.any { it.title == context.getString(R.string.voice_mute) })
        assertTrue(mutedStandby.actions.any { it.title == context.getString(R.string.voice_unmute) })
    }

    @Test fun ongoingCardReflectsActualMuteAndUsesImmutableActions() {
        fun notification(muted: Boolean) = VoiceCallNotifications.build(
            context,
            VoiceCallSnapshot("call", target, VoiceCallStatus(VoiceCallPhase.ACTIVE, muted)),
        )
        val unmuted = notification(false)
        val muted = notification(true)
        assertTrue(unmuted.actions.any { it.title == context.getString(R.string.voice_mute) })
        assertTrue(muted.actions.any { it.title == context.getString(R.string.voice_unmute) })
        assertFalse(muted.actions.any { it.title == context.getString(R.string.voice_mute) })
        assertTrue(unmuted.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
        if (Build.VERSION.SDK_INT >= 31) {
            assertTrue(unmuted.contentIntent.isImmutable)
            assertTrue(unmuted.actions.all { it.actionIntent.isImmutable })
        }
    }

    @Test fun nativeCallUsesColoredWaveformAvatarAndMonochromeStatusIcon() {
        val notification = VoiceCallNotifications.build(context,
            VoiceCallSnapshot("icon-fixture", target, VoiceCallStatus(VoiceCallPhase.ACTIVE, false)))
        val small = requireNotNull(notification.smallIcon)
        assertEquals(R.drawable.ic_voice_call_notification, small.resId)
        val mask = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        requireNotNull(small.loadDrawable(context)).apply {
            setBounds(0, 0, 48, 48)
            draw(Canvas(mask))
        }
        assertEquals(0, Color.alpha(mask.getPixel(0, 0)))
        assertEquals(Color.WHITE, mask.getPixel(24, 24))
        val avatar = requireNotNull(notification.getLargeIcon())
        val preview = Bitmap.createBitmap(216, 128, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(preview).apply { drawColor(Color.BLACK) }
        requireNotNull(avatar.loadDrawable(context)).apply {
            setBounds(8, 8, 120, 120)
            draw(canvas)
        }
        requireNotNull(small.loadDrawable(context)).apply {
            setBounds(144, 40, 192, 88)
            draw(canvas)
        }
        assertTrue(Color.blue(preview.getPixel(64, 64)) > Color.red(preview.getPixel(64, 64)))
        File(context.cacheDir, "voice-notification-icons.png").outputStream().use {
            assertTrue(preview.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
