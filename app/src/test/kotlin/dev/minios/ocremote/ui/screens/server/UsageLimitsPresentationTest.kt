package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.domain.model.UsageLimits
import org.junit.Assert.*
import org.junit.Test

class UsageLimitsPresentationTest {
    @Test fun zeroBudgetIsReachedAndOverspendDoesNotOverflowTheProgressBar() {
        val zero = UsageLimits.Budget("b", 0.0, 0.0, "each", "set", "all", emptyList(), emptyList(),
            picked = false, shared = false, resetsAt = 1)
        assertTrue(zero.reached)
        assertEquals(1f, zero.fraction)
        val overspent = zero.copy(limit = 100.0, spent = 125.0)
        assertTrue(overspent.reached)
        assertEquals(1f, overspent.fraction)
        assertEquals(125.0, overspent.spent, 0.0)
    }

    @Test fun consoleLinksOnlyOpenWebUrlsWithoutEmbeddedCredentials() {
        assertEquals("https://opencode.ai/w/activity", usageConsoleUrl("https://opencode.ai/w/activity"))
        assertNull(usageConsoleUrl("javascript:alert(1)"))
        assertNull(usageConsoleUrl("file:///data/file"))
        assertNull(usageConsoleUrl("https://user:password@example.com"))
        assertNull(usageConsoleUrl("not a URL"))
    }
}
