package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.V2Protocol
import dev.minios.ocremote.data.api.readV2Response
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SubagentActivitiesTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun tool(id: String = "call", child: String = "child", legacy: Boolean = false, start: Long = 10) =
        Part.Tool(id, "parent", "message", id, if (legacy) "task" else "subagent",
            ToolState.Completed(
                input = mapOf((if (legacy) "subagent_type" else "agent") to JsonPrimitive("sol-developer"),
                    "description" to JsonPrimitive("Input task"), "model" to JsonPrimitive("not-an-agent")),
                metadata = mapOf((if (legacy) "sessionId" else "sessionID") to JsonPrimitive(child)),
                output = "<subagent>completed successfully</subagent>",
                time = ToolState.Completed.Time(start, start + 1),
            ))
    private fun child(outcome: String? = null, busy: Long = 20, idle: Long? = null) =
        Session("child", parentId = "parent", title = "Server task title", agent = "configured-agent",
            model = Session.Model("gpt-6.1-sol", "openai"), outcome = outcome,
            time = Session.Time(1, maxOf(busy, idle ?: 0), busy = busy, idle = idle))
    private fun project(tools: List<Part.Tool> = listOf(tool()), sessions: List<Session> = emptyList(),
        statuses: Map<String, SessionStatus> = emptyMap(), pending: List<PendingInteraction> = emptyList(),
        jobs: List<SubagentJob> = emptyList()) =
        run {
            val reducer = EventReducer()
            tools.groupBy { it.messageId }.forEach { (id, parts) ->
                reducer.mergeMessages("parent", listOf(MessageWithParts(
                    Message.Assistant(id, "parent", time = TimeInfo(1), parentId = "user"), parts)), serverId = "server-A")
            }
            sessions.groupBy { it.serverId ?: "server-A" }.forEach { (source, values) -> reducer.setSessions(source, values) }
            statuses.forEach { (id, value) -> reducer.processEvent(SseEvent.SessionStatus(id, value), "server-A") }
            pending.forEach {
                reducer.processEvent(when (it) {
                    is PendingInteraction.Permission -> it.request
                    is PendingInteraction.Question -> it.request
                }, "server-A")
            }
            projectSubagentActivities("server-A", "parent", tools,
                reducer.subagentEvidence.value["server-A"] ?: ScopedSubagentEvidence("server-A"), jobs)
        }

    @Test fun v2UppercaseMetadataAndDurableOutcomeSurviveBoundedProtocolReader() {
        val session = V2Protocol.session(json, readV2Response(json, """
            {"data":{"id":"child","parentID":"parent","title":"Server title","agent":"sol-developer",
            "model":{"id":"gpt-6.1-sol","providerID":"openai"},"outcome":"failed",
            "time":{"created":1,"updated":30,"busy":20,"idle":30}}}
        """.trimIndent().reader(), "/api/session/child").jsonObject["data"]!!.jsonObject)
        val part = V2Protocol.part(json, json.parseToJsonElement("""
            {"id":"call","type":"tool","name":"subagent","time":{"created":10,"completed":11},
            "state":{"status":"completed","input":{"agent":"sol-developer","description":"Input task"},
            "metadata":{"sessionID":"child","status":"running"},"content":[]}}
        """).jsonObject, "parent", "message") as Part.Tool
        val activity = project(listOf(part), listOf(session)).getValue("call")
        assertEquals(SubagentLifecycle.FAILED, activity.lifecycle)
        assertEquals("Server title", activity.title)
        assertEquals("sol-developer", activity.agent)
        assertEquals("gpt-6.1-sol", activity.model?.id)
        assertEquals(SubagentSessionTarget("server-A", "parent", "child"), activity.target)
    }

    @Test fun parentCompletionAndNotificationTextDoNotCompleteAChild() {
        assertEquals(SubagentLifecycle.UNKNOWN, project().getValue("call").lifecycle)
        assertEquals(SubagentLifecycle.RUNNING, project(sessions = listOf(child())).getValue("call").lifecycle)
        assertEquals(SubagentLifecycle.UNKNOWN,
            project(sessions = listOf(child(busy = 0)), statuses = mapOf("child" to SessionStatus.Idle))
                .getValue("call").lifecycle)
    }

    @Test fun serverAgentAndTaskTitleAreIndependentOfModelAndInputFallbacks() {
        val loaded = project(sessions = listOf(child())).getValue("call")
        assertEquals("configured-agent", loaded.agent)
        assertEquals("Server task title", loaded.title)
        assertEquals(Session.Model("gpt-6.1-sol", "openai"), loaded.model)
        val unloaded = project().getValue("call")
        assertEquals("sol-developer", unloaded.agent)
        assertEquals("Input task", unloaded.title)
        assertNull(unloaded.model)
    }

    @Test fun legacyTaskAndCamelCaseSessionIdRemainNavigableButDoNotInventSuccess() {
        val result = project(listOf(tool(legacy = true))).getValue("call")
        assertEquals("sol-developer", result.agent)
        assertEquals("child", result.target?.sessionId)
        assertEquals(SubagentLifecycle.UNKNOWN, result.lifecycle)
    }

    @Test fun repeatedAndResumedInvocationsKeepTranscriptOrderAndOneChildIdentity() {
        val tools = listOf(tool("z-first"), tool("a-resume", start = 40))
        val projected = project(tools, listOf(child("succeeded", idle = 30)))
        assertEquals(listOf("z-first", "a-resume"), projected.keys.toList())
        assertEquals(1, projected.values.map { it.target }.distinct().size)
        assertEquals(SubagentLifecycle.COMPLETED, projected.getValue("z-first").lifecycle)
        assertEquals(SubagentLifecycle.UNKNOWN, projected.getValue("a-resume").lifecycle)
    }

    @Test fun everyActualJobTerminalStatusAndUnknownAreDistinct() {
        for ((status, expected) in listOf("running" to SubagentLifecycle.RUNNING,
            "completed" to SubagentLifecycle.COMPLETED, "error" to SubagentLifecycle.FAILED,
            "cancelled" to SubagentLifecycle.CANCELLED, "future-state" to SubagentLifecycle.UNKNOWN)) {
            val job = SubagentJob("job", "parent", "child", "agent", "Task", null, status, 20,
                if (status == "running") null else 30)
            assertEquals(expected, project(jobs = listOf(job)).getValue("call").lifecycle)
        }
        val incomplete = SubagentJob("job", "parent", "child", "agent", "Task", null, "completed", 20, null)
        assertEquals(SubagentLifecycle.UNKNOWN, project(jobs = listOf(incomplete)).getValue("call").lifecycle)
    }

    @Test fun oldJobsCannotOverrideALaterDurableOutcomeOrResume() {
        val old = SubagentJob("old", "parent", "child", "agent", "Task", null, "running", 5, null)
        assertEquals(SubagentLifecycle.FAILED,
            project(sessions = listOf(child("failed", idle = 30)), jobs = listOf(old)).getValue("call").lifecycle)
        val completed = old.copy(status = "completed", completed = 15)
        assertEquals(SubagentLifecycle.UNKNOWN,
            project(listOf(tool(start = 40)), jobs = listOf(completed)).getValue("call").lifecycle)
        val newer = old.copy(status = "error", started = 40, completed = 50)
        assertEquals(SubagentLifecycle.FAILED,
            project(sessions = listOf(child("succeeded", idle = 30)), jobs = listOf(newer)).getValue("call").lifecycle)
        assertEquals(SubagentLifecycle.COMPLETED,
            project(sessions = listOf(child()), jobs = listOf(completed.copy(completed = 30, started = 20)))
                .getValue("call").lifecycle)
    }

    @Test fun realRetryWaitsButMissingStatusNeverMeansWaiting() {
        assertEquals(SubagentLifecycle.WAITING, project(statuses = mapOf(
            "child" to SessionStatus.Retry(1, "retry", 100))).getValue("call").lifecycle)
        assertEquals(SubagentLifecycle.UNKNOWN, project().getValue("call").lifecycle)
        assertEquals(SubagentLifecycle.WAITING, project(pending = listOf(
            PendingInteraction.Permission(SseEvent.PermissionAsked("permission", "child", "bash"))))
            .getValue("call").lifecycle)
        assertEquals(SubagentLifecycle.WAITING, project(pending = listOf(
            PendingInteraction.Question(SseEvent.QuestionAsked("question", "child", emptyList()))))
            .getValue("call").lifecycle)
    }

    @Test fun foreignServerOrParentCannotSupplyLabelsLifecycleOrNavigation() {
        for (foreign in listOf(child().copy(parentId = "other-parent"))) {
            val result = project(sessions = listOf(foreign)).getValue("call")
            assertNull(result.target)
            assertEquals(SubagentLifecycle.UNKNOWN, result.lifecycle)
            assertEquals("sol-developer", result.agent)
        }
        val reducer = EventReducer()
        reducer.setSessions("server-B", listOf(child()))
        assertTrue(projectSubagentActivities("server-A", "parent", listOf(tool()),
            reducer.subagentEvidence.value.getValue("server-B"), emptyList()).isEmpty())
        val wrongJob = SubagentJob("job", "other-parent", "child", "bad", "bad", null, "completed", 20, 30)
        assertEquals(SubagentLifecycle.UNKNOWN, project(jobs = listOf(wrongJob)).getValue("call").lifecycle)
    }

    @Test fun parentIdleChildSseAndReconnectHistoryProjectWithoutParentToolChanges() {
        val reducer = EventReducer()
        val history = listOf(MessageWithParts(
            Message.Assistant("message", "parent", time = TimeInfo(1), parentId = "user"), listOf(tool())))
        reducer.mergeMessages("parent", history, serverId = "server-A")
        reducer.updateSessionStatus("parent", SessionStatus.Idle)
        reducer.upsertSession("server-A", child())
        reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy), "server-A")
        fun activity() = projectSubagentActivities("server-A", "parent", listOf(tool()),
            reducer.subagentEvidence.value.getValue("server-A"), emptyList())
            .getValue("call")
        assertEquals(SubagentLifecycle.RUNNING, activity().lifecycle)
        reducer.processEvent(SseEvent.SessionUpdated(child("interrupted", idle = 30)), "server-A")
        reducer.processEvent(SseEvent.SessionIdle("child"), "server-A")
        assertEquals(SubagentLifecycle.CANCELLED, activity().lifecycle)
        assertEquals(SessionStatus.Idle, reducer.sessionStatuses.value["parent"])
        reducer.clearTransientForServer("server-A")
        assertEquals(SubagentLifecycle.CANCELLED, activity().lifecycle)
        val recreated = EventReducer()
        recreated.mergeMessages("parent", history, serverId = "server-A")
        recreated.setSessions("server-A", reducer.sessions.value)
        assertEquals(SubagentLifecycle.CANCELLED,
            projectSubagentActivities("server-A", "parent", listOf(tool()),
                recreated.subagentEvidence.value.getValue("server-A"), emptyList()).getValue("call").lifecycle)
    }

    @Test fun staleStatusSnapshotCannotOverwriteChildSseIncludingAba() {
        val reducer = EventReducer()
        reducer.updateSessionStatus("child", SessionStatus.Busy)
        val revision = reducer.captureSessionStatusRevision()
        reducer.updateSessionStatus("child", SessionStatus.Idle)
        reducer.updateSessionStatus("child", SessionStatus.Busy)
        assertFalse(reducer.reconcileChildStatuses(revision, mapOf("child" to SessionStatus.Idle)))
        assertEquals(SessionStatus.Busy, reducer.sessionStatuses.value["child"])
        assertTrue(reducer.reconcileChildStatuses(reducer.captureSessionStatusRevision(),
            mapOf("child" to SessionStatus.Idle)))
    }
}
