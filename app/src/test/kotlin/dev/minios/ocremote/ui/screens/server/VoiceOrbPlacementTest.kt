package dev.minios.ocremote.ui.screens.server

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.*
import org.junit.Test

class VoiceOrbPlacementTest {
    @Test fun dragClampsAllEdgesAndTranscriptCannotDescendBelowHeroCenter() {
        val bounds = VoiceOrbDragBounds.inside(300f, 600f, 80f, inset = 8f, maxCenterY = 300f)
        assertEquals(Offset(48f, 48f), bounds.clamp(Offset(-1000f, -1000f)))
        assertEquals(Offset(252f, 300f), bounds.clamp(Offset(1000f, 1000f)))
        assertEquals(Offset(170f, 200f), bounds.clamp(Offset(170f, 200f)))
        val cramped = VoiceOrbDragBounds.inside(20f, 10f, 88f, inset = 8f)
        assertEquals(Offset(10f, 5f), cramped.clamp(Offset(1000f, -1000f)))
    }

    @Test fun keyboardAndWindowResizePreserveNormalizedPlacementWithoutOverwritingIt() {
        val position = VoiceOrbPlacement()
        val normal = VoiceOrbDragBounds.inside(400f, 700f, 80f)
        position.moveTo(Offset(120f, 505f), normal)
        val stored = position.normalized
        val keyboard = VoiceOrbDragBounds.inside(400f, 280f, 80f)
        assertEquals(Offset(120f, 190f), position.center(keyboard, Offset.Zero))
        assertEquals(stored, position.normalized)
        assertEquals(Offset(120f, 505f), position.center(normal, Offset.Zero))
        val landscape = VoiceOrbDragBounds.inside(800f, 300f, 80f)
        assertEquals(Offset(220f, 205f), position.center(landscape, Offset.Zero))
    }

    @Test fun sameCallAndEndedTranscriptKeepPositionButNextRealCallResetsIt() {
        val position = VoiceOrbPlacement()
        val bounds = VoiceOrbDragBounds.inside(400f, 700f, 80f)
        position.bind("call-a")
        position.moveTo(Offset(100f, 200f), bounds)
        position.reveal.floatValue = 1f
        val stored = position.normalized
        position.bind(null)
        position.bind("call-a")
        assertEquals(stored, position.normalized)
        assertEquals(1f, position.reveal.floatValue, 0f)
        assertTrue(position.manuallyPlaced.value)
        position.bind("call-b")
        assertNull(position.normalized)
        assertEquals(0f, position.reveal.floatValue, 0f)
        assertFalse(position.manuallyPlaced.value)
    }

    @Test fun unplacedOrbUsesTheCurrentSafeHomeWithoutPinningAnOldWindowSize() {
        val position = VoiceOrbPlacement()
        val large = VoiceOrbDragBounds.inside(400f, 700f, 88f)
        assertEquals(Offset(356f, 656f), position.center(large, Offset(400f, 700f)))
        val small = VoiceOrbDragBounds.inside(280f, 300f, 88f)
        assertEquals(Offset(236f, 256f), position.center(small, Offset(280f, 300f)))
        assertNull(position.normalized)
        assertEquals(Offset(44f, 44f), small.clamp(Offset(Float.NaN, Float.NEGATIVE_INFINITY)))
    }
}
