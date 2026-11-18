package dev.minios.ocremote.ui.screens.files

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.ServerConfig
import org.junit.Assert.*
import org.junit.Test

class WorkspaceFileServerBindingTest {
    private val a = ServerConfig("a", "https://fixture.example", username = "alice", password = "fixture-a")
    private val b = a.copy(id = "b", username = "bob", password = "fixture-b")
    private val servers = listOf(a, b)
    private fun connection(server: ServerConfig) = ServerConnection.from(server.url, server.username, server.password)

    @Test fun authoritativeOwnerControlsStatusAndConnectTargetDespiteSameUrl() {
        val binding = workspaceFileServerBinding(servers, "b", connection(b), setOf("b"), setOf("a"))
        assertEquals(b, binding.server)
        assertTrue(binding.connected)
        assertFalse(binding.connecting)
        val disconnected = workspaceFileServerBinding(servers, "b", connection(b), setOf("a"), setOf("b"))
        assertEquals(b, disconnected.server)
        assertFalse(disconnected.connected)
        assertTrue(disconnected.connecting)
    }

    @Test fun unknownNonblankOwnerNeverFallsBackToMatchingUrlOrCredentials() {
        val binding = workspaceFileServerBinding(servers, "deleted", connection(b), setOf("a", "b"), setOf("a", "b"))
        assertNull(binding.server)
        assertFalse(binding.connected)
        assertFalse(binding.connecting)
    }

    @Test fun staleCredentialsOrEndpointNeverOfferAConnectTargetForAnotherBinding() {
        for (conn in listOf(connection(a), connection(b.copy(url = "https://old-fixture.example")) )) {
            val binding = workspaceFileServerBinding(servers, "b", conn, setOf("b"), setOf("b"))
            assertNull(binding.server)
            assertFalse(binding.connected)
            assertFalse(binding.connecting)
        }
    }

    @Test fun legacyOwnerlessRoutesRequireUniqueEndpointAndCredentialMatch() {
        assertEquals(b, workspaceFileServerBinding(servers, "", connection(b)).server)
        assertNull(workspaceFileServerBinding(servers, "", ServerConnection.from(a.url)).server)
        assertNull(workspaceFileServerBinding(listOf(b, b.copy(id = "clone")), "", connection(b)).server)
    }
}
