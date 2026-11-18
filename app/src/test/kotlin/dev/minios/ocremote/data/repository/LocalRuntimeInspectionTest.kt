package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.ui.screens.home.LocalRuntimeRecovery
import dev.minios.ocremote.ui.screens.home.localRuntimeRecovery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalRuntimeInspectionTest {
    @Test fun `denied permission rejected callbacks and timeout stay unavailable rather than missing`() = runTest {
        val scenarios: List<Pair<LocalRuntimeProbeFailure, suspend () -> String>> = listOf(
            LocalRuntimeProbeFailure.PERMISSION_DENIED to { throw SecurityException("fixture credential must not escape") },
            LocalRuntimeProbeFailure.COMMAND_REJECTED to { awaitLocalRuntimeCommand(100) { null } },
            LocalRuntimeProbeFailure.TIMEOUT to { awaitLocalRuntimeCommand(100) { CompletableDeferred<String?>().await() } },
            LocalRuntimeProbeFailure.INVALID_STATUS to { "running" },
            LocalRuntimeProbeFailure.INVALID_STATUS to { """{"schemaVersion":2,"installed":false}""" },
        )
        for ((reason, output) in scenarios) {
            val result = inspectLocalRuntime(Json, output)
            val failure = result.exceptionOrNull() as LocalRuntimeProbeException
            assertEquals(reason, failure.reason)
            assertEquals(localRuntimeIssue(failure).diagnostic(), failure.message)
            assertEquals(LocalRuntimeRecovery.UNAVAILABLE, localRuntimeRecovery(result.getOrNull(), LocalHealthObservation(false)))
            assertFalse(LocalRuntimeControlState().allows(LocalRuntimeMaintenance.INSTALL))
        }
    }

    @Test fun `late callback after timeout cannot change completed inspection or authorize start`() = runTest {
        val callback = CompletableDeferred<String?>()
        val result = inspectLocalRuntime(Json) { awaitLocalRuntimeCommand(100) { callback.await() } }
        callback.complete("""{"schemaVersion":1,"installed":false,"source":"missing","integrity":"missing","busy":false}""")
        assertEquals(LocalRuntimeProbeFailure.TIMEOUT, (result.exceptionOrNull() as LocalRuntimeProbeException).reason)
        assertNull(result.getOrNull())
        assertFalse(LocalRuntimeControlState().canStart)
    }

    @Test fun `inspection cancellation propagates and does not publish unavailable replacement`() = runTest {
        var published = false
        val job = launch {
            inspectLocalRuntime(Json) { awaitLocalRuntimeCommand(100) { CompletableDeferred<String?>().await() } }
            published = true
        }
        runCurrent()
        job.cancel()
        runCurrent()
        assertFalse(published)
    }
}
