package dev.minios.ocremote.ui.screens.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import dev.minios.ocremote.data.repository.LocalHealthObservation
import dev.minios.ocremote.data.repository.LocalRuntimeOwnedProcess
import dev.minios.ocremote.data.repository.LocalRuntimeSnapshot
import dev.minios.ocremote.data.repository.LocalStartOutcome
import dev.minios.ocremote.data.repository.LocalStopOutcome
import dev.minios.ocremote.data.repository.verifyLocalRuntimeStart
import dev.minios.ocremote.data.repository.verifyLocalRuntimeStop
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalServerChannel
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalRuntimeRefreshQueueTest {
    @Test fun `late configuration during Start acknowledgement drains after lifecycle finally`() = lateSettingsDuringLifecycle(start = true)

    @Test fun `late configuration during Stop acknowledgement drains and rechecks stopped state`() = lateSettingsDuringLifecycle(start = false)

    private fun lateSettingsDuringLifecycle(start: Boolean) = runTest {
        var state = HomeUiState()
        val captured = state
        val acknowledgement = CompletableDeferred<Boolean>()
        var finishedFinally = false
        var probes = 0
        var published: Long? = null
        val installation = LocalRuntimeInstallation("1.19.3", LocalServerChannel.V1, "legacy")
        val stopped = LocalRuntimeSnapshot(installation, null, "stopped")
        val owned = LocalRuntimeOwnedProcess("start-held", LocalServerChannel.V1, "1.19.3", 42, "123",
            "12345678-1234-1234-1234-123456789abc", "a".repeat(64), "legacy-v1")
        lateinit var queue: LocalRuntimeRefreshQueue
        val lifecycle = LocalRuntimeLifecycle(this) { queue.drain() }
        queue = LocalRuntimeRefreshQueue(this, { !lifecycle.isActive }, {
            assertTrue(finishedFinally)
            assertFalse(lifecycle.isActive)
            probes++
            state = state.copy(localControl = state.localControl.copy(installed = installation, processState = stopped.runningState))
            published = state.localLaunchRevision
        }, {})
        lifecycle.launch {
            try {
                if (start) {
                    acknowledgement.await()
                    val result = verifyLocalRuntimeStart("start-held", LocalServerChannel.V1, 10_000, owned,
                        { state.isCurrentLocalLaunch(captured) }, { owned }, { LocalHealthObservation(true, "1.19.3") })
                    assertEquals(LocalStartOutcome.STALE, result.outcome)
                } else {
                    val result = verifyLocalRuntimeStop(10_000, { state.isCurrentLocalLaunch(captured) },
                        { acknowledgement.await() }, { stopped }, { LocalHealthObservation(false) })
                    assertEquals(LocalStopOutcome.STALE, result.outcome)
                }
            } finally {
                finishedFinally = true
            }
        }
        runCurrent()
        state = updateLocalLaunchConfiguration(state) { it.copy(localServerPassword = "late credentials") }
        queue.request()
        state = updateLocalLaunchConfiguration(state) { it.copy(localServerPassword = "") }
        queue.request()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(0, probes)
        assertNull(published)
        acknowledgement.complete(true)
        runCurrent()
        assertTrue(finishedFinally)
        assertEquals(1, probes)
        assertEquals(2L, published)
        assertTrue(state.localControl.canStart)
    }

    @Test fun `initial settings and ABA retire first result and coalesce one replacement`() = runTest {
        var state = HomeUiState()
        var probes = 0
        var publishedRevision: Long? = null
        val held = CompletableDeferred<Unit>()
        lateinit var queue: LocalRuntimeRefreshQueue
        queue = LocalRuntimeRefreshQueue(this, { true }, {
            val captured = state
            if (++probes == 1) held.await()
            if (!state.isCurrentLocalLaunch(captured)) queue.request()
            else publishedRevision = captured.localLaunchRevision
        }, {})
        queue.request()
        runCurrent()
        state = updateLocalLaunchConfiguration(state) { it.copy(localServerPassword = "late setting") }
        queue.request()
        state = updateLocalLaunchConfiguration(state) { it.copy(localServerPassword = "") }
        queue.request()
        assertEquals(1, probes)
        held.complete(Unit)
        runCurrent()
        assertEquals(2, probes)
        assertEquals(2L, publishedRevision)
    }

    @Test fun `cancelled discovery cannot retry into maintenance and later manual check works`() = runTest {
        var allowed = true
        var probes = 0
        var finished = 0
        val held = CompletableDeferred<Unit>()
        val queue = LocalRuntimeRefreshQueue(this, { allowed }, { if (++probes == 1) held.await() }, { finished++ })
        queue.request()
        runCurrent()
        queue.request()
        allowed = false
        queue.cancel()
        held.complete(Unit)
        runCurrent()
        assertEquals(1, probes)
        assertEquals(1, finished)
        queue.request()
        runCurrent()
        assertEquals(1, probes)
        allowed = true
        queue.request()
        runCurrent()
        assertEquals(2, probes)
        assertEquals(2, finished)
    }
}
