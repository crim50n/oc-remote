package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.ui.components.voiceDialRadius
import dev.minios.ocremote.ui.components.voiceDialScale
import dev.minios.ocremote.ui.components.voiceVisualLevel
import org.junit.Assert.*
import org.junit.Test

class VoiceOrbGeometryTest {
    @Test fun agentAndSilenceCannotMoveTheOutline() {
        for (level in listOf(0f, -1f, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY))
            assertEquals(1f, voiceDialScale(level), 0f)
    }
    @Test fun uniformUserScaleIsBoundedInsideTheAllocatedBox() {
        for (level in 0..100) {
            val scale = voiceDialScale(level / 100f)
            assertTrue(scale >= 1f)
            assertTrue(scale <= 1.0601f)
            for (side in listOf(24f, 80f, 240f, 1080f)) {
                assertTrue("The complete envelope and AA must fit at $side px",
                    voiceDialRadius(side) * scale + 1.5f <= side / 2f + 0.001f)
            }
        }
        assertEquals(1.06f, voiceDialScale(1f), 0.00001f)
        assertEquals(voiceDialScale(1f), voiceDialScale(10f), 0f)
    }
    @Test fun visualGainKeepsSilenceExactAndLowSpeechVisibleWithoutNonFiniteLevels() {
        for (level in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, -1f, 0f))
            assertEquals(0f, voiceVisualLevel(level), 0f)
        var previous = 0f
        for (step in 0..100) {
            val level = voiceVisualLevel(step / 100f)
            assertTrue(level.isFinite() && level in previous..1f)
            previous = level
        }
        assertEquals(1f, voiceVisualLevel(2f), 0f)
        val quietScale = voiceDialScale(voiceVisualLevel(0.25f))
        assertTrue("Quiet input is perceptible but not a large pulse", quietScale in 1.025f..1.035f)
    }
    @Test fun invalidSizesCannotCreateAPhantomMask() {
        for (side in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY))
            assertEquals(0f, voiceDialRadius(side), 0f)
    }
    @Test fun revealTracksFingerAndNeverDocksBelowTheHero() {
        assertEquals(0.25f, voiceRevealFraction(0f, -50f, 200f), 0.0001f)
        assertEquals(0.5f, voiceRevealFraction(0.25f, -50f, 200f), 0.0001f)
        assertEquals(0f, voiceRevealFraction(0.5f, 300f, 200f), 0f)
        assertEquals(1f, voiceRevealFraction(0.5f, -300f, 200f), 0f)
        assertEquals(1f, voiceRevealTarget(0.2f, -900f))
        assertEquals(0f, voiceRevealTarget(0.8f, 900f))
        assertEquals(1f, voiceRevealTarget(0.5f, 0f))
        assertEquals(0f, voiceRevealTarget(0.1f, 0f))
        for (distance in listOf(0f, 1f, 100f, 10000f)) {
            assertEquals(0f, voiceRevealFraction(0f, distance, 200f), 0f)
            assertEquals(0f, voiceRevealFraction(-1f, distance, 200f), 0f)
        }
        // A restored pre-change dock cannot reintroduce a third placement.
        assertEquals(0f, voiceRevealTarget(-0.5f, 0f))
        assertEquals(0f, voiceRevealTarget(-0.1f, 900f))
        assertEquals(0.5f, voiceRevealFraction(-1f, -100f, 200f), 0f)
    }
}
