package dev.minios.ocremote.ui.screens.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue

class ChatApproximateLocationTest {
    @Test
    fun slowProviderDoesNotBlockTheOtherAndIsCancelledAfterSuccess() = runTest {
        var cancelled = false
        val result = firstChatCoordinates(listOf("slow", "ready")) {
            if (it == "slow") try { awaitCancellation() } finally { cancelled = true }
            else "1.23, 4.56"
        }
        assertEquals("1.23, 4.56", result)
        assertTrue(cancelled)
    }

    @Test
    fun staleProviderResponseDoesNotCancelPendingFreshFix() = runTest {
        val result = firstChatCoordinates(listOf("old", "new")) {
            if (it == "old") recentChatCoordinates(0.0, 0.0, 75_000_000_000L)
            else {
                kotlinx.coroutines.delay(500)
                recentChatCoordinates(1.234, 4.561, 0)
            }
        }
        assertEquals("1.23, 4.56", result)
    }

    @Test
    fun cachedCoordinatesAreRoundedAndMustBeRecent() {
        assertEquals("1.23, 4.56", recentChatCoordinates(1.234, 4.561, 59_000_000_000))
        assertNull(recentChatCoordinates(1.234, 4.561, 61_000_000_000))
        assertNull(recentChatCoordinates(1.234, 4.561, -1))
    }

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
