package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import javax.net.ssl.SSLHandshakeException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VoiceSocketConnectionTest {
    private class Socket : WebSocket {
        var queued = 0L
        var sends = 0
        var accepting = true
        var duringSend: () -> Unit = {}
        override fun request() = Request.Builder().url("https://api.openai.com/v1/realtime").build()
        override fun queueSize() = queued
        override fun send(text: String): Boolean { sends++; duringSend(); return accepting }
        override fun send(bytes: ByteString) = error("No binary sends expected")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }
    private fun response(socket: Socket, code: Int = 101) = Response.Builder().request(socket.request())
        .protocol(Protocol.HTTP_1_1).code(code).message("Synthetic").build()
    private fun setup() = voiceSetup(VoiceEngine.REALTIME, "gpt-realtime-mini", voiceSession(VoiceEngine.REALTIME, ""))
    private fun failure(block: () -> Unit): VoiceFailure {
        try { block(); fail("Expected socket failure") }
        catch (error: VoiceFailure) { return error }
        error("Unreachable")
    }

    @Test fun onOpenThenCloseBeforeInitialSetupRetainsCloseCodeInsteadOfGenericSendFailure() = runTest {
        val socket = Socket()
        val connection = VoiceSocketConnection(VoiceEngine.REALTIME) { true }
        connection.onOpen(socket, response(socket))
        connection.opened.await()
        connection.onClosing(socket, 1008, "PRIVATE_PROVIDER_PROSE")
        connection.onClosed(socket, 1000, "PRIVATE_LATER_REASON")
        val error = failure { connection.send(socket, setup()) }
        assertEquals(1008, error.diagnostic.socketCode)
        assertEquals(VoiceStage.SOCKET_RECEIVE, error.diagnostic.stage)
        assertEquals(0, socket.sends)
        assertFalse(error.stackTraceToString().contains("PRIVATE_"))
    }

    @Test fun onOpenThenHttpFailureBeforeSetupRetainsStatusAndAuthReason() = runTest {
        val socket = Socket()
        val connection = VoiceSocketConnection(VoiceEngine.REALTIME) { true }
        connection.onOpen(socket, response(socket))
        connection.opened.await()
        connection.onFailure(socket, SSLHandshakeException("PRIVATE_SECRET"), response(socket, 403))
        val error = failure { connection.send(socket, setup()) }
        assertEquals(VoiceFailure.Reason.AUTH, error.reason)
        assertEquals(403, error.diagnostic.httpStatus)
        assertEquals(VoiceFault.AUTH, error.diagnostic.fault)
        assertEquals(0, socket.sends)
        assertNull(error.cause)
    }

    @Test fun failureDuringRejectedSendRetainsUnchangedTlsCallbackWinner() {
        val socket = Socket().apply { accepting = false }
        val connection = VoiceSocketConnection(VoiceEngine.REALTIME) { true }
        connection.onOpen(socket, response(socket))
        socket.duringSend = { connection.onFailure(socket, SSLHandshakeException("PRIVATE_SECRET"), null) }
        val error = failure { connection.send(socket, setup()) }
        assertEquals(VoiceFault.TLS, error.diagnostic.fault)
        assertEquals(VoiceStage.SOCKET_RECEIVE, error.diagnostic.stage)
        assertNull(error.diagnostic.socketSendFailure) // The callback winner is thrown unchanged.
        assertFalse(error.stackTraceToString().contains("PRIVATE_SECRET"))
        assertEquals(1, socket.sends)
    }

    @Test fun queueLimitAndRejectedSendAreDistinctAndNeitherRetries() {
        for (overflow in listOf(true, false)) {
            val socket = Socket().apply { queued = if (overflow) 256 * 1024 + 1L else 0; accepting = false }
            val connection = VoiceSocketConnection(VoiceEngine.REALTIME) { true }
            val error = failure { connection.send(socket, setup()) }
            assertEquals(if (overflow) VoiceSocketSendFailure.QUEUE_LIMIT else VoiceSocketSendFailure.SEND_REJECTED,
                error.diagnostic.socketSendFailure)
            assertEquals(VoiceStage.SOCKET_SEND, error.diagnostic.stage)
            assertEquals(if (overflow) 0 else 1, socket.sends)
            failure { connection.send(socket, setup()) }
            assertEquals(if (overflow) 0 else 1, socket.sends)
        }
    }

    @Test fun staleGenerationCancelsRatherThanSendingOrReportingOldFailure() {
        val socket = Socket()
        var current = true
        val connection = VoiceSocketConnection(VoiceEngine.REALTIME) { current }
        connection.onClosed(socket, 1008, "PRIVATE")
        current = false
        try { connection.send(socket, setup()); fail() }
        catch (_: CancellationException) { }
        assertEquals(0, socket.sends)
    }

    @Test fun setupPayloadDoesNotSubstituteTheChosenMiniModelOrAddTextBackend() {
        val json = Json
        val realtime = voiceSession(VoiceEngine.REALTIME, "same instruction")
        val mini = voiceSetup(VoiceEngine.REALTIME, "gpt-realtime-mini", realtime)
        val working = voiceSetup(VoiceEngine.REALTIME, "gpt-realtime-2.1", realtime)
        assertEquals(working, mini)
        assertFalse(mini.toString().contains("delegation"))
        assertEquals(json.parseToJsonElement("""{"type":"session.update","session":$realtime}"""), mini)
    }

    @Test fun fallbackQueueOverflowFailsBoundedlyInsteadOfBlockingTheSocketReader() = runTest {
        val socket = Socket()
        val connection = VoiceSocketConnection(VoiceEngine.REALTIME) { true }
        repeat(33) { connection.onMessage(socket, "frame-$it") }
        assertEquals(VoiceFailure.Reason.PROTOCOL, connection.failure.await().reason)
        assertEquals(0, socket.sends)
        connection.events.cancel()
    }

    @Test fun productionEventCallbackDoesNotUseTheFallbackFrameQueue() = runTest {
        val socket = Socket()
        var observed = 0
        val connection = VoiceSocketConnection(VoiceEngine.REALTIME,
            onEvent = { _, _ -> observed++ }) { true }
        repeat(1000) { connection.onMessage(socket, "frame") }
        assertEquals(1000, observed)
        assertTrue(connection.events.tryReceive().isFailure)
        assertFalse(connection.failure.isCompleted)
        connection.events.cancel()
    }

    @Test fun callbackBetweenLocalErrorConstructionAndCasIsTheThrownAtomicWinner() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val socket = Socket().apply { accepting = false }
        val connection = VoiceSocketConnection(VoiceEngine.REALTIME,
            beforeSendFailureLatch = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }) { true }
        val sending = async(Dispatchers.Default) { failure { connection.send(socket, setup()) } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            connection.onFailure(socket, SSLHandshakeException("PRIVATE"), response(socket, 403))
        } finally { release.countDown() }
        val thrown = sending.await()
        assertSame(connection.failure.await(), thrown)
        assertEquals(VoiceFailure.Reason.AUTH, thrown.reason)
        assertEquals(403, thrown.diagnostic.httpStatus)
        assertEquals(1, socket.sends)
    }
}
