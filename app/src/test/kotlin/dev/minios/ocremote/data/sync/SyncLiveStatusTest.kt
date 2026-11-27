package dev.minios.ocremote.data.sync

import dev.minios.ocremote.data.repository.BackendSyncState
import dev.minios.ocremote.data.repository.BackendSyncStatus
import dev.minios.ocremote.data.repository.SyncBackend
import dev.minios.ocremote.data.repository.SyncConfig
import dev.minios.ocremote.data.repository.SyncState
import dev.minios.ocremote.data.repository.SyncStatus
import dev.minios.ocremote.data.repository.withLiveSyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncLiveStatusTest {
    private val interrupted = SyncState(
        config = SyncConfig(primaryBackend = SyncBackend.GIST),
        gistState = BackendSyncState(status = BackendSyncStatus.SYNCING, lastSyncTimestamp = 42),
        status = SyncStatus.SYNCING,
    )

    @Test fun interruptedWorkDoesNotPretendToOwnALiveOperation() {
        val recovered = interrupted.withLiveSyncStatus(running = false)
        assertFalse(recovered.isSyncRunning)
        assertEquals(SyncStatus.IDLE, recovered.status)
        assertEquals(BackendSyncStatus.IDLE, recovered.gistState.status)
        assertEquals(interrupted.gistState.lastSyncTimestamp, recovered.gistState.lastSyncTimestamp)
        assertEquals(interrupted.config, recovered.config)
    }

    @Test fun liveOwnershipReportsForegroundOrBackgroundWorkAndKeepsAnInterruptedConflict() {
        val conflict = SyncConflictSummary("fixture", 1, 1, 2, 1, 2, emptyList(), false)
        val source = interrupted.copy(conflictSummary = conflict)
        val running = source.withLiveSyncStatus(running = true)
        assertTrue(running.isSyncRunning)
        assertEquals(SyncStatus.SYNCING, running.status)
        val recovered = running.withLiveSyncStatus(running = false)
        assertEquals(SyncStatus.CONFLICT, recovered.status)
        assertEquals(BackendSyncStatus.CONFLICT, recovered.gistState.status)
        assertEquals(conflict, recovered.conflictSummary)
    }
}
