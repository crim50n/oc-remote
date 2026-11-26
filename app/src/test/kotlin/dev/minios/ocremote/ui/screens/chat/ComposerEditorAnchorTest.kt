package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerEditorAnchorTest {
    private val origin = Offset(12f, 32f)
    private val anchor = ComposerEditorAnchor(
        fieldBounds = Rect(20f, 890f, 380f, 940f),
        gapBelowField = 60f,
    )

    @Test fun keyboardOpenedInEditorPreservesClearanceForInlineControlsOnDone() {
        val collapsed = anchor.inViewport(origin, height = 660f, viewportBottomPadding = 8f)

        // The IME begins at screen Y=700; the projected field ends 60 pixels above it,
        // not at the padded edge (Y=692). Size and horizontal alignment remain unchanged.
        assertEquals(Rect(8f, 558f, 368f, 608f), collapsed)
    }

    @Test fun viewportAlreadyMatchingTheInlineComposerDoesNotMoveTheAnchor() {
        assertEquals(
            anchor.fieldBounds.translate(-origin),
            anchor.inViewport(origin, height = 960f, viewportBottomPadding = 8f),
        )
    }

    @Test fun shortViewportUsesAvailableHeightBeforeReservingTheControlGap() {
        assertEquals(
            Rect(8f, 0f, 368f, 40f),
            anchor.inViewport(origin, height = 40f, viewportBottomPadding = 8f),
        )
    }
}
