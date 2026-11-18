package dev.minios.ocremote.ui.screens.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ProtocolException

class ServerTerminalWorkspaceTest {
    @Test fun busyAndInactiveTerminalsNeverOfferManualRecovery() {
        for (state in listOf(TerminalTabState.Starting, TerminalTabState.Connecting,
            TerminalTabState.Reconnecting, TerminalTabState.Inactive)) {
            for (hasPty in listOf(false, true)) {
                assertEquals("$state / hasPty=$hasPty", TerminalRecoveryAction.None,
                    TerminalTabUi("one", "[1]", state, hasPty).recoveryAction)
            }
        }
        assertEquals(TerminalRecoveryAction.None,
            TerminalTabUi("one", "[1]", TerminalTabState.Exited, true, persistent = true).recoveryAction)
        assertEquals(TerminalRecoveryAction.Restart,
            TerminalTabUi("one", "[1]", TerminalTabState.Exited, true).recoveryAction)
    }

    @Test
    fun `missing PTY handshake stops reconnect attempts`() {
        assertTrue(isMissingPtyFailure(ProtocolException("Expected HTTP 101 response but was '404 Not Found'")))
        assertTrue(isMissingPtyFailure(IllegalStateException("wrapper", ProtocolException("404 Not Found"))))
        assertFalse(isMissingPtyFailure(ProtocolException("Expected HTTP 101 response but was '503 Unavailable'")))
    }

    @Test
    fun `terminal recovery reconnects existing PTY and restarts missing PTY`() {
        assertEquals(
            TerminalRecoveryAction.Reconnect,
            terminalRecoveryAction(TerminalTabState.Disconnected, hasPty = true),
        )
        assertEquals(
            TerminalRecoveryAction.Restart,
            terminalRecoveryAction(TerminalTabState.Exited, hasPty = false),
        )
        assertEquals(
            TerminalRecoveryAction.None,
            terminalRecoveryAction(TerminalTabState.Connected, hasPty = true),
        )
    }
}
