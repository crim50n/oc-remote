package dev.minios.ocremote.ui.screens.server

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class VoiceOrbGeometryTest {
    @Test fun agentAndSilenceCannotMoveTheOutline() {
        for (level in listOf(0f, -1f, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY))
            assertEquals(1f, voiceOrbRadius(level), 0f)
    }
    @Test fun uniformUserScaleIsBoundedInsideTheAllocatedBox() {
        for (level in 0..100) {
            val radius = voiceOrbRadius(level / 100f)
            assertTrue(radius >= 1f)
            assertTrue(radius <= 1.1401f)
            for (side in listOf(24f, 80f, 240f, 1080f)) {
                assertTrue("The complete envelope and AA must fit at $side px", voiceOrbBaseRadius(side) * radius + 1.5f <= side / 2f + 0.001f)
            }
        }
        assertEquals(1.14f, voiceOrbRadius(1f), 0.00001f)
        assertEquals(voiceOrbRadius(1f), voiceOrbRadius(10f), 0f)
    }
    @Test fun visualGainKeepsSilenceExactAndLowSpeechVisibleWithoutNonFiniteUniforms() {
        for (level in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, -1f, 0f))
            assertEquals(0f, voiceOrbVisualLevel(level), 0f)
        var previous = 0f
        for (step in 0..100) {
            val level = voiceOrbVisualLevel(step / 100f)
            assertTrue(level.isFinite() && level in previous..1f)
            previous = level
        }
        assertEquals(1f, voiceOrbVisualLevel(2f), 0f)
        val quietVoice = voiceOrbVisualLevel(0.25f)
        assertTrue("Quiet speech needs a readable uniform expansion", voiceOrbRadius(quietVoice) > 1.05f)
    }
    @Test fun innerLightRemainsBoundedAndPeriodicWhenActivityChanges() {
        val cycle = (2 * PI).toFloat()
        for (agent in listOf(0f, 0.25f, 1f, Float.NaN, Float.POSITIVE_INFINITY))
            for (work in listOf(0f, 1f, Float.NaN))
                for (x in listOf(-0.6f, 0f, 0.6f)) for (y in listOf(-0.4f, 0f, 0.4f)) {
                    val light = voiceOrbPointLight(x, y, 0.7f, agent, work)
                    assertTrue(light.isFinite() && light in 0f..1f)
                    assertEquals("Level must not rescale phase and break the cycle", light,
                        voiceOrbPointLight(x, y, 0.7f + cycle, agent, work), 0.0003f)
                    val tint = voiceOrbTintMix(x, y, 0.7f, agent)
                    assertTrue(tint.isFinite() && tint in 0f..1f)
                    assertEquals(tint, voiceOrbTintMix(x, y, 0.7f + cycle, agent), 0.0003f)
                }
        assertTrue("Silence keeps a calm moving interior", abs(voiceOrbPointLight(0f, 0f, 0f, 0f, 0f) -
            voiceOrbPointLight(0f, 0f, (PI / 2).toFloat(), 0f, 0f)) > 0.01f)
        assertTrue(voiceOrbPointLight(0f, 0f, Float.NaN, Float.NaN, Float.NaN).isFinite())
        assertEquals(0f, voiceOrbBaseRadius(Float.NaN), 0f)
        assertEquals(0f, voiceOrbBaseRadius(Float.POSITIVE_INFINITY), 0f)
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
