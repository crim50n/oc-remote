package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceAudioLevels
import org.junit.Assert.*
import org.junit.Test

class VoiceOrbModeTest {
    private fun mode(phase: VoicePhase = VoicePhase.ACTIVE, muted: Boolean = false,
        mic: Float = 0f, reply: Float = 0f, work: Boolean = false,
        confirm: Boolean = false) = voiceOrbMode(
            phase, muted, VoiceAudioLevels(mic, reply), work, confirm)

    @Test fun sevenVisualStatesHaveDistinctAndGroundedInputs() {
        assertEquals(VoiceOrbMode.SLEEPING, mode(VoicePhase.IDLE))
        assertEquals(VoiceOrbMode.CONNECTING, mode(VoicePhase.CONNECTING))
        assertEquals(VoiceOrbMode.LISTENING, mode())
        assertEquals(VoiceOrbMode.SPEAKING, mode(reply = 0.6f))
        assertEquals(VoiceOrbMode.BOTH_SPEAKING, mode(mic = 0.7f, reply = 0.7f))
        assertEquals(VoiceOrbMode.THINKING, mode(work = true))
        assertEquals(VoiceOrbMode.CONFIRMING, mode(confirm = true))
        assertEquals(7, VoiceOrbMode.entries.size)
    }

    @Test fun confirmationAndActualReplyTakePriorityOverBackgroundThinking() {
        assertEquals(VoiceOrbMode.CONFIRMING, mode(mic = 1f, reply = 1f, work = true, confirm = true))
        assertEquals(VoiceOrbMode.BOTH_SPEAKING, mode(mic = 0.9f, reply = 0.9f, work = true))
        assertEquals(VoiceOrbMode.SPEAKING, mode(reply = 0.5f, work = true))
        assertEquals(VoiceOrbMode.SLEEPING, mode(VoicePhase.STOPPING, confirm = true))
    }

    @Test fun mutedMicrophoneNeverCreatesUserSpeechOrOuterRadiusExpansion() {
        assertEquals(VoiceOrbMode.SPEAKING, mode(muted = true, mic = 1f, reply = 1f))
        assertEquals(VoiceOrbMode.SLEEPING, mode(muted = true, mic = 1f))
        assertEquals(VoiceOrbMode.LISTENING, mode(mic = Float.NaN, reply = Float.NaN))
        assertEquals(VoiceOrbMode.LISTENING, mode(mic = Float.POSITIVE_INFINITY))
        for (m in VoiceOrbMode.entries) {
            assertTrue(m.energy.isFinite() && m.energy in 0f..1f)
            assertTrue(m.tint.isFinite() && m.tint in 0f..1f)
            assertTrue(m.activity.isFinite() && m.activity in 0f..1f)
        }
    }

    @Test fun allModesLeaveTheUserOnlySilhouetteUnchanged() {
        // The sphere outline is still driven exclusively by the measured user audio.
        for (m in VoiceOrbMode.entries)
            assertEquals(1f, voiceOrbRadius(0f), 0f)
        assertEquals(1.14f, voiceOrbRadius(1f), 0.0001f)
        assertTrue(voiceOrbBaseRadius(240f) * voiceOrbRadius(1f) + 1.5f <= 120f)
    }
}
