package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceRtcCloseHandshakeTest {
    private fun started() = VoiceRtcCloseHandshake(Json).also {
        assertEquals(VoiceRtcCloseHandshake.Message.FORWARD,
            it.receive("""{"type":"session.started"}""", active = true))
    }

    @Test fun endSuppressesOrdinaryEventsButAcceptsItsCloseAcknowledgement() = runTest {
        val handshake = started()
        var sends = 0
        val closing = launch { handshake.close(true, true) { sends++; true } }
        runCurrent()
        assertEquals(1, sends)
        assertFalse(closing.isCompleted)
        assertEquals(VoiceRtcCloseHandshake.Message.IGNORED,
            handshake.receive("""{"type":"response.output_text.delta","delta":"ignored"}""", active = false))
        assertEquals(VoiceRtcCloseHandshake.Message.IGNORED,
            handshake.receive("""{"type":"response.completed"}""", active = true))
        assertEquals(VoiceRtcCloseHandshake.Message.CLOSED,
            handshake.receive("""{"type":"session.closed"}""", active = false))
        runCurrent()
        assertTrue(closing.isCompleted)
        assertEquals(0L, currentTime)
        handshake.close(true, true) { sends++; true }
        assertEquals(1, sends)
    }

    @Test fun closedChannelOrPeerSettlesTheExistingHandshakeWithoutWaitingForTimeout() = runTest {
        val handshake = started()
        val closing = launch { handshake.close(true, true) { true } }
        runCurrent()
        handshake.transportClosed()
        runCurrent()
        assertTrue(closing.isCompleted)
        assertEquals(0L, currentTime)
        assertEquals(VoiceRtcCloseHandshake.Message.IGNORED,
            handshake.receive("""{"type":"session.started"}""", active = true))
    }

    @Test fun noAcknowledgementHasTheSameOneSecondBoundAsOpenCode() = runTest {
        val handshake = started()
        var sends = 0
        val closing = launch { handshake.close(true, true) { sends++; true } }
        runCurrent()
        advanceTimeBy(999); runCurrent()
        assertFalse(closing.isCompleted)
        advanceTimeBy(1); runCurrent()
        assertTrue(closing.isCompleted)
        assertEquals(1_000L, currentTime)
        assertEquals(1, sends)
    }

    @Test fun unstartedClosedAndNonLiveTransportsDoNotSendAGoodbye() = runTest {
        val cases = listOf(
            Triple(VoiceRtcCloseHandshake(Json), true, true),
            Triple(started(), false, true),
            Triple(started(), true, false),
            Triple(started().also { it.transportClosed() }, true, true),
            Triple(started().also { it.receive("""{"type":"session.closed"}""", true) }, true, true),
        )
        for ((handshake, live, open) in cases) handshake.close(live, open) { fail("Unexpected send"); true }
        assertEquals(0L, currentTime)
    }

    @Test fun rejectedSendDoesNotDelayResourceRelease() = runTest {
        val handshake = started()
        handshake.close(true, true) { false }
        assertEquals(0L, currentTime)
    }

    @Test fun cancelledOwnerStillReceivesCloseAcknowledgementBeforeReleasing() = runTest {
        val handshake = started()
        var released = false
        var sends = 0
        val owner = launch {
            try { awaitCancellation() }
            finally {
                handshake.close(true, true) { sends++; true }
                released = true
            }
        }
        runCurrent()
        owner.cancel()
        runCurrent()
        assertEquals(1, sends)
        assertFalse(released)
        handshake.receive("""{"type":"session.closed"}""", active = false)
        runCurrent()
        owner.join()
        assertTrue(released)
        assertEquals(0L, currentTime)
    }

    @Test fun onlySessionClosedConfirmsFinalizationAndItsConfirmationSurvivesTransportLoss() = runTest {
        var confirmations = 0
        val handshake = VoiceRtcCloseHandshake(Json) { confirmations++ }
        handshake.receive("""{"type":"session.started"}""", active = true)
        handshake.transportClosed()
        assertEquals(0, confirmations)
        handshake.receive("""{"type":"session.closed"}""", active = false)
        handshake.receive("""{"type":"session.closed"}""", active = false)
        handshake.transportClosed()
        assertEquals(1, confirmations)
    }
}
