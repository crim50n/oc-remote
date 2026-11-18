package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.ui.screens.chat.projectSubagentActivities
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SubagentEvidenceStoreTest {
    private val tool = Part.Tool("call", "parent", "message", "call", "subagent", ToolState.Completed(
        input = mapOf("agent" to JsonPrimitive("input-agent")),
        metadata = mapOf("sessionID" to JsonPrimitive("child")), time = ToolState.Completed.Time(1, 2)))
    private fun activity(reducer: EventReducer, server: String) = projectSubagentActivities(server, "parent",
        listOf(tool), reducer.subagentEvidence.value.getValue(server), emptyList()).getValue("call")
    private fun staleSuccess() = Session("child", parentId = "parent", agent = "old-agent", outcome = "succeeded",
        time = Session.Time(1, 10, busy = 5, idle = 10))
    private fun history(reducer: EventReducer, server: String) = reducer.mergeMessages("parent", listOf(MessageWithParts(
        Message.Assistant("message", "parent", time = TimeInfo(1), parentId = "user"), listOf(tool))), serverId = server)

    @Test fun absentChildFirstGetCannotOverwriteNewerStartOrFailureAndFreshReadMergesEvidence() {
        for (failed in listOf(false, true)) {
            val reducer = EventReducer()
            history(reducer, "A")
            val firstGet = reducer.captureChildSessionRevision("A", "child")
            assertNull(reducer.subagentEvidence.value["A"]?.sessions?.get("child"))
            reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy, 20), "A")
            if (failed) reducer.processEvent(SseEvent.SessionError("child",
                Message.Assistant.ErrorInfo("fixture failure"), 30), "A")
            assertFalse(reducer.reconcileChildSession("A", staleSuccess(), firstGet))
            assertNull(reducer.subagentEvidence.value.getValue("A").sessions["child"])
            val expected = if (failed) SubagentLifecycle.FAILED else SubagentLifecycle.RUNNING
            assertEquals(expected, activity(reducer, "A").lifecycle)
            // Even a later, revision-current GET carrying an older server snapshot must merge
            // the retained execution timestamps/outcome rather than adopting old success.
            assertTrue(reducer.reconcileChildSession("A", staleSuccess(),
                reducer.captureChildSessionRevision("A", "child")))
            assertEquals(expected, activity(reducer, "A").lifecycle)
            assertEquals(20L, reducer.subagentEvidence.value.getValue("A").sessions.getValue("child").time.busy)
            if (failed) assertEquals("failed", reducer.subagentEvidence.value.getValue("A").sessions.getValue("child").outcome)
        }
    }

    @Test fun actualTwoServerIngressWithCopiedIdsKeepsNamesModelsStatusPendingAndNavigationSeparate() {
        val reducer = EventReducer()
        history(reducer, "A")
        history(reducer, "B")
        // Real request ingress receives unstamped DTOs. The optional DTO serverId is absent.
        val parent = Session("parent", directory = "/A", time = Session.Time(1, 1))
        val childA = Session("child", parentId = "parent", title = "A task", agent = "agent-A",
            model = Session.Model("model-A", "provider-A"), directory = "/A", time = Session.Time(1, 10))
        assertNull(childA.serverId)
        reducer.setSessions("A", listOf(parent, childA))
        reducer.setSessions("B", listOf(parent.copy(directory = "/B", time = Session.Time(9, 99)),
            childA.copy(title = "B task", agent = "agent-B", model = Session.Model("model-B", "provider-B"),
                directory = "/B", time = Session.Time(9, 99))))
        reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy, 100), "A")
        reducer.processEvent(SseEvent.SessionIdle("child", "failed", 110), "B")
        reducer.processEvent(SseEvent.QuestionAsked("same-request", "child", emptyList()), "B")
        val a = activity(reducer, "A")
        val b = activity(reducer, "B")
        assertEquals("A task", a.title)
        assertEquals("agent-A", a.agent)
        assertEquals("model-A", a.model?.id)
        assertEquals(SubagentLifecycle.RUNNING, a.lifecycle)
        assertEquals(SubagentSessionTarget("A", "parent", "child"), a.target)
        assertEquals("B task", b.title)
        assertEquals("agent-B", b.agent)
        assertEquals("model-B", b.model?.id)
        assertEquals(SubagentLifecycle.WAITING, b.lifecycle)
        assertEquals(SubagentSessionTarget("B", "parent", "child"), b.target)
        reducer.processEvent(SseEvent.QuestionReplied("child", "same-request"), "B")
        assertEquals(SubagentLifecycle.FAILED, activity(reducer, "B").lifecycle)
        assertEquals(SubagentLifecycle.RUNNING, activity(reducer, "A").lifecycle)
        reducer.clearForServer("B")
        assertEquals("agent-A", activity(reducer, "A").agent)
        assertEquals(SubagentLifecycle.RUNNING, activity(reducer, "A").lifecycle)
    }

    @Test fun statusRevisionIsServerScopedAndRejectsSameServerAba() {
        val reducer = EventReducer()
        reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy), "A")
        val revision = reducer.captureSubagentRevision("A")
        reducer.processEvent(SseEvent.SessionIdle("child"), "B")
        assertTrue(reducer.reconcileSubagentStatuses("A", revision, mapOf("child" to SessionStatus.Busy)))
        val beforeAba = reducer.captureSubagentRevision("A")
        reducer.processEvent(SseEvent.SessionIdle("child"), "A")
        reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy), "A")
        assertFalse(reducer.reconcileSubagentStatuses("A", beforeAba, mapOf("child" to SessionStatus.Idle)))
    }

    @Test fun v1MissingStatusIsUnknownNotIdleOrStaleBusy() {
        val reducer = EventReducer()
        history(reducer, "A")
        reducer.setSessions("A", listOf(Session("child", parentId = "parent",
            time = Session.Time(1, 20, busy = 20))))
        reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy), "A")
        assertTrue(reducer.reconcileSubagentStatuses("A", reducer.captureSubagentRevision("A"),
            emptyMap(), setOf("child")))
        assertFalse(reducer.subagentEvidence.value.getValue("A").statuses.containsKey("child"))
        assertEquals(SubagentLifecycle.UNKNOWN, activity(reducer, "A").lifecycle)
    }
}
