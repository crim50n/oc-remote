package dev.minios.ocremote.ui.screens.chat

import org.junit.Assert.*
import org.junit.Test

class DictationHoldGestureTest {
    @Test fun downStartsImmediatelyAndUpFinalizesExactlyOnce() {
        var starts = 0
        val releases = mutableListOf<Long>()
        val cancels = mutableListOf<Long>()
        val gesture = DictationHoldGesture({ starts++; 7L }, releases::add, cancels::add)
        gesture.down()
        assertEquals(1, starts)
        assertTrue(releases.isEmpty())
        gesture.down()
        assertEquals(1, starts)
        gesture.up()
        gesture.up()
        gesture.cancel()
        assertEquals(listOf(7L), releases)
        assertTrue(cancels.isEmpty())
    }

    @Test fun cancelIsNotAStopAndCannotBeChangedToReleaseLater() {
        val releases = mutableListOf<Long>()
        val cancels = mutableListOf<Long>()
        val gesture = DictationHoldGesture({ 8L }, releases::add, cancels::add)
        gesture.down()
        gesture.cancel()
        gesture.up()
        gesture.cancel()
        assertTrue(releases.isEmpty())
        assertEquals(listOf(8L), cancels)
        gesture.down()
        gesture.up()
        assertEquals(listOf(8L), releases)
    }

    @Test fun rejectedHoldCannotStopAnotherFinalizationOrRestartUntilFreshDown() {
        var starts = 0
        var ready = false
        val releases = mutableListOf<Long>()
        val cancels = mutableListOf<Long>()
        val gesture = DictationHoldGesture(
            { starts++; if (ready) 9L else null },
            releases::add,
            cancels::add,
        )
        gesture.down()
        ready = true
        gesture.down()
        gesture.up()
        assertEquals(1, starts)
        assertTrue(releases.isEmpty())
        assertTrue(cancels.isEmpty())
        gesture.down()
        gesture.up()
        assertEquals(2, starts)
        assertEquals(listOf(9L), releases)
    }

    @Test fun anOldHoldReleaseCannotStopANewerSessionWithItsOwnTicket() {
        var currentTicket = 10L
        var stops = 0
        var closes = 0
        val gesture = DictationHoldGesture(
            { currentTicket },
            { if (it == currentTicket) stops++ },
            { if (it == currentTicket) closes++ },
        )
        gesture.down()
        currentTicket = 11L
        gesture.up()
        assertEquals(0, stops)
        assertEquals(0, closes)
        gesture.down()
        gesture.cancel()
        assertEquals(1, closes)
    }
}
