package dev.minios.ocremote.service

import dev.minios.ocremote.data.repository.BackgroundDelivery
import org.junit.Assert.assertEquals
import org.junit.Test

class PushTransportTest {
    private val connected = setOf("live", "legacy")
    private val registered = setOf("live", "previous-profile")

    @Test fun automaticKeepsFallbackForLegacyAndNeverAdmitsDisconnectedRegistrations() {
        assertEquals(setOf("live"), backgroundPushServers(BackgroundDelivery.AUTO, true, connected, registered))
        assertEquals(emptySet<String>(), backgroundPushServers(BackgroundDelivery.AUTO, true, connected, emptySet()))
    }

    @Test fun pushOnlyNeverKeepsAnUnsupportedServerAliveButPersistentAlwaysDoes() {
        assertEquals(connected, backgroundPushServers(BackgroundDelivery.PUSH, true, connected, registered))
        assertEquals(emptySet<String>(), backgroundPushServers(BackgroundDelivery.PERSISTENT, true, connected, registered))
    }

    @Test fun changingToAnUnconfiguredBuildCannotSilentlyDisableSse() {
        for (mode in BackgroundDelivery.entries) {
            assertEquals(emptySet<String>(), backgroundPushServers(mode, false, connected, registered))
        }
    }
}
