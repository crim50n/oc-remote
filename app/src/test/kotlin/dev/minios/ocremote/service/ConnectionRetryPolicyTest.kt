package dev.minios.ocremote.service

import dev.minios.ocremote.domain.model.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRetryPolicyTest {
    @Test
    fun `failed connection stops after fifteen minutes`() {
        val startedAt = 1_000L

        assertFalse(hasFailedConnectionTimedOut(startedAt, startedAt + FAILED_CONNECTION_TIMEOUT_MS - 1))
        assertTrue(hasFailedConnectionTimedOut(startedAt, startedAt + FAILED_CONNECTION_TIMEOUT_MS))
    }

    @Test
    fun `duplicate profile IDs are excluded before owner lookup and auto connect`() {
        val duplicate = ServerConfig(id = "ambiguous", url = "https://shared.test")
        val enabledDuplicate = duplicate.copy(autoConnect = true, password = "different")
        val unique = duplicate.copy(id = "unique", autoConnect = true)

        for (records in listOf(
            listOf(duplicate, enabledDuplicate, unique),
            listOf(enabledDuplicate, duplicate, unique),
            listOf(enabledDuplicate, enabledDuplicate, unique),
        )) {
            val accepted = unambiguousSavedProfiles(records)

            assertNull(accepted[duplicate.id])
            assertNull(exactSavedConnectionOwner(enabledDuplicate, accepted.values))
            assertEquals(listOf(unique), accepted.values.filter { it.autoConnect })
        }
    }
}
