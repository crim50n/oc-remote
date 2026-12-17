package dev.minios.ocremote.service

import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.domain.model.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTransportLifecycleTest {
    private val remote = ServerConfig("push", "https://example.test", localConnectionRevision = "revision")

    @Test fun pushReadyProfileSuspendsOnlyWhileAppIsBackgrounded() {
        val ready = setOf(remote.id)
        assertEquals(ConnectionTransport.FOREGROUND_SSE, connectionTransport(remote, true, ready))
        assertEquals(ConnectionTransport.PUSH, connectionTransport(remote, false, ready))
        assertEquals(ConnectionTransport.FOREGROUND_SSE, connectionTransport(remote, true, ready))
    }

    @Test fun mixedAndManagedLocalProfilesKeepBackgroundFallback() {
        val fallback = remote.copy(id = "sse")
        val local = remote.copy(id = "local", url = LocalServerManager.LOCAL_SERVER_URL + "/")
        val ready = setOf(remote.id, local.id)
        assertEquals(ConnectionTransport.PUSH, connectionTransport(remote, false, ready))
        for (profile in listOf(fallback, local)) {
            assertEquals(ConnectionTransport.BACKGROUND_SSE, connectionTransport(profile, false, ready))
            assertEquals(ConnectionTransport.BACKGROUND_SSE, connectionTransport(profile, true, ready))
        }
        assertEquals(ConnectionTransport.BACKGROUND_SSE, connectionTransport(remote, false, emptySet()))
    }

    @Test fun coldRestoreRespectsExactManualRevisionAndExplicitDisconnect() {
        assertTrue(restoresConnectionIntent(remote, "revision", explicitlyDisconnected = false))
        assertFalse(restoresConnectionIntent(remote, "old", explicitlyDisconnected = false))
        assertFalse(restoresConnectionIntent(remote, null, explicitlyDisconnected = false))
        assertFalse(restoresConnectionIntent(remote.copy(localConnectionRevision = null), null, false))
        assertFalse(restoresConnectionIntent(remote, "revision", explicitlyDisconnected = true))
        val auto = remote.copy(autoConnect = true)
        assertTrue(restoresConnectionIntent(auto, null, explicitlyDisconnected = false))
        assertFalse(restoresConnectionIntent(auto, null, explicitlyDisconnected = true))
    }

    @Test fun coldRestoreDoesNotReplayAManuallyStartedLocalRuntime() {
        val local = remote.copy(url = LocalServerManager.LOCAL_SERVER_URL)
        assertFalse(restoresConnectionIntent(local, "revision", explicitlyDisconnected = false))
    }
}
