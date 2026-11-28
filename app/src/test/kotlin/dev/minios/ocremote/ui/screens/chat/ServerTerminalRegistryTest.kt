package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerTerminalRegistryTest {
    private class FakeWorkspace {
        var available = false
        var detachCount = 0
        val tabs = mutableListOf<String>()
    }

    private val registry = TerminalWorkspaceRegistry<FakeWorkspace>(
        setAvailable = { workspace, available -> workspace.available = available },
        detach = {
            it.detachCount++
            it.available = false
        },
    )

    private val original = ServerConfig(
        id = "server",
        url = "http://192.0.2.1:4096",
        password = "fixture-original",
        localConnectionRevision = "first",
    )

    private fun workspace(server: ServerConfig = original, scope: String? = null): FakeWorkspace =
        registry.workspaceFor(server, scope) { FakeWorkspace() }

    @Test
    fun `availability reaches all scopes of the exact profile including scopes created after connect`() {
        val otherProfile = original.copy(password = "different", localConnectionRevision = "second")
        val mismatchedConnection = original.copy(password = "mismatched")
        val otherRevision = original.copy(localConnectionRevision = "restored")
        val otherId = original.copy(id = "different")
        val root = workspace()
        val existing = workspace(scope = "checkout-one")
        val otherWorkspaces = listOf(otherProfile, mismatchedConnection, otherRevision, otherId).map { workspace(it) }
        val job = Job()

        registry.connectionStarted(original, job)
        assertFalse(root.available)
        registry.setServerAvailable(original, job, true)

        assertTrue(root.available)
        assertTrue(existing.available)
        assertTrue(workspace(scope = "checkout-two").available)
        assertTrue(otherWorkspaces.none { it.available })
        assertFalse(workspace(otherProfile, "new-other-scope").available)
    }

    @Test
    fun `password-only edit retires disconnected workspaces without losing an early new scope`() {
        val root = workspace()
        val extra = workspace(scope = "checkout")
        root.tabs += "existing PTY"
        val oldJob = Job()
        registry.connectionStarted(original, oldJob)
        registry.setServerAvailable(original, oldJob, true)
        registry.connectionStopped(original, oldJob)
        assertFalse(root.available)
        assertEquals(0, root.detachCount)

        val updated = original.copy(password = "fixture-edited", localConnectionRevision = "second")
        val current = workspace(updated)
        registry.retireChangedProfiles(listOf(original), listOf(updated))
        // Repeated notifications can come from the save action, Home, and the service.
        registry.retireProfile(original)

        assertEquals(1, root.detachCount)
        assertEquals(1, extra.detachCount)
        assertEquals(listOf("existing PTY"), root.tabs)
        assertSame(current, workspace(updated))
        assertEquals(0, current.detachCount)

        val newJob = Job()
        registry.connectionStarted(updated, newJob)
        registry.setServerAvailable(updated, newJob, true)
        registry.connectionStarted(original, oldJob)
        registry.setServerAvailable(original, oldJob, true)
        registry.connectionStopped(original, oldJob)

        val stale = workspace()
        assertNotSame(root, stale)
        assertEquals(1, stale.detachCount)
        assertFalse(root.available)
        assertFalse(stale.available)
        assertTrue(current.available)
    }

    @Test
    fun `same profile keeps tabs through stream failure and rejected callbacks from a replaced job`() {
        val terminal = workspace()
        terminal.tabs += "existing PTY"
        val firstJob = Job()
        val nextJob = Job()
        registry.connectionStarted(original, firstJob)
        registry.setServerAvailable(original, firstJob, true)
        registry.setServerAvailable(original, firstJob, false)
        assertFalse(terminal.available)
        registry.setServerAvailable(original, firstJob, true)
        assertTrue(terminal.available)

        val renamed = original.copy(name = "Renamed", autoConnect = true, lastConnected = 20)
        registry.retireChangedProfiles(listOf(original), listOf(renamed))
        registry.connectionStarted(renamed, nextJob)
        registry.setServerAvailable(original, firstJob, true)
        assertFalse(terminal.available)
        registry.setServerAvailable(renamed, nextJob, true)
        registry.setServerAvailable(original, firstJob, false)
        registry.connectionStopped(original, firstJob)

        assertTrue(terminal.available)
        assertSame(terminal, workspace(renamed))
        assertEquals(listOf("existing PTY"), terminal.tabs)
        assertEquals(0, terminal.detachCount)

        registry.connectionStopped(renamed, nextJob)
        assertFalse(terminal.available)
        assertSame(terminal, workspace())
        assertEquals(0, terminal.detachCount)
    }

    @Test
    fun `deletion detaches tracked scopes without reviving them when the same endpoint is saved again`() {
        val otherServer = original.copy(id = "different")
        val retired = workspace()
        val unrelated = workspace(otherServer)
        registry.retireChangedProfiles(listOf(original, otherServer), listOf(otherServer))

        val restored = original.copy(localConnectionRevision = "restored")
        val job = Job()
        registry.connectionStarted(restored, job)
        registry.setServerAvailable(restored, job, true)

        assertEquals(1, retired.detachCount)
        assertFalse(retired.available)
        assertTrue(workspace(restored).available)
        assertFalse(workspace().available)
        assertEquals(0, unrelated.detachCount)
    }
}
