package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionDeletionTest {
    private val child = ChatSessionDeleteTarget(
        serverId = "server-a",
        session = Session("child", parentId = "parent", directory = "/checkout", title = "Child",
            time = Session.Time(1, 2), serverId = "server-a"),
        connection = ServerConnectionSnapshot(true, true, 2, 3),
        locationRevision = 4,
        directory = "/checkout",
    )

    @Test fun openingAndCancelingNeverDeleteAndAnOldConfirmationCannotSubmitTheNewOne() = runTest {
        var requests = 0
        val flow = ChatSessionDeletion(this, { child }, { _, _ -> requests++; true }, { true })
        assertTrue(flow.request())
        val first = checkNotNull(flow.state.value.confirmation)
        flow.dismiss(first)
        flow.request()
        assertNotSame(first, flow.state.value.confirmation)
        flow.confirm(first) { true }
        runCurrent()
        assertEquals(0, requests)
    }

    @Test fun duplicateConfirmationIsBlockedBeforeAndDuringRequestButFailureAllowsExplicitRetry() = runTest {
        var requests = 0
        val applied = mutableListOf<ChatSessionDeleteTarget>()
        val acknowledgment = CompletableDeferred<Boolean>()
        val flow = ChatSessionDeletion(this, { child }, { target, stillCurrent ->
            assertEquals(child, target)
            assertTrue(stillCurrent())
            ++requests > 1 || acknowledgment.await()
        }, { applied += it; true })
        flow.request()
        val confirmation = checkNotNull(flow.state.value.confirmation)
        flow.confirm(confirmation) { true }
        flow.confirm(confirmation) { true }
        runCurrent()
        flow.confirm(confirmation) { true }
        flow.dismiss(confirmation)
        assertTrue(flow.state.value.deleting)
        assertSame(confirmation, flow.state.value.confirmation)
        assertEquals(1, requests)
        acknowledgment.complete(false)
        runCurrent()
        assertTrue(flow.state.value.failed)
        assertFalse(flow.state.value.deleted)
        assertTrue(applied.isEmpty())
        flow.confirm(confirmation) { true }
        runCurrent()
        assertEquals(1, requests)
        flow.confirm(checkNotNull(flow.state.value.confirmation)) { true }
        runCurrent()
        assertTrue(flow.state.value.deleted)
        assertEquals(2, requests)
        assertEquals(listOf(child), applied)
    }

    @Test fun changedSessionConnectionOrLocationCannotUseOldConfirmation() = runTest {
        var current: ChatSessionDeleteTarget? = child
        var requests = 0
        val flow = ChatSessionDeletion(this, { current }, { _, _ -> requests++; true }, { true })
        flow.request()
        val confirmation = checkNotNull(flow.state.value.confirmation)
        for (changed in listOf(null, child.copy(serverId = "server-b"), child.copy(directory = "/moved"),
            child.copy(connection = child.connection.copy(connectionRevision = 4)),
            child.copy(locationRevision = 6), child.copy(session = child.session.copy(id = "parent")))) {
            current = changed
            flow.confirm(confirmation) { true }
            runCurrent()
            assertTrue(flow.state.value.failed)
            assertEquals(0, requests)
        }
    }

    @Test fun switchingAwayDuringProtocolResolutionPreventsDispatch() = runTest {
        var visible = true
        var writes = 0
        val protocol = CompletableDeferred<Unit>()
        val flow = ChatSessionDeletion(this, { child }, { _, stillCurrent ->
            protocol.await()
            if (!stillCurrent()) false else { writes++; true }
        }, { error("No success expected") })
        flow.request()
        flow.confirm(checkNotNull(flow.state.value.confirmation)) { visible }
        runCurrent()
        visible = false
        protocol.complete(Unit)
        runCurrent()
        assertEquals(0, writes)
        assertTrue(flow.state.value.failed)
    }

    @Test fun admittedDeleteStillAppliesExactCacheCleanupAfterItsEntryIsPopped() = runTest {
        val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val response = CompletableDeferred<Boolean>()
        val applied = mutableListOf<ChatSessionDeleteTarget>()
        var admitted = false
        val flow = ChatSessionDeletion(owner, { child }, { _, stillCurrent ->
            assertTrue(stillCurrent())
            admitted = true
            response.await()
        }, { applied += it; true })
        flow.request()
        flow.confirm(checkNotNull(flow.state.value.confirmation)) { true }
        runCurrent()
        assertTrue(admitted)
        owner.cancel()
        response.complete(true)
        runCurrent()
        assertEquals(listOf(child), applied)
    }
}
