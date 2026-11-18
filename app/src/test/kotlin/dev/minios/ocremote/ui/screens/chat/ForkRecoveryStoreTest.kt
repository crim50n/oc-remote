package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.MessagePage
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class ForkRecoveryStoreTest {
    private val target = ForkTarget("server-a", "source", 7, 3, "/work", "workspace")
    private val session = Session("created-fork", directory = "/work", workspaceId = "workspace", time = Session.Time(1, 1))
    private val message = MessageWithParts(Message.User("selected", "source", time = TimeInfo(1)), listOf(
        Part.Text("part1", "source", "selected", "First real instruction"),
        Part.Text("part2", "source", "selected", "Second real instruction"),
    ))
    private val source get() = forkSource(message)!!

    private fun fixtureTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val root = SupervisorJob(coroutineContext[Job])
        try { CoroutineScope(coroutineContext + root).block() } finally { root.cancelAndJoin() }
    }

    private fun controller(
        scope: CoroutineScope,
        store: ForkRecoveryStore,
        create: suspend () -> Session,
        prepare: (Draft) -> Unit = {},
        publish: (Session) -> Unit = {},
    ) = ForkController(scope, { target }, { true }, { true },
        { _, _ -> MessagePage(listOf(message), "older-page") }, { _, _ -> create() },
        { _, _, draft -> prepare(draft) }, recovery = store, publish = { _, value -> publish(value) })

    private suspend fun ForkController.choose() {
        open()
        withTimeout(5000) { state.first { !it.loading && it.sources.isNotEmpty() } }
        setQuery("instruction")
        select("selected")
    }
    private suspend fun ForkController.finished() = withTimeout(5000) { state.first { !it.busy } }

    @Test fun destroyedControllerPendingCancellationRestoresUncertainSelectionAndDraftInNewObject() = fixtureTest {
        val store = ForkRecoveryStore()
        val firstJob = SupervisorJob(coroutineContext[Job])
        val firstScope = CoroutineScope(coroutineContext + firstJob)
        var creates = 0
        val dispatched = CompletableDeferred<Unit>()
        val first = controller(firstScope, store, { creates++; dispatched.complete(Unit); awaitCancellation() })
        first.choose(); first.submit(); dispatched.await()
        first.retainForNavigation()
        firstJob.cancelAndJoin()

        val recreated = controller(this, store, { creates++; session })
        assertNotSame(first, recreated)
        recreated.open()
        assertTrue(recreated.state.value.uncertain)
        assertFalse(recreated.state.value.busy)
        assertEquals("selected", recreated.state.value.selectedId)
        assertEquals("instruction", recreated.state.value.query)
        assertEquals("First real instruction\nSecond real instruction", store.get(target)!!.source!!.draft.text)
        recreated.submit(); recreated.close(); recreated.open(); recreated.submit(); yield()
        assertEquals(1, creates)
        assertFalse(recreated.state.value.canCreate)
    }

    @Test fun reservationSurvivesDisposalBeforeMutationCoroutineEvenStarts() = fixtureTest {
        val store = ForkRecoveryStore()
        val firstJob = SupervisorJob(coroutineContext[Job])
        val firstScope = CoroutineScope(coroutineContext + firstJob)
        var creates = 0
        val first = controller(firstScope, store, { creates++; session })
        first.choose()
        first.submit() // reserves synchronously; queued create has not started
        first.retainForNavigation()
        firstJob.cancelAndJoin()
        val recreated = controller(this, store, { creates++; session })
        recreated.open(); recreated.submit(); yield()
        assertTrue(recreated.state.value.uncertain)
        assertEquals(0, creates)
    }

    @Test fun acknowledgedIdAndDraftSurviveRecreationAndOpenFailureWithoutAnotherCreate() = fixtureTest {
        val store = ForkRecoveryStore()
        val firstJob = SupervisorJob(coroutineContext[Job])
        var creates = 0
        val first = controller(CoroutineScope(coroutineContext + firstJob), store,
            { creates++; session }, prepare = { throw IOException("fixture draft publication failed") })
        first.choose(); first.submit(); first.finished()
        assertTrue(first.state.value.openError)
        first.retainForNavigation(); firstJob.cancelAndJoin()

        var recoveredDraft: Draft? = null
        var published: Session? = null
        val recreated = controller(this, store, { creates++; session },
            prepare = { recoveredDraft = it }, publish = { published = it })
        recreated.open()
        assertEquals(session.id, recreated.state.value.created!!.id)
        recreated.submit()
        recreated.openCreated { assertEquals(session.id, it); false }
        assertTrue(recreated.state.value.openError)
        assertEquals(session.id, published!!.id)
        assertEquals("First real instruction\nSecond real instruction", recoveredDraft!!.text)
        recreated.openCreated { true }
        assertEquals(1, creates)
        // A subsequent explicit choice must not erase an already acknowledged ID.
        recreated.open()
        assertEquals(listOf(session.id), recreated.state.value.savedForks.map { it.id })
        recreated.openSaved(session.id) { assertEquals(session.id, it); true }
        assertEquals(1, creates)
    }

    @Test fun lateAcknowledgementReplacesRetainedUncertaintyForAlreadyRecreatedController() = fixtureTest {
        val store = ForkRecoveryStore()
        val firstJob = SupervisorJob(coroutineContext[Job])
        var completion: Continuation<Session>? = null
        var resumed = false
        val dispatched = CompletableDeferred<Unit>()
        var creates = 0
        var publications = 0
        val first = controller(CoroutineScope(coroutineContext + firstJob), store, {
            creates++
            suspendCoroutine { completion = it; dispatched.complete(Unit) }
        }, publish = { publications++ })
        try {
            first.choose(); first.submit(); withTimeout(5000) { dispatched.await() }
            first.retainForNavigation(); firstJob.cancel()
            val recreated = controller(this, store, { creates++; session }, publish = { publications++ })
            recreated.open()
            assertTrue(recreated.state.value.uncertain)
            completion!!.resume(session)
            resumed = true
            withTimeout(5000) { firstJob.join() }
            withTimeout(5000) { recreated.state.first { it.created != null } }
            assertEquals(session.id, recreated.state.value.created!!.id)
            assertFalse(recreated.state.value.uncertain)
            assertFalse(recreated.state.value.autoOpenPending)
            assertEquals(0, publications) // retired owner cannot publish or navigate
            recreated.submit()
            recreated.openCreated { true }
            assertEquals(1, publications)
            assertEquals(1, creates)
        } finally {
            if (!resumed) completion?.resume(session)
            firstJob.cancelAndJoin()
        }
    }

    @Test fun preparedDraftIsNotOverwrittenByRecoveredOpenAfterEntryRecreation() = fixtureTest {
        val store = ForkRecoveryStore()
        val firstJob = SupervisorJob(coroutineContext[Job])
        var writes = 0
        var creates = 0
        val first = controller(CoroutineScope(coroutineContext + firstJob), store,
            { creates++; session }, prepare = { writes++ })
        first.choose(); first.submit(); first.finished()
        assertEquals(1, writes)
        first.retainForNavigation(); firstJob.cancelAndJoin()
        var publications = 0
        val recreated = controller(this, store, { creates++; session }, prepare = { writes++ }, publish = { publications++ })
        recreated.open()
        recreated.openCreated { false }
        assertEquals(1, writes)
        assertEquals(1, creates)
        assertEquals(1, publications)
        assertEquals(session.id, recreated.state.value.created!!.id)
    }

    @Test fun overlappingControllersCannotDispatchTwoCreatesForSameExactSource() = fixtureTest {
        val store = ForkRecoveryStore()
        val release = CompletableDeferred<Unit>()
        var creates = 0
        val first = controller(this, store, { creates++; release.await(); session })
        first.choose(); first.submit(); yield()
        val second = controller(this, store, { creates++; session })
        second.open()
        assertTrue(second.state.value.busy)
        second.submit()
        release.complete(Unit); first.finished()
        withTimeout(5000) { second.state.first { it.created != null } }
        assertEquals(1, creates)
    }

    @Test fun recoveryKeysSeparateServerConfigurationSessionLocationAndWorkspaceIncludingAba() {
        val store = ForkRecoveryStore()
        val attempt = store.reserve(target, "query", source)!!
        store.acknowledge(target, attempt, session)
        val otherKeys = listOf(
            target.copy(serverId = "server-b"), target.copy(sessionId = "other-session"),
            target.copy(configurationRevision = 9), target.copy(locationRevision = 5),
            target.copy(directory = "/other-operation"), target.copy(sourceDirectory = "/other-source"),
            target.copy(workspaceId = "other-workspace"),
        )
        otherKeys.forEach { other ->
            assertNull(store.get(other))
            assertNotNull(store.reserve(other, "independent", source))
            assertNull(store.get(other)!!.created)
        }
        assertEquals(session.id, store.get(target)!!.created!!.id)
    }

    @Test fun offlineRecreationFindsOnlyExactEpochResolvedOperationDirectory() {
        val store = ForkRecoveryStore()
        val remote = target.copy(directory = "/remote/operation", sourceDirectory = "/control-plane")
        val attempt = store.reserve(remote, "query", source)!!
        store.acknowledge(remote, attempt, session)
        assertEquals(remote, store.findTarget(remote.serverId, remote.sessionId, remote.configurationRevision,
            remote.locationRevision, remote.sourceDirectory, remote.workspaceId))
        assertNull(store.findTarget(remote.serverId, remote.sessionId, remote.configurationRevision + 2,
            remote.locationRevision, remote.sourceDirectory, remote.workspaceId))
        assertNull(store.findTarget(remote.serverId, remote.sessionId, remote.configurationRevision,
            remote.locationRevision + 2, remote.sourceDirectory, remote.workspaceId))
    }

    @Test fun capacityNeverEvictsUncertainOrAcknowledgedOutcomesAndRefusesBeforeDispatch() = fixtureTest {
        val store = ForkRecoveryStore(maxRecords = 2)
        val uncertainKey = target.copy(sessionId = "uncertain")
        val uncertainAttempt = store.reserve(uncertainKey, "keep", source)!!
        store.uncertain(uncertainKey, uncertainAttempt)
        val createdKey = target.copy(sessionId = "acknowledged")
        val createdAttempt = store.reserve(createdKey, "keep", source)!!
        store.acknowledge(createdKey, createdAttempt, session)
        var creates = 0
        val controller = controller(this, store, { creates++; session })
        controller.choose(); controller.submit(); yield()
        assertEquals(0, creates)
        assertTrue(controller.state.value.recoveryUnavailable)
        assertTrue(store.get(uncertainKey)!!.uncertain)
        assertEquals(session.id, store.get(createdKey)!!.created!!.id)
    }

    @Test fun boundedSelectionCacheCanEvictOnlyIdleDraftsAndNeverDispatchAnOversizedDraft() {
        val store = ForkRecoveryStore(maxRecords = 1, maxChars = 1024)
        assertTrue(store.remember(target, "query", source))
        val other = target.copy(sessionId = "other")
        assertTrue(store.remember(other, "query", source))
        assertNull(store.get(target))
        val oversized = source.copy(text = "x".repeat(2048))
        assertNull(store.reserve(target, "query", oversized))
        assertNull(store.get(target))
        assertNotNull(store.get(other))
    }
}
