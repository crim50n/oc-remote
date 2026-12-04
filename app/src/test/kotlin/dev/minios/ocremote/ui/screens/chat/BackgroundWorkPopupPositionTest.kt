package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.SubagentJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkPopupPositionTest {
    private val position = BackgroundWorkPopupPosition(edge = 12, gap = 6)

    @Test fun alignsToTheStartOfTheBottomIndicatorOnWideWindowsInBothDirections() {
        val anchor = IntRect(176, 460, 1024, 500)
        val window = IntSize(1200, 590)
        val popup = IntSize(360, 220)
        assertEquals(IntOffset(176, 234), position.calculatePosition(anchor, window, LayoutDirection.Ltr, popup))
        assertEquals(IntOffset(664, 234), position.calculatePosition(anchor, window, LayoutDirection.Rtl, popup))
    }

    @Test fun usesRoomBelowWhenTheKeyboardOrShortViewportMovesTheAnchorUp() {
        assertEquals(IntOffset(16, 120), position.calculatePosition(
            IntRect(16, 74, 304, 114), IntSize(320, 330), LayoutDirection.Ltr, IntSize(280, 180),
        ))
    }

    @Test fun keepsTheOverviewInsideTheViewportWhenNeitherSideFits() {
        assertEquals(IntOffset(12, 12), position.calculatePosition(
            IntRect(60, 130, 180, 180), IntSize(200, 240), LayoutDirection.Ltr, IntSize(176, 216),
        ))
    }

    @Test fun motionPivotsAtTheSelectedBadgeAndFlipWithActualPlacement() {
        val window = IntSize(800, 600)
        val popup = IntSize(300, 150)
        var origin = TransformOrigin.Center
        val ltr = BackgroundWorkPopupPosition(12, 6, IntRect(156, 430, 256, 470)) { origin = it }
        assertEquals(IntOffset(156, 274), ltr.calculatePosition(
            IntRect(16, 430, 784, 470), window, LayoutDirection.Ltr, popup,
        ))
        assertEquals(50f / 300f, origin.pivotFractionX, 0.0001f)
        assertEquals(1f, origin.pivotFractionY, 0f)

        val rtl = BackgroundWorkPopupPosition(12, 6, IntRect(538, 40, 638, 80)) { origin = it }
        assertEquals(IntOffset(338, 86), rtl.calculatePosition(
            IntRect(16, 40, 784, 80), window, LayoutDirection.Rtl, popup,
        ))
        assertEquals(250f / 300f, origin.pivotFractionX, 0.0001f)
        assertEquals(0f, origin.pivotFractionY, 0f)
    }

    @Test fun menuFallbackKeepsTheOverviewNearTheTopAtTheLogicalEndWithoutBadges() {
        val position = BackgroundWorkPopupPosition(edge = 12, gap = 6, preferBelow = true, alignEnd = true)
        val emptyAnchor = IntRect(0, 480, 800, 480)
        val window = IntSize(800, 480)
        val popup = IntSize(300, 240)
        assertEquals(IntOffset(488, 18), position.calculatePosition(emptyAnchor, window, LayoutDirection.Ltr, popup))
        assertEquals(IntOffset(12, 18), position.calculatePosition(emptyAnchor, window, LayoutDirection.Rtl, popup))
    }

    @Test fun singletonBadgeOpensOverviewAndKeepsImeModeWithoutASelection() {
        val agents = listOf(SubagentJob("agent", "parent", "child", "build", "Task", null, "running", 1, null))
        val commands = BackgroundCommandsState(
            connected = true, supported = true,
            items = listOf(BackgroundCommandItem(BackgroundCommand("job", "parent", "shell", "check", null, "running", 1))),
        )
        for ((visibleAgents, visibleCommands) in listOf(agents to BackgroundCommandsState(), emptyList<SubagentJob>() to commands)) {
            val panel = BackgroundWorkPanelState()
            panel.openBadge(visibleAgents, visibleCommands, keepIme = true)
            val shown = panel.presentation
            assertNotNull(shown)
            assertEquals(BackgroundWorkEntry.BADGE, shown?.entry)
            assertEquals(0, shown?.listState?.firstVisibleItemIndex)
            assertTrue(shown?.keepIme == true)
            assertEquals(null, panel.pending)
            assertEquals(null, shown?.childToOpen)
        }
    }
}
