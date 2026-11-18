package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeStartTest {
    private val attemptId = "c01dcafe-cafe-4000-8000-0123456789ab"
    private val owned = LocalRuntimeOwnedProcess(attemptId, LocalServerChannel.V1, "1.19.5", 123L, "987",
        "12345678-1234-1234-1234-123456789abc", "a".repeat(64), "v1")

    @Test fun `guard rejection after service dispatch cannot succeed from a healthy replacement major`() = runTest {
        var healthCalls = 0
        val result = verifyLocalRuntimeStart(attemptId, LocalServerChannel.V1, 2_000,
            acknowledgement = null, isCurrent = { true },
            observeOwnedProcess = { owned.copy(channel = LocalServerChannel.V2, version = "2.2.5") },
            observeHealth = { healthCalls++; LocalHealthObservation(true, "2.2.5") })
        assertEquals(LocalStartOutcome.UNACKNOWLEDGED, result.outcome)
        assertNull(result.process)
        assertEquals(0, healthCalls)
    }

    @Test fun `healthy same major unmanaged listener cannot acknowledge a start`() = runTest {
        var healthCalls = 0
        val result = verifyLocalRuntimeStart(attemptId, LocalServerChannel.V1, 1_500,
            acknowledgement = owned, isCurrent = { true }, observeOwnedProcess = { null },
            observeHealth = { healthCalls++; LocalHealthObservation(true, "1.19.5") })
        assertEquals(LocalStartOutcome.TIMEOUT, result.outcome)
        assertEquals(0, healthCalls)
    }

    @Test fun `previous owned process is not acceptance for a new attempt`() = runTest {
        val result = verifyLocalRuntimeStart(attemptId, LocalServerChannel.V1, 1_500,
            acknowledgement = owned, isCurrent = { true }, observeOwnedProcess = { owned.copy(attemptId = "old-attempt") },
            observeHealth = { LocalHealthObservation(true, "1.19.5") })
        assertEquals(LocalStartOutcome.TIMEOUT, result.outcome)
    }

    @Test fun `captured config revision changed during readiness rejects even matching accepted process and health`() = runTest {
        val capturedRevision = 7L
        var currentRevision = capturedRevision
        val result = verifyLocalRuntimeStart(attemptId, LocalServerChannel.V1, 1_500,
            acknowledgement = owned, isCurrent = { currentRevision == capturedRevision }, observeOwnedProcess = { owned },
            observeHealth = {
                currentRevision++
                LocalHealthObservation(true, "1.19.5")
            })
        assertEquals(LocalStartOutcome.STALE, result.outcome)
        assertNull(result.process)
    }

    @Test fun `accepted exact attempt and matching health succeed for both majors`() = runTest {
        for ((channel, version) in listOf(LocalServerChannel.V1 to "1.19.5", LocalServerChannel.V2 to "2.2.5")) {
            val accepted = owned.copy(channel = channel, version = version, profile = channel.argument)
            var ownedReads = 0
            val result = verifyLocalRuntimeStart(attemptId, channel, 1_500,
                acknowledgement = accepted, isCurrent = { true }, observeOwnedProcess = { ownedReads++; accepted },
                observeHealth = { LocalHealthObservation(true, version) })
            assertEquals(LocalStartVerification(LocalStartOutcome.READY, accepted), result)
            assertEquals(2, ownedReads)
        }
    }

    @Test fun `same major but another HTTP patch version is not the owned process`() = runTest {
        val result = verifyLocalRuntimeStart(attemptId, LocalServerChannel.V1, 1_500,
            acknowledgement = owned, isCurrent = { true }, observeOwnedProcess = { owned },
            observeHealth = { LocalHealthObservation(true, "1.19.3") })
        assertEquals(LocalStartOutcome.TIMEOUT, result.outcome)
    }

    @Test fun `owner replacement while HTTP is in flight cannot publish ready`() = runTest {
        var reads = 0
        val result = verifyLocalRuntimeStart(attemptId, LocalServerChannel.V1, 1_500,
            acknowledgement = owned, isCurrent = { true },
            observeOwnedProcess = { if (reads++ == 0) owned else owned.copy(attemptId = "replacement") },
            observeHealth = { LocalHealthObservation(true, "1.19.5") })
        assertEquals(LocalStartOutcome.TIMEOUT, result.outcome)
    }

    @Test fun `another attempts success acknowledgement cannot accept this request`() = runTest {
        val result = verifyLocalRuntimeStart(attemptId, LocalServerChannel.V1, 1_500,
            acknowledgement = owned.copy(attemptId = "other-request"), isCurrent = { true }, observeOwnedProcess = { owned },
            observeHealth = { LocalHealthObservation(true, "1.19.5") })
        assertEquals(LocalStartOutcome.UNACKNOWLEDGED, result.outcome)
    }
}
