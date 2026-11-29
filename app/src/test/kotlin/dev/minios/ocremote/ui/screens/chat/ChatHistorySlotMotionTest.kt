package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistorySlotMotionTest {
    @Test fun tallMessagesGrowFromNeighboursAndPushBothOuterStripsOutOfTheFrame() {
        val viewport = Rect(0f, 0f, 300f, 600f)
        val sources = List(10) { i -> Rect(10f, i * 60f, 140f, i * 60f + 46f) }
        val targets = listOf(
            HistoryBubble("one", Rect(8f, -120f, 265f, 280f), false),
            HistoryBubble("two", Rect(20f, 310f, 290f, 920f), true),
        )
        val slots = settleSlots(HistorySources(viewport, sources), targets, 0.7f)
        val growing = slots.filter { it.target != null }
        assertEquals(2, growing.size)
        assertEquals(growing.first().id + 1, growing.last().id)
        assertTrue(growing.first().id > 0 && growing.last().id < sources.lastIndex)
        assertEquals(sources, slots.map { it.bounds(0f) })
        assertEquals(targets.map { it.bounds }, growing.map { it.bounds(1f) })
        for (slot in slots.filter { it.target == null }) {
            val start = slot.bounds(0f)
            val middle = slot.bounds(.5f)
            val end = slot.bounds(1f)
            assertEquals(start.height, middle.height, .01f)
            assertEquals(slot.sourceAlpha, slot.alpha(.5f), 0f)
            if (slot.id < growing.first().id) {
                assertTrue(middle.top < start.top && end.bottom <= viewport.top)
            } else {
                assertTrue(middle.top > start.top && end.top >= viewport.bottom)
            }
        }
        for (frame in 0..30) {
            val bounds = slots.map { it.bounds(frame / 30f) }
            assertTrue(bounds.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        }
    }
}
