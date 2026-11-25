package dev.minios.ocremote.ui.screens.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatApproximateLocationTest {
    @Test
    fun roundsBeforePuttingCoordinatesInDraft() {
        assertEquals("37.42, -122.08", formatChatApproximateCoordinates(37.4219983, -122.084))
    }

    @Test
    fun rejectsInvalidCoordinates() {
        assertNull(formatChatApproximateCoordinates(91.0, 0.0))
        assertNull(formatChatApproximateCoordinates(0.0, -181.0))
        assertNull(formatChatApproximateCoordinates(Double.NaN, 0.0))
    }
}
