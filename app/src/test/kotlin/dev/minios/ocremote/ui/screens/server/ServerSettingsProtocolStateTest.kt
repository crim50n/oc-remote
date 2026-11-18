package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerSettingsProtocolStateTest {
    private val a = ServerConfig("server", "https://a.example", password = "a")
    private val b = a.copy(password = "b")
    private val conn = ServerConnection.from(a.url, a.username, a.password)

    @Test fun unknownOfflineAndLoadingFailClosedWithoutOpeningAnyDialog() = runTest {
        val connections = ServerConnectionStateRepository().apply { updateConfigurations(listOf(a)) }
        val result = CompletableDeferred<ServerProtocol>()
        var reads = 0
        val navigation = ServerSettingsProtocolState(backgroundScope, connections, a.id, conn, { null }) {
            reads++
            result.await()
        }
        runCurrent()
        assertEquals(0, reads)
        assertNull(navigation.state.value.protocol)
        assertFalse(navigation.state.value.v1)
        assertFalse(navigation.state.value.v2)

        connections.updateConnectedServerIds(setOf(a.id))
        runCurrent()
        assertEquals(1, reads)
        assertNull(navigation.state.value.protocol)
        result.complete(ServerProtocol.V1)
        runCurrent()
        assertTrue(navigation.state.value.v1)
        assertFalse(navigation.state.value.v2)
    }

    @Test fun confirmedOfflineProtocolIsScopedToEndpointAndCredentials() = runTest {
        val connections = ServerConnectionStateRepository().apply { updateConfigurations(listOf(a)) }
        var reads = 0
        val matching = ServerSettingsProtocolState(backgroundScope, connections, a.id, conn, { ServerProtocol.V2 }) {
            reads++; ServerProtocol.V2
        }
        val other = ServerSettingsProtocolState(backgroundScope, connections, a.id,
            ServerConnection.from(b.url, b.username, b.password), { null }) { reads++; ServerProtocol.V1 }
        runCurrent()
        assertTrue(matching.state.value.v2)
        assertNull(other.state.value.protocol)
        assertEquals(0, reads)
        connections.updateConfigurations(listOf(b))
        runCurrent()
        assertNull(matching.state.value.protocol)
        assertNull(other.state.value.protocol)
        assertEquals(0, reads)
    }

    @Test fun conflatedReconnectRefreshesWhileRetainingConfirmedVisibility() = runTest {
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(a)); updateConnectedServerIds(setOf(a.id))
        }
        val next = CompletableDeferred<ServerProtocol>()
        var reads = 0
        val navigation = ServerSettingsProtocolState(backgroundScope, connections, a.id, conn, { null }) {
            if (++reads == 1) ServerProtocol.V1 else next.await()
        }
        runCurrent()
        assertTrue(navigation.state.value.v1)
        connections.updateConnectedServerIds(emptySet())
        connections.updateConnectedServerIds(setOf(a.id))
        runCurrent()
        assertEquals(2, reads)
        assertTrue(navigation.state.value.v1)
        next.complete(ServerProtocol.V2)
        runCurrent()
        assertTrue(navigation.state.value.v2)
        connections.updateConnectedServerIds(emptySet())
        runCurrent()
        assertTrue(navigation.state.value.v2)
        assertEquals(2, reads)
    }

    @Test fun configurationAbaRejectsNonCooperativeOldProbeAndStartsFreshOne() = runTest {
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(a)); updateConnectedServerIds(setOf(a.id))
        }
        val old = CompletableDeferred<ServerProtocol>()
        var current: (() -> Boolean)? = null
        var reads = 0
        val navigation = ServerSettingsProtocolState(backgroundScope, connections, a.id, conn, { null }) { accepted ->
            if (++reads == 1) {
                current = accepted
                withContext(NonCancellable) { old.await() }
            } else ServerProtocol.V1
        }
        runCurrent()
        connections.updateConfigurations(listOf(b))
        connections.updateConfigurations(listOf(a))
        connections.updateConnectedServerIds(setOf(a.id))
        // Revision guards work before the observer gets a chance to cancel the old coroutine.
        assertFalse(current!!.invoke())
        runCurrent()
        assertEquals(2, reads)
        assertTrue(navigation.state.value.v1)
        old.complete(ServerProtocol.V2)
        runCurrent()
        assertTrue(navigation.state.value.v1)
    }

    @Test fun disconnectCancelsHeldProbeAndLateResultCannotPublish() = runTest {
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(a)); updateConnectedServerIds(setOf(a.id))
        }
        val old = CompletableDeferred<ServerProtocol>()
        val navigation = ServerSettingsProtocolState(backgroundScope, connections, a.id, conn, { null }) {
            withContext(NonCancellable) { old.await() }
        }
        runCurrent()
        connections.updateConnectedServerIds(emptySet())
        runCurrent()
        old.complete(ServerProtocol.V2)
        runCurrent()
        assertNull(navigation.state.value.protocol)
    }

    @Test fun metadataAndOtherConnectionsDoNotRestartProbeOrResetVisibility() = runTest {
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(a)); updateConnectedServerIds(setOf(a.id))
        }
        var reads = 0
        val navigation = ServerSettingsProtocolState(backgroundScope, connections, a.id, conn, { null }) {
            reads++; ServerProtocol.V2
        }
        runCurrent()
        val confirmed = navigation.state.value
        repeat(5) {
            connections.updateConfigurations(listOf(a.copy(name = "Renamed $it", isHealthy = it % 2 == 0)))
            connections.updateConnectedServerIds(setOf(a.id, "other-$it"))
            runCurrent()
            assertSame(confirmed, navigation.state.value)
        }
        assertEquals(1, reads)
    }

    @Test fun initialProbeFailureStaysUnknownAndReconnectCanRecover() = runTest {
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(a)); updateConnectedServerIds(setOf(a.id))
        }
        var reads = 0
        val navigation = ServerSettingsProtocolState(backgroundScope, connections, a.id, conn, { null }) {
            if (++reads == 1) throw java.io.IOException("Offline")
            ServerProtocol.V2
        }
        runCurrent()
        assertNull(navigation.state.value.protocol)
        connections.updateConnectedServerIds(emptySet())
        connections.updateConnectedServerIds(setOf(a.id))
        runCurrent()
        assertTrue(navigation.state.value.v2)
        assertEquals(2, reads)
    }
}
