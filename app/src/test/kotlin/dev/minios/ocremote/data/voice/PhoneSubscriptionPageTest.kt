package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import java.net.Socket
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class PhoneSubscriptionPageTest {
    private fun attempt(listener: PhoneSubscriptionLoopback) =
        PhoneSubscriptionAttempt("expected-state", "nonce", "verifier", listener.redirect, "client")
    private suspend fun response(port: Int): ByteArray = withContext(Dispatchers.IO) {
        Socket("127.0.0.1", port).use { peer ->
            peer.soTimeout = 5000
            peer.getOutputStream().write("GET /auth/callback?state=expected-state&code=PRIVATE_CODE HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            peer.getInputStream().readBytes()
        }
    }
    @Test fun successIsNonEmptyUtf8PageAfterCommitNotBeforeIt(): Unit = runBlocking {
        PhoneSubscriptionLoopback(attemptTimeoutMs = 8000).use { listener ->
            val entered = CompletableDeferred<Unit>(); val commit = CompletableDeferred<Unit>()
            val page = PhoneSubscriptionPage(successTitle = "Аккаунт подключён", appPackage = "dev.minios.ocremote.debug")
            val accepted = async(Dispatchers.IO) { listener.receive(attempt(listener), page) {
                assertEquals("client" to "PRIVATE_CODE", it)
                entered.complete(Unit); commit.await(); true
            } }
            val reply = async(Dispatchers.IO) { response(URI(listener.redirect).port) }
            withTimeout(3000) { entered.await() }
            assertFalse(reply.isCompleted)
            commit.complete(Unit)
            val bytes = reply.await()
            val text = bytes.toString(Charsets.UTF_8)
            val body = text.substringAfter("\r\n\r\n")
            assertTrue(text.startsWith("HTTP/1.1 200"))
            assertTrue(text.contains("Content-Type: text/html; charset=utf-8"))
            assertTrue(text.contains("Cache-Control: no-store"))
            assertTrue(text.contains("Referrer-Policy: no-referrer"))
            assertTrue(text.contains("Content-Security-Policy:"))
            assertTrue(body.contains("Аккаунт подключён"))
            val returnLink = "intent://auth-return#Intent;scheme=dev.minios.ocremote.debug;package=dev.minios.ocremote.debug;end"
            assertTrue(body.contains("href=\"$returnLink\""))
            assertTrue(text.contains("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n"))
            for (secret in listOf("PRIVATE_CODE", "expected-state", "verifier", "nonce")) assertFalse(body.contains(secret))
            assertEquals("client" to "PRIVATE_CODE", accepted.await())
        }
    }
    @Test fun failedCompletionReturnsErrorPageAndDoesNotWaitForOrReplayAnotherGrant(): Unit = runBlocking {
        supervisorScope {
            PhoneSubscriptionLoopback(attemptTimeoutMs = 8000).use { listener ->
                var attempts = 0
                val accepted = async(Dispatchers.IO) { listener.receive(attempt(listener)) {
                    attempts++; throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE)
                } }
                val reply = response(URI(listener.redirect).port).toString(Charsets.UTF_8)
                assertTrue(reply.startsWith("HTTP/1.1 400"))
                assertTrue(reply.contains("Sign-in was not completed"))
                assertFalse(reply.contains("Account connected"))
                try { withTimeout(1000) { accepted.await() }; fail("Must terminate consumed grant") }
                catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.STORAGE, e.kind) }
                assertEquals(1, attempts)
            }
        }
    }
    @Test fun htmlEscapesCopyAndNeverLoadsRemoteResourcesOrExecutesJavascript() {
        val page = PhoneSubscriptionPage(successTitle = "<script>alert('x')</script>", appPackage = "evil\" onclick=evil")
        val body = page.html(PhoneSubscriptionPage.Result.SUCCESS)
        assertFalse(body.contains("<script>"))
        assertTrue(body.contains("&lt;script&gt;"))
        assertFalse(body.contains("href="))
        assertFalse(body.contains("http://")); assertFalse(body.contains("https://"))
    }
}
