package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The same loader, transcript/projection and raw-REST reconciliation paths called by ChatViewModel. */
class SubagentProductionAttributionTest {
    private fun parent(directory: String, updated: Long = 10) = Session("parent", projectId = directory,
        title = "$directory parent", directory = directory, time = Session.Time(1, updated))
    private fun tool(id: String, child: String, agent: String) = Part.Tool(id, "parent", "message", id, "subagent",
        ToolState.Completed(input = mapOf("agent" to JsonPrimitive(agent), "description" to JsonPrimitive("$agent task")),
            metadata = mapOf("sessionID" to JsonPrimitive(child)), time = ToolState.Completed.Time(1, 2)))
    private fun history(parts: List<Part>) = listOf(MessageWithParts(
        Message.Assistant("message", "parent", time = TimeInfo(1), parentId = "user"), parts))

    @Test fun productionFamilyLoaderNeverRelabelsAcceptedGlobalBParentAsA() = runBlocking {
        val reducer = EventReducer()
        reducer.setSessions("B", listOf(parent("/B", 999)))
        val childRequests = mutableListOf<Pair<String, String>>()
        val result = loadScopedSessionFamily(reducer, "A", "parent", 100,
            fetchParent = {
                // A move accepted during this GET must win, but only inside A's evidence.
                reducer.setSessions("A", listOf(parent("/A-moved", 20)))
                parent("/A-old", 10)
            },
            resolveDirectory = { accepted ->
                assertEquals("A", accepted.serverId)
                assertEquals("/A-moved", accepted.directory)
                accepted.directory
            },
            fetchChildren = { accepted, directory, _ ->
                childRequests += accepted.id to directory
                assertEquals("A", accepted.serverId)
                // Recreate the live collision while the production family walk is active.
                reducer.setSessions("B", listOf(parent("/B-again", 1000)))
                if (accepted.id == "parent") listOf(Session("child", parentId = "parent", directory = "/A-child",
                    title = "A child", time = Session.Time(2, 30))) else emptyList()
            },
            requireCurrent = {},
            onChildError = { _, error -> throw AssertionError(error) })
        assertEquals("/A-moved", result.directory)
        assertEquals(listOf("parent" to "/A-moved", "child" to "/A-child"), childRequests)
        val a = reducer.subagentEvidence.value.getValue("A")
        assertEquals("/A-moved", a.sessions.getValue("parent").directory)
        assertEquals("/A-moved", a.sessions.getValue("parent").projectId)
        assertEquals("A child", a.sessions.getValue("child").title)
        assertEquals("/B-again", reducer.subagentEvidence.value.getValue("B").sessions.getValue("parent").directory)
        assertEquals("/B-again", reducer.sessions.value.first { it.id == "parent" }.directory)
    }

