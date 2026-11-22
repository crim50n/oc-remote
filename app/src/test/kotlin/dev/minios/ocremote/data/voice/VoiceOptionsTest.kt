package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceOptionsTest {
    @Test fun liveNamesKeepWireIdsAndRejectOtherProviderOrTtsOnlyVoices() {
        for (id in listOf("marin", "brise", "calandria", "noeul", "sillage", "willow")) {
            assertEquals(id, VoiceOptions(voice = id).voice)
        }
        assertEquals("Marin", VoiceOptions.SUPPORTED_VOICES.single { it.id == "marin" }.label)
        assertEquals("Noeul", VoiceOptions.SUPPORTED_VOICES.single { it.id == "noeul" }.label)
        for (id in listOf("Marin", "nova", "eve", "voice_custom", "", "marin\n")) {
            assertFalse(VoiceOptions.supportsVoice(id))
            try { VoiceOptions(voice = id); fail("Unsupported named voice must be rejected: $id") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun standbyTimeoutHasTheDocumentedClosedRangeEvenWhenDisabled() {
        for (enabled in listOf(false, true)) {
            for (seconds in listOf(5, 30, 60)) {
                assertEquals(seconds, VoiceOptions(standbyEnabled = enabled, standbyIdleTimeoutSeconds = seconds).standbyIdleTimeoutSeconds)
            }
            for (seconds in listOf(0, 4, 61, Int.MAX_VALUE)) {
                try {
                    VoiceOptions(standbyEnabled = enabled, standbyIdleTimeoutSeconds = seconds)
                    fail("Out-of-range timeout must not reach a Live session")
                } catch (_: IllegalArgumentException) { }
            }
        }
    }
}
