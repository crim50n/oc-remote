package dev.minios.ocremote.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeConnectionAttemptsTest {
    @Test
    fun completionAfterRejectedAdmissionClearsOnlyTheMatchingProvisionalSpinner() {
        val attempts = HomeConnectionAttempts()
        val rejected = attempts.begin("rejected")
        val another = attempts.begin("other")
        assertEquals(setOf("rejected", "other"), attempts.connectingIds(emptySet(), emptySet()))

        assertTrue(attempts.finish(rejected))
        assertTrue(attempts.isCurrent(another))
        assertEquals(setOf("other"), attempts.connectingIds(emptySet(), emptySet()))
    }

    @Test
    fun lateCompletionCannotClearReplacementOrServiceOwnedConnectionState() {
        val attempts = HomeConnectionAttempts()
        val retired = attempts.begin("server")
        attempts.retire("server")
        val replacement = attempts.begin("server")

        assertFalse(attempts.finish(retired))
        assertEquals(setOf("server"), attempts.connectingIds(emptySet(), emptySet()))
        assertTrue(attempts.finish(replacement))
        assertEquals(setOf("server"), attempts.connectingIds(setOf("server"), emptySet()))
        assertEquals(emptySet<String>(), attempts.connectingIds(setOf("server"), setOf("server")))
    }
}
