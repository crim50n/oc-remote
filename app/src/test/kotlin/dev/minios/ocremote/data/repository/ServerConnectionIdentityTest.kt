package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.ServerConfig
import org.junit.Assert.*
import org.junit.Test

class ServerConnectionIdentityTest {
    @Test fun replacingEndpointCannotEnableAnOldScreenAndInvalidatesInFlightWork() {
        val repository = ServerConnectionStateRepository()
        val a = ServerConfig(id = "server", url = "http://a", username = "opencode", password = "first")
        val b = a.copy(url = "http://b", password = "second")
        val oldScreen = repository.connectedServerIdsFor(ServerConnection.from(a.url, a.username, a.password))
        val newScreen = repository.connectedServerIdsFor(ServerConnection.from(b.url, b.username, b.password))
        repository.updateConfigurations(listOf(a))
        repository.updateConnectedServerIds(setOf(a.id))
        val revision = repository.configurationRevision(a.id)
        assertEquals(setOf(a.id), oldScreen.value)
        assertTrue(newScreen.value.isEmpty())
        repository.updateConfigurations(listOf(b))
        assertTrue(oldScreen.value.isEmpty())
        assertTrue(newScreen.value.isEmpty())
        repository.updateConnectedServerIds(setOf(b.id))
        assertEquals(setOf(b.id), newScreen.value)
        assertNotEquals(revision, repository.configurationRevision(a.id))
        val replacedRevision = repository.configurationRevision(a.id)
        repository.updateConfigurations(listOf(b.copy(name = "Renamed")))
        assertEquals(replacedRevision, repository.configurationRevision(a.id))
        repository.updateConfigurations(emptyList())
        assertTrue(newScreen.value.isEmpty())
    }
}
