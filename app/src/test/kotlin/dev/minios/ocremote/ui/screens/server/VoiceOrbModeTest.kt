package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import org.junit.Assert.*
import org.junit.Test

class VoiceOrbModeTest {
    private fun mode(phase: VoicePhase = VoicePhase.ACTIVE, muted: Boolean = false,
        mic: Float = 0f, reply: Float = 0f, work: Boolean = false,
        confirm: Boolean = false, standby: Boolean = false) = voiceOrbMode(
            phase, muted, VoiceAudioLevels(mic, reply), work, confirm, standby)

    @Test fun activeAudioAndUserFacingModesAreDistinct() {
        assertEquals(VoiceOrbMode.SLEEPING, mode(VoicePhase.IDLE))
        assertEquals(VoiceOrbMode.CONNECTING, mode(VoicePhase.CONNECTING))
        assertEquals(VoiceOrbMode.LISTENING, mode())
        assertEquals(VoiceOrbMode.LISTENING, mode(reply = 0.01f))
        assertEquals(VoiceOrbMode.SPEAKING, mode(reply = 0.04f))
        assertEquals(VoiceOrbMode.SPEAKING, mode(reply = 0.6f))
        assertEquals(VoiceOrbMode.SPEAKING, mode(mic = 0.7f, reply = 0.7f))
        assertEquals(VoiceOrbMode.THINKING, mode(work = true))
        assertEquals(VoiceOrbMode.CONFIRMING, mode(confirm = true))
        assertEquals(VoiceOrbMode.MUTED, mode(muted = true))
        assertEquals(VoiceOrbMode.STANDBY, mode(standby = true))
        assertEquals(VoiceOrbMode.entries.size, VoiceOrbMode.entries.map { it.label }.toSet().size)
    }

    @Test fun confirmationAndActualReplyTakePriorityOverBackgroundThinking() {
        assertEquals(VoiceOrbMode.CONFIRMING, mode(mic = 1f, reply = 1f, work = true, confirm = true))
        assertEquals(VoiceOrbMode.SPEAKING, mode(mic = 0.9f, reply = 0.9f, work = true))
        assertEquals(VoiceOrbMode.SPEAKING, mode(reply = 0.5f, work = true))
        assertEquals(VoiceOrbMode.SLEEPING, mode(VoicePhase.STOPPING, confirm = true))
    }

    @Test fun mutedAndStandbyStayReadableWithStaleTelemetry() {
        assertEquals(VoiceOrbMode.MUTED, mode(muted = true, mic = 1f, work = true))
        assertEquals(VoiceOrbMode.SPEAKING, mode(muted = true, reply = 1f))
        assertEquals(VoiceOrbMode.MUTED, mode(muted = true, standby = true))
        assertEquals(VoiceOrbMode.STANDBY, mode(standby = true, mic = 1f, reply = 1f, work = true))
        assertEquals(VoiceOrbMode.LISTENING, mode(mic = Float.NaN, reply = Float.NaN))
        assertEquals(VoiceOrbMode.LISTENING, mode(mic = Float.POSITIVE_INFINITY))
    }

    @Test fun transitionalPhasesDoNotAnnounceAnIdleOrActiveCall() {
        for ((phase, label) in listOf(
            VoicePhase.LOADING to R.string.voice_loading,
            VoicePhase.CONNECTING to R.string.voice_connecting,
            VoicePhase.STOPPING to R.string.voice_stopping,
        )) {
            assertEquals(label, mode(phase, muted = true, reply = 1f, standby = true).statusLabel(phase))
        }
    }
}
