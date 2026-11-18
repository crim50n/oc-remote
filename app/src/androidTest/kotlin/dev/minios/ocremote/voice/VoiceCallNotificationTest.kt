package dev.minios.ocremote.voice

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
}
