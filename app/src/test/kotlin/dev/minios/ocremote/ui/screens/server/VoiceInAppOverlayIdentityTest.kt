package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceCallSnapshot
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

    @Test fun endedCallDoesNotCreatePresentation() {
        assertFalse(sameActiveVoiceCall(VoiceCallSnapshot("old", first), null))
    }
}
