package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.data.voice.VoiceCallPhase
import dev.minios.ocremote.data.voice.VoiceCallStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceInAppOverlayIdentityTest {
    private val first = VoiceSessionLaunch("server1", "ses_0001", "/project", null, 4, 7)
    private val second = VoiceSessionLaunch("server1", "ses_0002", "/project", null, 4, 7)

    @Test fun currentCallMayReattachItsOwnOverlay() {
        assertTrue(sameActiveVoiceCall(VoiceCallSnapshot("call1", first), VoiceCallSnapshot("call1", first)))
    }

    @Test fun changedSessionIsNotTheSameCall() {
        assertFalse(sameActiveVoiceCall(VoiceCallSnapshot("call1", first), VoiceCallSnapshot("call1", second)))
    }

    @Test fun staleCallCannotBorrowNewCallWithTheSameLaunch() {
        assertFalse(sameActiveVoiceCall(VoiceCallSnapshot("old", first), VoiceCallSnapshot("new", first)))
    }

    @Test fun callClockIsIndependentOfNavigationAndMuteStatus() {
        val call = VoiceCallSnapshot("call1", first, startedMonotonicMs = 50_000)
        assertEquals(0L, voiceCallElapsedSeconds(call, 49_000))
        assertEquals(0L, voiceCallElapsedSeconds(call, 50_000))
        assertEquals(61L, voiceCallElapsedSeconds(call, 111_990))
        val muted = call.copy(status = VoiceCallStatus(VoiceCallPhase.ACTIVE, muted = true))
        assertEquals(61L, voiceCallElapsedSeconds(muted, 111_990))
        assertTrue(sameActiveVoiceCall(call, muted))
    }

    @Test fun unknownStartNeverInventsCallDuration() {
        assertEquals(0L, voiceCallElapsedSeconds(VoiceCallSnapshot("old", first), 2_000_000))
    }

    @Test fun endedCallDoesNotCreatePresentation() {
        assertFalse(sameActiveVoiceCall(VoiceCallSnapshot("old", first), null))
    }

    @Test fun globalCallsRequireBothExactRuntimeAndControllerIdentity() {
        val global = VoiceCallSnapshot("global", null, ownerCallId = "owner-1")
        assertTrue(sameActiveVoiceCall(global, global.copy(status = VoiceCallStatus(VoiceCallPhase.ACTIVE))))
        assertFalse(sameActiveVoiceCall(global, global.copy(id = "next-global")))
        assertFalse(sameActiveVoiceCall(global, global.copy(ownerCallId = "other-owner")))
        assertFalse(sameActiveVoiceCall(global, global.copy(ownerCallId = null)))
        assertFalse(sameActiveVoiceCall(global, global.copy(launch = first)))
    }
}
