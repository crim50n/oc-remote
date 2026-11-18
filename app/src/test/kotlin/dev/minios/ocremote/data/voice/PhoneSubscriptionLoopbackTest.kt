package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.net.URI

class PhoneSubscriptionLoopbackTest {
    private fun attempt(listener: PhoneSubscriptionLoopback) =
        PhoneSubscriptionAttempt("expected-state", "nonce", "verifier", listener.redirect, "issued-client")

    private suspend fun peer(port: Int, request: String?): String? = withContext(Dispatchers.IO) {
        Socket("127.0.0.1", port).use {
            it.soTimeout = 2000
            if (request != null) it.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            it.getInputStream().bufferedReader().readLine()
        }
    }
    private fun request(query: String, path: String = "/auth/callback") =
        "GET $path?$query HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"

    @Test fun closedStalledMalformedAndWrongStatePeersDoNotConsumeLegitimateCallback() = runBlocking {
        PhoneSubscriptionLoopback(attemptTimeoutMs = 5000, peerTimeoutMs = 100).use { listener ->
            val port = URI(listener.redirect).port
            val result = async(Dispatchers.IO) { listener.receive(attempt(listener)) }
            withContext(Dispatchers.IO) { Socket("127.0.0.1", port).close() }
            assertTrue(peer(port, null)!!.startsWith("HTTP/1.1 400")) // Stalled peer reaches its own deadline.
            assertTrue(peer(port, "BROKEN\r\n\r\n")!!.startsWith("HTTP/1.1 404"))
            assertTrue(peer(port, request("state=wrong&error=access_denied"))!!.startsWith("HTTP/1.1 400"))
            assertTrue(peer(port, request("state=expected-state&code=x&client_id=other"))!!.startsWith("HTTP/1.1 400"))
            assertTrue(peer(port, request("state=expected-state&code=legitimate"))!!.startsWith("HTTP/1.1 200"))
            assertEquals("issued-client" to "legitimate", result.await())
        }
    }

    @Test fun oauthDenialTerminatesOnlyAfterMatchingState() = runBlocking {
        supervisorScope {
            PhoneSubscriptionLoopback(attemptTimeoutMs = 3000, peerTimeoutMs = 100).use { listener ->
                val port = URI(listener.redirect).port
                val result = async(Dispatchers.IO) { listener.receive(attempt(listener)) }
                peer(port, request("state=wrong&error=access_denied"))
                assertTrue(result.isActive)
                peer(port, request("state=expected-state&error=access_denied"))
                try { result.await(); fail("Verified denial must terminate sign-in") }
                catch (e: PhoneSubscriptionFailure) { assertTrue(e.verifiedAuthorizationError) }
            }
        }
    }

    @Test fun overallDeadlineStillBoundsAttemptWithoutAnyValidCallback() = runBlocking {
        PhoneSubscriptionLoopback(attemptTimeoutMs = 150, peerTimeoutMs = 100).use { listener ->
            val started = System.nanoTime()
            try { listener.receive(attempt(listener)); fail("Attempt must expire") }
            catch (_: TimeoutCancellationException) { }
            assertTrue((System.nanoTime() - started) / 1_000_000 < 1500)
        }
    }

    @Test fun cancellationDuringPartialPeerReadPropagatesAndClosesOwnedListener() = runBlocking {
        val listener = PhoneSubscriptionLoopback(attemptTimeoutMs = 30_000, peerTimeoutMs = 5000)
        val port = URI(listener.redirect).port
        val receive = launch(start = CoroutineStart.UNDISPATCHED) { listener.use { it.receive(attempt(it)) } }
        withContext(Dispatchers.IO) {
            Socket("127.0.0.1", port).use {
                it.getOutputStream().write("GET /auth/callback".toByteArray())
                receive.cancel()
                withTimeout(1500) { receive.join() }
            }
        }
        assertTrue(receive.isCancelled)
        try { Socket("127.0.0.1", port).use { fail("Canceled listener must be closed") } }
        catch (_: java.io.IOException) { }
    }
}
