package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.ServerConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.UUID

class PermissionReplyGateTest {
    private val connection = ServerConnection("https://gate.example", "Bearer fixture")

    @Test fun scopeIncludesServerFullAuthenticationSessionAndRequestWithoutReplayingDuplicates() = runBlocking {
        withTimeout(5_000) {
            val server = UUID.randomUUID().toString()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                PermissionReplyGate.runIfAvailable(server, connection, "session", "request") {
                    entered.complete(Unit)
                    release.await()
                    "once"
                }
            }
            entered.await()
            assertNull(PermissionReplyGate.runIfAvailable(server, connection, "session", "request") {
                fail("Conflicting always decision must not run or wait for replay")
                "always"
            })
            for ((id, conn, session, request) in listOf(
                Scope("other-$server", connection, "session", "request"),
                Scope(server, connection.copy(authHeader = "Bearer other"), "session", "request"),
                Scope(server, connection.copy(baseUrl = "https://other.example"), "session", "request"),
                Scope(server, connection, "other-session", "request"),
                Scope(server, connection, "session", "other-request"),
            )) {
                assertEquals("reject", PermissionReplyGate.runIfAvailable(id, conn, session, request) { "reject" })
            }
            release.complete(Unit)
            assertEquals("once", first.await())
        }
    }

    @Test fun failureAndCancellationReleaseTheGateForAnExplicitRetry() = runBlocking {
        withTimeout(5_000) {
            val server = UUID.randomUUID().toString()
            assertTrue(runCatching {
                PermissionReplyGate.runIfAvailable(server, connection, "session", "request") { throw IOException("Fixture") }
            }.isFailure)
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                PermissionReplyGate.runIfAvailable(server, connection, "session", "request") {
                    entered.complete(Unit)
                    hold.await()
                }
            }
            entered.await()
            pending.cancelAndJoin()
            assertEquals(true, PermissionReplyGate.runIfAvailable(server, connection, "session", "request") { true })
        }
    }

    private data class Scope(val server: String, val conn: ServerConnection, val session: String, val request: String)
}
