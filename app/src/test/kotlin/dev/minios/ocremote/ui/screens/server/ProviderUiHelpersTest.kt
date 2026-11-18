package dev.minios.ocremote.ui.screens.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderUiHelpersTest {
    @Test fun searchMatchesNameOrIdIgnoringCaseAndOuterWhitespace() {
        assertTrue(providerMatches("  OPENai ", "OpenAI", "open-ai"))
        assertTrue(providerMatches(" LOGIN.Example ", "Different display name", "https://login.example/native"))
        assertTrue(providerMatches("   ", "Anything", "id"))
        assertFalse(providerMatches("missing", "OpenAI", "open-ai"))
    }

    @Test fun cancelledAttemptAndOlderRetryCannotPublishOverNewAttempt() {
        val guard = ProviderAuthGuard()
        val first = guard.begin()
        assertTrue(guard.isCurrent(first))
        guard.invalidate()
        assertFalse(guard.isCurrent(first))
        val retry = guard.begin()
        assertTrue(guard.isCurrent(retry))
        val newer = guard.begin()
        assertFalse(guard.isCurrent(first))
        assertFalse(guard.isCurrent(retry))
        assertTrue(guard.isCurrent(newer))
    }
}
