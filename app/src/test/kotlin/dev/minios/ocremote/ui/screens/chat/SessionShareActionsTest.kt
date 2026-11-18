package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.SessionUnshareNotConfirmedException
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionShareResult
import dev.minios.ocremote.domain.model.SseEvent
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SessionShareActionsTest {
    private val initial = SessionShareTarget(ServerConnection("https://fixture.example", null), 3, 4,
        "source", "/session", "/resolved-workspace", "workspace-a", 5)
    private val url = "https://public-fixture.example/s/public-id"
    private val session = Session("source", directory = "/session", workspaceId = "workspace-a", time = Session.Time(2, 3))
    private val published = SessionShareResult.Published(url, session.copy(share = Session.Share(url)))

    private fun fixtureTest(block: suspend CoroutineScope.() -> Unit): Unit = runBlocking {
        val job = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + job)
        try { scope.block() } finally { job.cancelAndJoin() }
    }

    @Test fun menuAndSlashCommandsShareOneMutationSlotAndReturnTheRealUrl(): Unit = fixtureTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val done = CompletableDeferred<SessionShareResult?>()
        var writes = 0
        var publications = 0
        val actions = SessionShareActions(this, { initial }, { target, unshare, current ->
            assertEquals(initial, target)
            assertFalse(unshare)
            assertTrue(current())
            writes++
            entered.complete(Unit)
            release.await()
            published
        }, { target, result ->
            assertEquals(initial, target)
            assertEquals(published, result)
            publications++
        })
        actions.execute(false) { done.complete(it) }
        entered.await()
        actions.execute(false) { fail("Duplicate share callback") }
        actions.execute(true) { fail("Unshare raced an active share") }
        assertEquals(1, writes)
        release.complete(Unit)
        assertEquals(published, withTimeout(5000) { done.await() })
        assertEquals(1, publications)
    }

    @Test fun everyWrongSessionConfigurationConnectionAndLocationEpochSuppressesCompletion(): Unit = fixtureTest {
        val changes: List<(SessionShareTarget) -> SessionShareTarget?> = listOf(
            { it.copy(sessionId = "other") }, { it.copy(connection = ServerConnection("https://other.example", null)) },
            { it.copy(configurationRevision = it.configurationRevision + 2) }, // configuration A -> B -> A
            { it.copy(connectionRevision = it.connectionRevision + 2) }, // disconnect -> reconnect
            { it.copy(locationRevision = it.locationRevision + 2) }, // workspace A -> B -> A
            { it.copy(requestDirectory = "/other") }, { it.copy(workspaceId = "workspace-b") }, { null },
        )
        for (change in changes) {
            var target: SessionShareTarget? = initial
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            val actions = SessionShareActions(this, { target }, { _, _, current ->
                entered.complete(Unit)
                release.await()
                assertFalse(current())
                returned.complete(Unit)
                published
            }, { _, _ -> fail("Stale share published") })
            actions.execute(false) { fail("Stale share reached clipboard/UI") }
            entered.await()
            target = change(initial)
            release.complete(Unit)
            returned.await()
            yield()
        }
    }

    @Test fun wrongSnapshotIdentityOrLocationCannotReachReducerOrSuccessCallback(): Unit = fixtureTest {
        for (wrong in listOf(session.copy(id = "other"), session.copy(directory = "/other"), session.copy(workspaceId = "other"))) {
            val done = CompletableDeferred<SessionShareResult?>()
            val actions = SessionShareActions(this, { initial }, { _, _, _ -> published.copy(session = wrong) },
                { _, _ -> fail("Foreign snapshot published") })
            actions.execute(false) { done.complete(it) }
            assertNull(withTimeout(5000) { done.await() })
        }
    }

    @Test fun cancellationPropagatesWithoutFailureCallbackAndReleasesSlot(): Unit = fixtureTest {
        var requests = 0
        val entered = CompletableDeferred<Unit>()
        val actions = SessionShareActions(this, { initial }, { _, _, _ ->
            requests++
            if (requests == 1) {
                entered.complete(Unit)
                throw CancellationException("cancelled transport")
            }
            published
        }, { _, _ -> })
        actions.execute(false) { fail("Cancellation became a result") }
        entered.await()
        yield()
        val done = CompletableDeferred<SessionShareResult?>()
        actions.execute(false) { done.complete(it) }
        assertEquals(published, withTimeout(5000) { done.await() })
        assertEquals(2, requests)
    }

    @Test fun successfulMutationAndPublicationFailureNeverCauseAutomaticReshare(): Unit = fixtureTest {
        var requests = 0
        val done = CompletableDeferred<SessionShareResult?>()
        val actions = SessionShareActions(this, { initial }, { _, _, _ -> requests++; published },
            { _, _ -> throw IllegalStateException("local publication failure") })
        actions.execute(false) { done.complete(it) }
        assertNull(withTimeout(5000) { done.await() })
        yield()
        assertEquals(1, requests)
    }

    @Test fun unshareAcknowledgementIsPublishedBeforeUiSuccessWithoutFollowupRead(): Unit = fixtureTest {
        var state: SessionShareResult? = null
        var requests = 0
        val done = CompletableDeferred<SessionShareResult?>()
        val unshared = SessionShareResult.Unpublished(session)
        val actions = SessionShareActions(this, { initial }, { target, unshare, _ ->
            assertEquals("/resolved-workspace", target.requestDirectory)
            assertEquals("workspace-a", target.workspaceId)
            assertTrue(unshare)
            requests++
            unshared
        }, { _, result -> state = result })
        actions.execute(true) { assertEquals(unshared, state); done.complete(it) }
        assertEquals(unshared, withTimeout(5000) { done.await() })
        assertEquals(1, requests)
    }

    @Test fun unconfirmedUnshareAndHttp500NeverPublishOrReportSuccessAndKeepTheExistingLink(): Unit = fixtureTest {
        for (unshare in listOf(false, true)) {
            val reducer = EventReducer()
            val existing = session.copy(share = Session.Share(url))
            reducer.upsertSession("server", existing)
            var requests = 0
            val done = CompletableDeferred<SessionShareResult?>()
            val actions = SessionShareActions(this, { initial }, { _, _, _ ->
                requests++
                if (unshare) throw SessionUnshareNotConfirmedException()
                throw OpenCodeHttpException(500)
            }, { _, _ -> fail("Unconfirmed state was published") })
            actions.execute(unshare) { done.complete(it) }
            assertNull(withTimeout(5000) { done.await() })
            assertEquals(existing, reducer.sessions.value.single())
            assertEquals(1, requests)
        }
    }

    @Test fun missingResolvedOrConnectedTargetFailsBeforeMutation(): Unit = fixtureTest {
        val actions = SessionShareActions(this, { null }, { _, _, _ -> error("Must not dispatch") },
            { _, _ -> fail("Must not publish") })
        var callbacks = 0
        actions.execute(false) { assertNull(it); callbacks++ }
        assertEquals(1, callbacks)
    }

    @Test fun urlOnlyAcknowledgementUpdatesShareWithoutInventingOrOverwritingOtherSessionFields() {
        val reducer = EventReducer()
        val latest = session.copy(title = "Renamed during POST", time = Session.Time(10, 30),
            agent = "plan", model = Session.Model("model", "provider"))
        reducer.upsertSession("server", latest)
        val revision = reducer.captureSessionShareRevision("server", "source")
        publishSessionShareResult(reducer, "server", "source", SessionShareResult.Published(url), revision)
        assertEquals(latest.copy(share = Session.Share(url)), reducer.sessions.value.single())
        val empty = EventReducer()
        publishSessionShareResult(empty, "server", "source", SessionShareResult.Published(url))
        assertTrue(empty.sessions.value.isEmpty()) // no placeholder id/time/session was constructed
    }

    @Test fun realUnshareSnapshotClearsMenuStateAndOlderSnapshotsCannotReplaceNewerState() {
        val reducer = EventReducer()
        reducer.upsertSession("server", session.copy(share = Session.Share(url)))
        val unshared = session.copy(time = session.time.copy(updated = 4))
        publishSessionShareResult(reducer, "server", "source", SessionShareResult.Unpublished(unshared))
        assertEquals(unshared, reducer.sessions.value.single())
        publishSessionShareResult(reducer, "server", "source", published)
        assertEquals(unshared, reducer.sessions.value.single())
    }

    @Test fun delayedUrlOnlyAckAfterOtherClientShareUnshareAbaPreservesRevocationAndStillAcknowledges(): Unit = fixtureTest {
        val reducer = EventReducer()
        reducer.upsertSession("server", session) // initially not shared, timestamp unchanged through ABA
        fun target() = initial.copy(sourceRevision = reducer.captureSessionShareRevision("server", "source"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val done = CompletableDeferred<SessionShareResult?>()
        val acknowledgement = SessionShareResult.Published(url)
        var requests = 0
        val actions = SessionShareActions(this, ::target, { _, _, current ->
            requests++
            entered.complete(Unit)
            release.await()
            assertTrue(current()) // a source revision conflict is not a configuration/location switch
            acknowledgement
        }, { captured, result ->
            publishSessionShareResult(reducer, "server", captured.sessionId, result, captured.sourceRevision)
        })
        actions.execute(false) { done.complete(it) }
        entered.await()
        withContext(Dispatchers.Default) {
            reducer.processEvent(SseEvent.SessionUpdated(session.copy(share = Session.Share(url))), "server")
            reducer.processEvent(SseEvent.SessionUpdated(session), "server")
        }
        release.complete(Unit)
        assertEquals(acknowledgement, withTimeout(5000) { done.await() })
        assertEquals(session, reducer.sessions.value.single())
        assertNull(reducer.sessions.value.single().share)
        assertEquals(1, requests)
    }

    @Test fun sameTimestampSourceMetadataChangeBeforeUrlAckIsRetainedWithoutBorrowingItsTime(): Unit = fixtureTest {
        val reducer = EventReducer()
        reducer.upsertSession("server", session)
        val revision = reducer.captureSessionShareRevision("server", "source")
        withContext(Dispatchers.Default) {
            reducer.processEvent(SseEvent.SessionRenamed("source", "Concurrent title", session.time.updated), "server")
        }
        publishSessionShareResult(reducer, "server", "source", SessionShareResult.Published(url), revision)
        assertEquals(session.copy(title = "Concurrent title"), reducer.sessions.value.single())
        assertNull(reducer.sessions.value.single().share)
        assertEquals(session.time, reducer.sessions.value.single().time)
    }
}
