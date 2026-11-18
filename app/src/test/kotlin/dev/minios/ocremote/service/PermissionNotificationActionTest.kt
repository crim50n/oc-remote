package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

internal fun permissionRecord(
    token: String = "6cb3c862-f4ce-44de-89fa-27887cecce20",
    serverId: String = "server-a",
    protocol: String = "V1",
    conn: ServerConnection = ServerConnection("https://permission.example", "Bearer fixture"),
) = PermissionNotificationRecord(token, serverId, "ses_shared", "per_shared", "/project", "workspace-a", protocol,
    permissionConnectionDigest(token, conn), "request-content", "process-a", 3, 1_000, listOf("git *"))

class PermissionNotificationActionTest {
    private val conn = ServerConnection("https://permission.example", "Bearer fixture")
    private class Store(record: PermissionNotificationRecord) : PermissionActionStore {
        val records = mutableMapOf(record.token to record)
        override fun get(token: String) = records[token]
        override fun remove(token: String) { records.remove(token) }
    }

    @Test fun simultaneousDifferentButtonsOnlySendTheFirstDecision() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val action = PermissionNotificationAction(store, { conn }, { true }, { true }, { _, decision ->
            sent += decision.wireValue
            entered.complete(Unit)
            release.await()
            true
        }, {})
        val first = async(start = CoroutineStart.UNDISPATCHED) { action.answer(record.token, PermissionNotificationDecision.ONCE) }
        entered.await()
        assertEquals(PermissionActionResult.DUPLICATE, action.answer(record.token, PermissionNotificationDecision.ALWAYS))
        assertEquals(PermissionActionResult.DUPLICATE, action.answer(record.token, PermissionNotificationDecision.REJECT))
        release.complete(Unit)
        assertEquals(PermissionActionResult.ANSWERED, first.await())
        assertEquals(listOf("once"), sent)
        assertEquals(PermissionActionResult.STALE, action.answer(record.token, PermissionNotificationDecision.ALWAYS))
        assertEquals(1, sent.size)
    }

    @Test fun networkFailureRetainsPendingAndReleasesTheGateForExplicitRetry() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        var calls = 0
        var removals = 0
        val action = PermissionNotificationAction(store, { conn }, { true }, { true }, { _, _ ->
            calls++
            if (calls == 1) throw IOException("Fixture outage")
            true
        }, { removals++ })
        assertEquals(PermissionActionResult.RETRY, action.answer(record.token, PermissionNotificationDecision.REJECT))
        assertNotNull(store.get(record.token))
        assertEquals(0, removals)
        assertEquals(PermissionActionResult.ANSWERED, action.answer(record.token, PermissionNotificationDecision.REJECT))
        assertEquals(1, removals)
    }

    @Test fun unsuccessfulHttpAcknowledgementDoesNotConsumePending() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        val action = PermissionNotificationAction(store, { conn }, { true }, { true }, { _, _ -> false }, { fail("Removed pending") })
        assertEquals(PermissionActionResult.RETRY, action.answer(record.token, PermissionNotificationDecision.ALWAYS))
        assertNotNull(store.get(record.token))
    }

    @Test fun alreadyResolvedAndDifferentRequestPayloadNeverSend() = runBlocking {
        for (isPending in listOf(false, true)) {
            val record = permissionRecord()
            val store = Store(record)
            val action = PermissionNotificationAction(store, { conn }, { true }, {
                if (isPending) store.remove(record.token) // SSE resolves/replaces while the REST read is in flight.
                isPending
            }, { _, _ -> fail("Stale mutation"); true }, { fail("Removed a new request") })
            assertEquals(PermissionActionResult.STALE, action.answer(record.token, PermissionNotificationDecision.ONCE))
        }
    }

    @Test fun configurationChangeDuringPendingReadIsRecheckedBeforeMutation() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        var valid = true
        val action = PermissionNotificationAction(store, { conn }, { valid }, { valid = false; true },
            { _, _ -> fail("Wrong-server mutation"); true }, {})
        assertEquals(PermissionActionResult.STALE, action.answer(record.token, PermissionNotificationDecision.ALWAYS))
        assertNull(store.get(record.token))
    }

    @Test fun twoServersWithClonedIdsUseIndependentGatesAndRecords() = runBlocking {
        val first = permissionRecord()
        val second = permissionRecord(token = "76711b28-b5d4-4dc5-9746-fdf536598561", serverId = "server-b")
        val store = Store(first).also { it.records[second.token] = second }
        val sent = mutableListOf<Pair<String, String>>()
        val action = PermissionNotificationAction(store, { conn }, { true }, { true }, { record, decision ->
            sent += record.serverId to decision.wireValue
            true
        }, {})
        assertEquals(PermissionActionResult.ANSWERED, action.answer(first.token, PermissionNotificationDecision.ONCE))
        assertEquals(PermissionActionResult.ANSWERED, action.answer(second.token, PermissionNotificationDecision.ALWAYS))
        assertEquals(listOf("server-a" to "once", "server-b" to "always"), sent)
    }

    @Test fun connectionIdentityIncludesEndpointAndAuthenticationButNotPresentation() {
        val record = permissionRecord()
        val conn = ServerConnection("https://permission.example", "Bearer fixture")
        assertEquals(record.connectionDigest, permissionConnectionDigest(record.token, conn))
        assertNotEquals(record.connectionDigest, permissionConnectionDigest(record.token, conn.copy(baseUrl = "https://other.example")))
        assertNotEquals(record.connectionDigest, permissionConnectionDigest(record.token, conn.copy(authHeader = "Bearer changed")))
        assertFalse(permissionActionIdentity(record.token, "once").contains("fixture"))
    }

    @Test fun invalidConfigurationsAndAbaFailClosedWhileDisconnectRetainsRetry() {
        val record = permissionRecord()
        val conn = ServerConnection("https://permission.example", "Bearer fixture")
        val snapshot = ServerConnectionSnapshot(true, true, 3, 8)
        fun check(connection: ServerConnection?, state: ServerConnectionSnapshot) =
            permissionNotificationScope(record, connection, state, "process-a", 1_100)
        assertEquals(PermissionNotificationScope.CURRENT, check(conn, snapshot))
        assertEquals(PermissionNotificationScope.STALE, check(null, snapshot))
        assertEquals(PermissionNotificationScope.STALE, check(conn.copy(authHeader = "changed"), snapshot))
        assertEquals(PermissionNotificationScope.STALE, check(conn, snapshot.copy(matchesConfiguration = false)))
        assertEquals(PermissionNotificationScope.STALE, check(conn, snapshot.copy(configurationRevision = 5)))
        assertEquals(PermissionNotificationScope.DISCONNECTED, check(conn, snapshot.copy(connected = false)))
        assertEquals(PermissionNotificationScope.CURRENT,
            permissionNotificationScope(record, conn, ServerConnectionSnapshot(true, false, 0, 0), "cold-process", 1_100))
        assertEquals(PermissionNotificationScope.STALE,
            permissionNotificationScope(record, conn, snapshot, "cold-process", 100_000_000))
    }

    @Test fun disconnectedValidationDoesNotReadOrConsumeTheRemoteRequest() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        val action = PermissionNotificationAction(store, { conn }, { error("Disconnected") },
            { fail("Read while offline"); false }, { _, _ -> fail("Mutation while offline"); false }, {})
        assertEquals(PermissionActionResult.RETRY, action.answer(record.token, PermissionNotificationDecision.ONCE))
        assertNotNull(store.get(record.token))
    }

    @Test fun failedPendingReadRetainsTheRequestWithoutPosting() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        val action = PermissionNotificationAction(store, { conn }, { true }, { throw IOException("HTTP 503") },
            { _, _ -> fail("Posted after failed lookup"); false }, {})
        assertEquals(PermissionActionResult.RETRY, action.answer(record.token, PermissionNotificationDecision.ONCE))
        assertNotNull(store.get(record.token))
    }

    @Test fun cancellationReleasesTheGateAndKeepsTheRequestForExplicitRetry() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        var wait = true
        val action = PermissionNotificationAction(store, { conn }, { true }, {
            if (wait) { entered.complete(Unit); hold.await() }
            true
        }, { _, _ -> true }, {})
        val first = async(start = CoroutineStart.UNDISPATCHED) { action.answer(record.token, PermissionNotificationDecision.ONCE) }
        entered.await()
        first.cancelAndJoin()
        assertNotNull(store.get(record.token))
        wait = false
        assertEquals(PermissionActionResult.ANSWERED, action.answer(record.token, PermissionNotificationDecision.REJECT))
    }

    @Test fun resolutionInTheFinalPrePostGuardDismissesWithoutRemovingAnotherPendingRequest() = runBlocking {
        val record = permissionRecord()
        val store = Store(record)
        val action = PermissionNotificationAction(store, { conn }, { true }, { true },
            { _, _ -> throw StalePermissionNotificationException() }, { fail("Removed another request") })
        assertEquals(PermissionActionResult.STALE, action.answer(record.token, PermissionNotificationDecision.ALWAYS))
        assertNull(store.get(record.token))
    }

    @Test fun allButtonIdentitiesRemainDistinctAcrossRequestsServersAndDecisions() {
        val tokens = listOf(permissionRecord().token, "76711b28-b5d4-4dc5-9746-fdf536598561", "4311ba2a-e01a-409d-8faf-e6b54c067123")
        val identities = tokens.flatMap { token -> PermissionNotificationDecision.entries.map { permissionActionIdentity(token, it.wireValue) } }
        assertEquals(9, identities.toSet().size)
    }
}
