package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerEventStoreTest {
    @Test fun clonedServersCanShareSessionMessagePartAndInboxIds() = runTest {
        val store = ServerEventStore(backgroundScope)
        val a = store.forServer("a")
        val b = store.forServer("b")
        assertSame(a, store.forServer("a"))
        assertNotSame(a, b)
        for (server in listOf("a", "b")) {
            store.processEvent(SseEvent.SessionCreated(Session("s", title = server, time = Session.Time(1, 2))), server)
            store.processEvent(SseEvent.MessageUpdated(Message.User("m", "s", time = TimeInfo(1))), server)
            store.processEvent(SseEvent.MessagePartUpdated(Part.Text("p", "s", "m", server)), server)
            store.processEvent(SseEvent.PromptEnqueued("s", "inbox", "queue"), server)
        }
        store.processEvent(SseEvent.MessagePartDelta("s", "m", "p", "text", "-only"), "a")
        store.processEvent(SseEvent.PromptCancelled("s", "inbox"), "a")
        assertEquals("a-only", (a.parts.value["m"]!!.single() as Part.Text).text)
        assertEquals("b", (b.parts.value["m"]!!.single() as Part.Text).text)
        assertEquals(V2InboxState.CANCELLED, a.v2Inbox.value["inbox"]!!.state)
        assertEquals(V2InboxState.QUEUED, b.v2Inbox.value["inbox"]!!.state)
        store.processEvent(SseEvent.SessionStatus("s", SessionStatus.Busy), "a")
        store.processEvent(SseEvent.SessionStatus("s", SessionStatus.Idle), "b")
        runCurrent()
        assertEquals(setOf("a" to "a", "b" to "b"), store.sessions.value.map { it.serverId to it.title }.toSet())
        assertEquals(SessionStatus.Busy, store.sessionStatuses.value["a:s"])
        assertEquals(SessionStatus.Idle, store.sessionStatuses.value["b:s"])
        assertFalse(Json.encodeToString(store.sessions.value.first()).contains("serverId"))
        store.clearForServer("a")
        runCurrent()
        assertTrue(a.messages.value.isEmpty())
        assertEquals("m", b.messages.value["s"]!!.single().id)
        assertEquals("b", store.sessions.value.single().serverId)
    }

    @Test fun pendingRevisionsAndRepliesCannotInvalidateAnotherServersSnapshot() = runTest {
        val store = ServerEventStore(backgroundScope)
        val a = store.forServer("a")
        val b = store.forServer("b")
        val revision = b.pendingSnapshotRevision()
        store.processEvent(SseEvent.PermissionAsked("request", "s", "tool-a"), "a")
        assertTrue(b.replacePendingRequests("b", listOf(SseEvent.PermissionAsked("request", "s", "tool-b")), emptyList(), revision))
        runCurrent()
        assertEquals(setOf("a:s", "b:s"), store.attentionKeys.value)
        a.removePermission("s", "request")
        runCurrent()
        assertTrue(a.pendingInteractions.value.isEmpty())
        assertEquals(1, b.pendingInteractions.value.size)
        assertEquals(setOf("b:s"), store.attentionKeys.value)
        store.clearTransientForServer("a")
        assertEquals(1, b.pendingInteractions.value.size)
    }
}
