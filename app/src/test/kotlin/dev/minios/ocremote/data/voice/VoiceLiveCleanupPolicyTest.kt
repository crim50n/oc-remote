package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceLiveCleanupPolicyTest {
    private fun key() = PhoneVoiceKey.fromUserInput("cleanup-fixture-key".toCharArray())
    private fun assertClosed(key: PhoneVoiceKey) {
        try { key.authorization(); fail("Key should be erased after cleanup") }
        catch (error: PhoneVoiceKeyFailure) { assertEquals(PhoneVoiceKeyFailure.Reason.CLOSED, error.reason) }
    }

    @Test fun slowSuccessfulHangupCanFinishAfterFormerFiveSecondLimit() = runTest {
        val cleanup = VoiceLiveCleanup { delay(6_000); VoiceLiveHangupResult.ACCEPTED }
        val result = cleanup.close()
        assertEquals(6_000L, currentTime)
        assertEquals(VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, result.outcome)
        assertEquals(1, result.attempts)
        assertNull(result.diagnostic)
    }

    @Test fun missingAcknowledgementsExhaustTwoBoundedAttemptsAndRemainUnconfirmed() = runTest {
        var attempts = 0
        val cleanup = VoiceLiveCleanup { attempts++; awaitCancellation() }
        val result = cleanup.close()
        assertEquals(30_500L, currentTime)
        assertEquals(2, attempts)
        assertEquals(VoiceLiveCleanupOutcome.UNCONFIRMED, result.outcome)
        assertEquals(VoiceStage.CLEANUP, result.diagnostic?.stage)
        assertEquals(VoiceFault.TIMEOUT, result.diagnostic?.fault)
    }

    @Test fun cancelledMediaKeepsCredentialThroughTimeoutAndSafeRetry() = runTest {
        val key = key()
        var attempts = 0
        var result: VoiceLiveCleanupResult? = null
        val cleanup = VoiceLiveCleanup {
            attempts++
            assertEquals("Bearer cleanup-fixture-key", key.authorization())
            if (attempts == 1) awaitCancellation()
            delay(20)
            VoiceLiveHangupResult.ACCEPTED
        }
        val ticket = VoiceTicket("webrtc", release = { result = cleanup.close() })
        val owner = launch {
            try { awaitCancellation() }
            finally { ticket.close(); key.close() }
        }
        runCurrent(); owner.cancel(); runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(15_000); runCurrent()
        assertFalse(owner.isCompleted)
        assertEquals("Bearer cleanup-fixture-key", key.authorization())
        advanceTimeBy(520); runCurrent()
        owner.join()
        assertClosed(key)
        assertEquals(2, attempts)
        assertEquals(VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, result?.outcome)
        assertEquals(15_520L, currentTime)
    }

    @Test fun simultaneousAndCancelledClosersWaitForOneReleaseBeforeErasingTheKey() = runTest {
        val key = key()
        var releases = 0
        var secondFinished = false
        val ticket = VoiceTicket("webrtc", release = {
            releases++
            delay(6_000)
            assertEquals("Bearer cleanup-fixture-key", key.authorization())
        })
        val first = launch { ticket.close() }
        runCurrent()
        val second = launch {
            ticket.close()
            key.close()
            secondFinished = true
        }
        runCurrent(); second.cancel(); runCurrent()
        advanceTimeBy(5_999); runCurrent()
        assertFalse(secondFinished)
        assertEquals("Bearer cleanup-fixture-key", key.authorization())
        advanceTimeBy(1); runCurrent()
        first.join(); second.join()
        assertTrue(secondFinished)
        assertClosed(key)
        ticket.close()
        assertEquals(1, releases)
    }

    @Test fun transientFailureThenSuccessUsesOnlyTwoCleanupAttempts() = runTest {
        var attempts = 0
        val cleanup = VoiceLiveCleanup {
            attempts++
            if (attempts == 1) throw IOException("private credential and provider URL")
            VoiceLiveHangupResult.ACCEPTED
        }
        val result = cleanup.close()
        assertEquals(500L, currentTime)
        assertEquals(2, attempts)
        assertEquals(VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, result.outcome)
        assertFalse(result.fields().contains("private"))
    }

    @Test fun exhaustedNetworkFailureKeepsSafeFinalDiagnostic() = runTest {
        val result = VoiceLiveCleanup { throw IOException("private credential and provider URL") }.close()
        assertEquals(VoiceLiveCleanupOutcome.UNCONFIRMED, result.outcome)
        assertEquals(2, result.attempts)
        assertEquals(VoiceFault.NETWORK, result.diagnostic?.fault)
        assertFalse(result.fields().contains("private"))
    }

    @Test fun terminalAuthAndTlsFailuresAreNeverRetried() = runTest {
        for (failure in listOf(
            voiceHttpFailure(401, VoiceStage.CLEANUP),
            voiceHttpFailure(403, VoiceStage.CLEANUP),
            javax.net.ssl.SSLException("private peer"),
        )) {
            var attempts = 0
            val result = VoiceLiveCleanup { attempts++; throw failure }.close()
            assertEquals(1, attempts)
            assertEquals(VoiceLiveCleanupOutcome.UNCONFIRMED, result.outcome)
            assertEquals(0L, currentTime)
            assertFalse(result.fields().contains("private"))
        }
    }

    @Test fun transientHttpCanRetryButExhaustedBillingCannot() = runTest {
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            var attempts = 0
            val cleanup = VoiceLiveCleanup {
                if (++attempts == 1) throw voiceHttpFailure(status, VoiceStage.CLEANUP)
                VoiceLiveHangupResult.ALREADY_ABSENT
            }
            assertEquals(VoiceLiveCleanupOutcome.ALREADY_ABSENT, cleanup.close().outcome)
            assertEquals(2, attempts)
        }
        var attempts = 0
        val result = VoiceLiveCleanup {
            attempts++
            throw VoiceFailure(VoiceFailure.Reason.UNAVAILABLE, VoiceDiagnostic(
                VoiceStage.CLEANUP, VoiceFault.QUOTA, httpStatus = 429, providerCode = "insufficient_quota"))
        }.close()
        assertEquals(1, attempts)
        assertEquals(VoiceLiveCleanupOutcome.UNCONFIRMED, result.outcome)
    }

    @Test fun actualFinalizationCannotBeOverwrittenByALateHttpFailure() = runTest {
        lateinit var cleanup: VoiceLiveCleanup
        cleanup = VoiceLiveCleanup {
            cleanup.confirmFinalized()
            throw IOException("late HTTP failure")
        }
        val result = cleanup.close()
        assertEquals(VoiceLiveCleanupOutcome.SESSION_CLOSED, result.outcome)
        assertEquals(1, result.attempts)
        assertNull(result.diagnostic)
    }
}
