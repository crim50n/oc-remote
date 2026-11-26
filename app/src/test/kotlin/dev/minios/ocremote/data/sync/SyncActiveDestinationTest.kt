package dev.minios.ocremote.data.sync

import dev.minios.ocremote.data.repository.SyncBackend
import dev.minios.ocremote.data.repository.requireActiveSyncRestoreSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncActiveDestinationTest {
    @Test fun restoreDefaultsToTheActiveDestinationAndAcceptsOnlyAnExplicitMatch() {
        for (active in SyncBackend.entries.filterNot { it == SyncBackend.NONE }) {
            assertEquals(active, requireActiveSyncRestoreSource(active, null))
            assertEquals(active, requireActiveSyncRestoreSource(active, active))
            for (inactive in SyncBackend.entries.filterNot { it == active }) {
                assertThrows(IllegalArgumentException::class.java) {
                    requireActiveSyncRestoreSource(active, inactive)
                }
            }
        }
    }

    @Test fun restoreCannotSelectADestinationWhenSyncIsDisconnected() {
        for (requested in listOf<SyncBackend?>(null) + SyncBackend.entries) {
            assertThrows(IllegalArgumentException::class.java) {
                requireActiveSyncRestoreSource(SyncBackend.NONE, requested)
            }
        }
    }
}
