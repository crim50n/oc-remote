package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeStopTest {
    private val installation = LocalRuntimeInstallation("1.19.3", LocalServerChannel.V1, "managed")
    private val stopped = LocalRuntimeSnapshot(installation, null, "stopped")

    @Test fun `rejected stop with bad health cannot authorize stopped state or Start`() = runTest {
        var probes = 0
        val result = verifyLocalRuntimeStop(1_000, { true }, { false }, { probes++; stopped }, {
            probes++; LocalHealthObservation(false)
        })
        assertEquals(LocalStopOutcome.UNACKNOWLEDGED, result.outcome)
        assertNull(result.snapshot)
        assertEquals(0, probes)
        assertFalse(LocalRuntimeControlState(installed = installation, processState = result.snapshot?.runningState ?: "unknown").canStart)
    }

    @Test fun `acknowledged stop plus auth or network failure cannot replace authoritative process absence`() = runTest {
        for (state in listOf("owned", "unknown")) {
            val result = verifyLocalRuntimeStop(1_000, { true }, { true }, { stopped.copy(runningState = state) }, {
                LocalHealthObservation(false)
            })
            assertEquals(LocalStopOutcome.TIMEOUT, result.outcome)
            assertNull(result.snapshot)
            assertFalse(LocalRuntimeControlState(installed = installation, processState = result.snapshot?.runningState ?: "unknown").canStart)
        }
    }

    @Test fun `acknowledged stop requires absent process and unhealthy HTTP rechecked before enabling Start`() = runTest {
        var snapshots = 0
        val result = verifyLocalRuntimeStop(1_000, { true }, { true }, { snapshots++; stopped }, { LocalHealthObservation(false) })
        assertEquals(LocalStopOutcome.STOPPED, result.outcome)
        assertEquals(2, snapshots)
        assertTrue(LocalRuntimeControlState(installed = result.snapshot!!.installation, processState = result.snapshot.runningState).canStart)
    }

    @Test fun `replacement listener or owner while stop health is in flight never publishes stopped`() = runTest {
        var reads = 0
        val result = verifyLocalRuntimeStop(1_000, { true }, { true }, {
            if (reads++ == 0) stopped else stopped.copy(runningState = "owned")
        }, { LocalHealthObservation(false) })
        assertEquals(LocalStopOutcome.TIMEOUT, result.outcome)
        assertNull(result.snapshot)
        val healthy = verifyLocalRuntimeStop(1_000, { true }, { true }, { stopped }, { LocalHealthObservation(true, "1.19.3") })
        assertEquals(LocalStopOutcome.TIMEOUT, healthy.outcome)
    }

    @Test fun `configuration ABA during stop acknowledgement retires result`() = runTest {
        var revision = 0L
        val result = verifyLocalRuntimeStop(1_000, { revision == 0L }, { revision = 2; true }, { stopped }, { LocalHealthObservation(false) })
        assertEquals(LocalStopOutcome.STALE, result.outcome)
        assertNull(result.snapshot)
    }

    @Test fun `lost stop callback times out without authorizing process absence`() = runTest {
        val result = verifyLocalRuntimeStop(1_000, { true }, { CompletableDeferred<Boolean>().await() }, { stopped }, { LocalHealthObservation(false) })
        assertEquals(LocalStopOutcome.TIMEOUT, result.outcome)
        assertNull(result.snapshot)
    }
}
