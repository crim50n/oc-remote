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

    @Test fun onlyPublishedVoiceProfilesAndOfficialSamplesAreExposed() {
        val choices = VoiceOptions.SUPPORTED_VOICES
        assertEquals(38, choices.size)
        assertEquals(21, choices.count { it.metadata != null })
        assertEquals(12, choices.count { it.sampleUrl != null })
        assertEquals(38, choices.map { it.id }.distinct().size)
        assertEquals(VoiceLanguage.ENGLISH, choices.single { it.id == "gleam" }.metadata?.language)
        assertEquals(VoiceRegion.NORTH_AMERICAN, choices.single { it.id == "gleam" }.metadata?.region)
        assertEquals(VoicePresentation.FEMININE, choices.single { it.id == "gleam" }.metadata?.presentation)
        assertEquals(VoiceOrigin.NATURAL, choices.single { it.id == "gleam" }.metadata?.origin)
        assertEquals(VoiceStyle.WARM_CONVERSATIONAL, choices.single { it.id == "gleam" }.metadata?.style)
        assertEquals(VoiceOrigin.GENERATED, choices.single { it.id == "quartz" }.metadata?.origin)
        assertEquals(VoiceRegion.AUSTRALIAN, choices.single { it.id == "ripple" }.metadata?.region)
        for (voice in choices) {
            val url = voice.sampleUrl ?: continue
            assertNotNull("Published samples require documented profiles", voice.metadata)
            assertTrue(url.startsWith("https://assets.ctfassets.net/kftzwdyauwt9/"))
            assertTrue(url.endsWith(".wav"))
            assertFalse(url.contains('?'))
        }
        for (legacy in listOf("marin", "alloy", "ash", "echo", "shimmer", "calandria")) {
            val voice = choices.single { it.id == legacy }
            assertNull("Do not invent an official description", voice.metadata)
            assertNull("Do not substitute a TTS voice for a Live sample", voice.sampleUrl)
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
