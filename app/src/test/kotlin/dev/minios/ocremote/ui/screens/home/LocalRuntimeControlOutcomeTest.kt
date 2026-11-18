package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.data.repository.LocalHealthObservation
import dev.minios.ocremote.data.repository.parseLocalRuntimeSnapshot
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeControlOutcomeTest {
    @Test fun `dependency preparation failure remains visible after successful legacy discovery`() {
        val failed = HomeUiState().withLocalControlOutcome("Control upgrade was not acknowledged")
        val snapshot = parseLocalRuntimeSnapshot(Json,
            """{"schemaVersion":1,"installed":true,"source":"legacy","version":"1.19.3","channel":"v1","integrity":"ok","busy":false,"controllerReady":false,"legacyLauncher":true,"running":"stopped"}""")
        assertEquals(LocalRuntimeRecovery.STOPPED, localRuntimeRecovery(snapshot, LocalHealthObservation(false)))
        val refreshed = failed.copy(localControl = failed.localControl.copy(installed = snapshot.installation)).withLocalControlProbeMessage(null)
        assertEquals(failed.localControlMessage, refreshed.localControlMessage)
        assertTrue(refreshed.localControl.usesLegacyControl)
    }

    @Test fun `failed update plus stopped read retains outcome until explicit next action`() {
        val failed = HomeUiState().withLocalControlOutcome("Update result is uncertain")
        val snapshot = parseLocalRuntimeSnapshot(Json,
            """{"schemaVersion":1,"installed":true,"source":"managed","version":"1.19.3","channel":"v1","integrity":"ok","busy":false,"running":"stopped"}""")
        assertEquals(LocalRuntimeRecovery.STOPPED, localRuntimeRecovery(snapshot, LocalHealthObservation(false)))
        val refreshed = failed.withLocalControlProbeMessage(null)
        assertEquals("Update result is uncertain", refreshed.localControlMessage)
        assertEquals("Update result is uncertain", refreshed.withLocalControlProbeMessage("External process running").localControlMessage)
        val checkedExplicitly = refreshed.withLocalControlOutcome(null).withLocalControlProbeMessage(null)
        assertNull(checkedExplicitly.localControlOutcomeMessage)
        assertNull(checkedExplicitly.localControlMessage)
    }
    @Test fun `http refusal never establishes that an existing legacy process stopped`() {
        val snapshot = parseLocalRuntimeSnapshot(Json,
            """{"schemaVersion":1,"installed":true,"source":"legacy","version":"1.18.4","channel":"v1","integrity":"ok","busy":false,"controllerReady":false,"legacyLauncher":true,"running":"unknown"}""")
        val rejected = LocalHealthObservation(false, httpStatus = 401)
        assertEquals(LocalRuntimeRecovery.UNAVAILABLE, localRuntimeRecovery(snapshot, rejected))
        assertEquals(LocalRuntimeRecovery.RUNNING, localRuntimeRecovery(snapshot.copy(runningState = "running"), rejected))
        assertEquals(LocalRuntimeRecovery.STOPPED, localRuntimeRecovery(snapshot.copy(runningState = "stopped"), rejected))
    }

}
