package dev.minios.ocremote.data.api

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.ui.screens.chat.projectSubagentActivities
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SubagentExecutionEventsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val child = Session("child", parentId = "parent", time = Session.Time(1, 1))
    private val tool = Part.Tool("tool", "parent", "message", "call", "subagent", ToolState.Completed(
        metadata = mapOf("sessionID" to JsonPrimitive("child")), time = ToolState.Completed.Time(10, 11)))
    private fun reducer() = EventReducer().also {
        it.mergeMessages("parent", listOf(MessageWithParts(
            Message.Assistant("message", "parent", time = TimeInfo(1), parentId = "user"), listOf(tool))), serverId = "server")
    }

    private fun event(type: String, at: Long): SseEvent = parseV2SseEvent(json.parseToJsonElement("""
        {"type":"$type","created":$at,"data":{"sessionID":"child",
        "error":{"type":"provider","message":"Fixture failure"},"reason":"user"}}
    """).jsonObject, json)!!
    private fun lifecycle(reducer: EventReducer) = projectSubagentActivities("server", "parent", listOf(tool),
        reducer.subagentEvidence.value.getValue("server"), emptyList()).getValue("tool").lifecycle

    @Test fun authoritativeExecutionSseEndsChildImmediatelyWithParentIdleAndNoRest() {
        for ((suffix, outcome, expected) in listOf(
            Triple("succeeded", "succeeded", SubagentLifecycle.COMPLETED),
            Triple("failed", "failed", SubagentLifecycle.FAILED),
            Triple("interrupted", "interrupted", SubagentLifecycle.CANCELLED),
        )) {
            val reducer = reducer()
            reducer.upsertSession("server", child)
            reducer.updateSessionStatus("parent", SessionStatus.Idle)
            reducer.processEvent(event("session.execution.started", 20), "server")
            assertEquals(SubagentLifecycle.RUNNING, lifecycle(reducer))
            reducer.processEvent(event("session.execution.$suffix", 30), "server")
            assertEquals(expected, lifecycle(reducer))
            assertEquals(outcome, reducer.sessions.value.single().outcome)
            assertEquals(30L, reducer.sessions.value.single().time.idle)
            assertEquals(SessionStatus.Idle, reducer.sessionStatuses.value["parent"])
        }
    }

    @Test fun delayedPriorRunTerminalAndRestSnapshotCannotStopResumedChild() {
        val reducer = reducer()
        reducer.upsertSession("server", child)
        reducer.processEvent(event("session.execution.started", 20), "server")
        reducer.processEvent(event("session.execution.succeeded", 30), "server")
        val revision = reducer.captureChildSessionRevision("server", "child")
        val staleSnapshot = reducer.sessions.value.single()
        reducer.processEvent(event("session.execution.started", 40), "server")
        reducer.processEvent(event("session.execution.interrupted", 30), "server")
        assertFalse(reducer.reconcileChildSession("server", staleSnapshot, revision))
        assertEquals(40L, reducer.sessions.value.single().time.busy)
        assertEquals(SubagentLifecycle.RUNNING, lifecycle(reducer))
    }

    @Test fun genericIdleAndErrorWithoutDurableTimestampDoNotInventOutcome() {
        val reducer = reducer()
        reducer.upsertSession("server", child)
        reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy), "server")
        reducer.processEvent(SseEvent.SessionIdle("child"), "server")
        assertNull(reducer.sessions.value.single().outcome)
        assertEquals(SubagentLifecycle.UNKNOWN, lifecycle(reducer))
        reducer.processEvent(SseEvent.SessionError("child", Message.Assistant.ErrorInfo("error")), "server")
        assertNull(reducer.sessions.value.single().outcome)
        assertEquals(SubagentLifecycle.UNKNOWN, lifecycle(reducer))
    }
}
