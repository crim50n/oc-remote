package dev.minios.ocremote.ui.navigation

import org.junit.Assert.*
import org.junit.Test

class SessionMenuNavigationTest {
    @Test fun ownerMenuTargetsDisplayedRootChildOrNestedSession() {
        assertEquals("server:root", displayedSessionMenuKey("server:root", "server", "root", null))
        assertEquals("server:child", displayedSessionMenuKey("server:root", "server", "child", "server:root"))
        assertEquals("server:nested", displayedSessionMenuKey("server:root", "server", "nested", "server:root"))
    }

    @Test fun unrelatedTabOrSameIdOnAnotherServerKeepsOrdinaryTabActivation() {
        assertNull(displayedSessionMenuKey("server:other", "server", "child", "server:root"))
        assertNull(displayedSessionMenuKey("other:root", "server", "child", "server:root"))
        assertNull(displayedSessionMenuKey("server:root", "other", "root", null))
    }

    @Test fun missingDisplayedIdentityDoesNotDispatchToOwner() {
        assertNull(displayedSessionMenuKey("server:root", null, "child", "server:root"))
        assertNull(displayedSessionMenuKey("server:root", "server", "", "server:root"))
        assertEquals("server:root", displayedSessionMenuKey("server:root", "server", "root", ""))
    }
}
