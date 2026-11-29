package dev.minios.ocremote.ui.screens.server

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceModalFrameTest {
    @Test fun returnStartsAtCurrentOpeningExtentAndEndsAtTheOrb() {
        assertEquals(1f, voiceReturnCardFraction(1f, 0f), 0.0001f)
        assertEquals(0.6f, voiceReturnCardFraction(0.6f, 0f), 0.0001f)
        assertEquals(0.3f, voiceReturnCardFraction(0.6f, 0.5f), 0.0001f)
        assertEquals(0f, voiceReturnCardFraction(0.6f, 1f), 0.0001f)
    }

    @Test fun returnRejectsAnOrbClippedByTheCurrentKeyboardStage() {
        val resized = Rect(50f, 70f, 750f, 500f)
        val full = resized.copy(bottom = 1050f)
        val orb = Rect(600f, 495f, 680f, 575f)
        assertFalse(voiceOrbFitsStage(orb, resized))
        assertTrue(voiceOrbFitsStage(orb, full))
        assertFalse(voiceOrbFitsStage(Rect.Zero, full))
    }

    @Test fun startsAtTheDraggedScreenCircleEvenWhenTheDialogHasADifferentOrigin() {
        val source = Rect(158f, 244f, 238f, 324f)
        val stage = Offset(120f, 200f)
        val target = Rect(8f, 500f, 432f, 704f)

        val first = voiceEntranceFrame(source, stage, target, cardCorner = 20f, progress = 0f)
        assertEquals(VoiceEntranceFrame(Rect(38f, 44f, 118f, 124f), 40f), first)
        val moving = voiceEntranceFrame(source, stage, target, cardCorner = 20f, progress = 0.25f)
        assertEquals(VoiceEntranceFrame(Rect(30.5f, 158f, 196.5f, 269f), 35f), moving)
        assertEquals(VoiceEntranceFrame(target, 20f),
            voiceEntranceFrame(source, stage, target, cardCorner = 20f, progress = 1f))
    }

    @Test fun alreadyResizedLegacyRootDoesNotSubtractTheKeyboardOrBarsAgain() {
        val visible = IntRect(45, 90, 725, 546)
        assertEquals(VoiceModalInsets(), voiceModalInsets(visible, visible))
        assertEquals(VoiceModalInsets(5, 15, 5, 0),
            voiceModalInsets(IntRect(40, 75, 730, 546), visible))
    }

    @Test fun legacyVisibleFrameCanConstrainAnUnresizedRootAndHandleALaterKeyboardHide() {
        val root = IntRect(45, 90, 725, 1050)
        val keyboardVisible = IntRect(45, 90, 725, 546)
        val keyboardHidden = IntRect(45, 90, 725, 1001)
        assertEquals(VoiceModalInsets(bottom = 504), voiceModalInsets(root, keyboardVisible))
        assertEquals(VoiceModalInsets(bottom = 49), voiceModalInsets(root, keyboardHidden))
        assertNull(voiceModalInsets(root, IntRect(0, 0, 30, 90)))
    }
}