    @Test fun productionHistoryAndProjectionRejectOtherServerToolsAndUseOwnMetadataForCopiedPartIds() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(parent("/A")))
        reducer.setSessions("B", listOf(parent("/B", 100)))
        val aTool = tool("shared-call", "child-A", "agent-A")
        val bTool = tool("shared-call", "child-B", "agent-B")
        val bOnly = tool("B-only", "other-child-B", "B-only-agent")
        reducer.mergeMessages("parent", history(listOf(aTool)), serverId = "A")
        reducer.mergeMessages("parent", history(listOf(bTool, bOnly)), serverId = "B")
        val a = reducer.subagentEvidence.value.getValue("A")
        val transcript = scopedChatMessages("A", "parent", a)
        assertEquals(listOf("shared-call"), transcript.single().parts.map { it.id })
        val renderedTools = transcript.flatMap { it.parts }.filterIsInstance<Part.Tool>()
        val cards = projectSubagentActivities("A", "parent", renderedTools, a, emptyList())
        assertEquals(listOf("shared-call"), cards.keys.toList())
        assertEquals("agent-A", cards.getValue("shared-call").agent)
        assertEquals(SubagentSessionTarget("A", "parent", "child-A"), cards.getValue("shared-call").target)
        // Even a legacy/global caller supplying B references cannot prove B-only ownership
        // or substitute B metadata for A's genuinely attributed tool with the same IDs.
        val globalTools = reducer.parts.value["message"].orEmpty().filterIsInstance<Part.Tool>()
        val guarded = projectSubagentActivities("A", "parent", globalTools, a, emptyList())
        assertFalse(guarded.containsKey("B-only"))
        assertEquals("child-A", guarded.getValue("shared-call").target?.sessionId)
        reducer.clearSessionHistory("parent", serverId = "A")
        val cleared = reducer.subagentEvidence.value.getValue("A")
        assertTrue(scopedChatMessages("A", "parent", cleared).isEmpty())
        assertTrue(projectSubagentActivities("A", "parent", globalTools, cleared, emptyList()).isEmpty())
        assertEquals(2, scopedChatMessages("B", "parent", reducer.subagentEvidence.value.getValue("B")).single().parts.size)
    }

    @Test fun liveV2ToolProgressStaysInItsActualServerHistoryWhenAllIdsCollide() {
        val reducer = EventReducer()
        for (server in listOf("A", "B")) {
            reducer.processEvent(SseEvent.MessageUpdated(
                Message.Assistant("message", "parent", time = TimeInfo(1), parentId = "user")), server)
            reducer.processEvent(SseEvent.NextToolCalled("parent", "message", "same-call", "subagent",
                buildJsonObject { put("agent", "agent-$server"); put("description", "$server task") }, 10), server)
            reducer.processEvent(SseEvent.NextToolProgress("parent", "message", "same-call",
                buildJsonObject { put("sessionID", "child-$server") }, JsonArray(emptyList()), 11), server)
        }
        reducer.processEvent(SseEvent.NextToolSuccess("parent", "message", "same-call",
            buildJsonObject { put("sessionID", "child-A") }, JsonArray(emptyList()), 12), "A")
        reducer.processEvent(SseEvent.SessionStatus("child-A", SessionStatus.Busy, 13), "A")
        val a = reducer.subagentEvidence.value.getValue("A")
        val tools = scopedChatMessages("A", "parent", a).flatMap { it.parts }.filterIsInstance<Part.Tool>()
        val card = projectSubagentActivities("A", "parent", tools, a, emptyList()).getValue("same-call")
        assertEquals("agent-A", card.agent)
        assertEquals("child-A", card.target?.sessionId)
        assertEquals(SubagentLifecycle.RUNNING, card.lifecycle)
        val b = reducer.subagentEvidence.value.getValue("B")
        val bTools = scopedChatMessages("B", "parent", b).flatMap { it.parts }.filterIsInstance<Part.Tool>()
        assertEquals("child-B", projectSubagentActivities("B", "parent", bTools, b, emptyList())
            .getValue("same-call").target?.sessionId)
    }

    @Test fun productionPendingIngressUsesRawAResponseAndScopedFamilyNotGlobalBParentage() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(parent("/same"),
            Session("child", parentId = "parent", directory = "/same", time = Session.Time(1, 10))))
        reducer.setSessions("B", listOf(parent("/same", 100),
            Session("child", parentId = "different-B-parent", directory = "/same", time = Session.Time(1, 100))))
        reducer.processEvent(SseEvent.PermissionAsked("A-permission", "child", "bash"), "A")
        reducer.processEvent(SseEvent.QuestionAsked("B-question", "child", emptyList()), "B")
        assertEquals("different-B-parent", reducer.sessions.value.first { it.id == "child" }.parentId)
        val result = reconcileChatPendingResponse(reducer, "A", "parent", "/same", null, true,
            reducer.captureSubagentRevision("A"), reducer.pendingSnapshotRevision(),
            permissions = listOf(PermissionRequest("A-permission", "child", "bash")),
            questions = listOf(QuestionRequest("A-question", "child", emptyList())))
        assertTrue(result.scopedApplied)
        assertEquals(1, result.permissionCount)
        assertEquals(1, result.questionCount)
        val aPending = reducer.subagentEvidence.value.getValue("A").pending
        assertEquals(setOf("A-permission", "A-question"), aPending.map { it.id }.toSet())
        assertEquals(listOf("B-question"), reducer.subagentEvidence.value.getValue("B").pending.map { it.id })
    }
}
