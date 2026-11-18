package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class SubagentRecoveryScopeTest {
    @Test fun identicalDirectoryButDifferentWorkspaceIsNotTheParentStatusResponseScope() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(
            Session("child", parentId = "parent", directory = "/same", workspaceId = "other", time = Session.Time(1, 1))))
        val evidence = reducer.subagentEvidence.value.getValue("A")
        assertFalse(subagentRecoveryChildren("A", evidence, listOf("child"), false, "/same", "parent")
            .single().statusInParentScope)
        assertTrue(subagentRecoveryChildren("A", evidence, listOf("missing"), false, "/same", "parent").isEmpty())
        assertTrue(subagentRecoveryChildren("B", evidence, listOf("child"), false, "/same", "other").isEmpty())
        assertTrue(subagentRecoveryChildren("A", evidence, listOf("missing"), true, "/same", "parent")
            .single().statusInParentScope)
    }

    @Test fun menuOriginalIdentityAndLocationComeFromOneRealServerSnapshotAndTitleChangesRemainValid() {
        val reducer = EventReducer()
        val a = Session("parent", projectId = "project-A", directory = "/A", workspaceId = "workspace-A",
            title = "Original", time = Session.Time(5, 10))
        reducer.setSessions("A", listOf(a))
        reducer.setSessions("B", listOf(a.copy(projectId = "project-B", directory = "/B",
            workspaceId = "workspace-B", time = Session.Time(99, 100))))
        val captured = sessionMenuOriginalSnapshot("A", "parent", reducer.subagentEvidence.value["A"])!!
        assertEquals("parent", captured.id)
        assertEquals("A", captured.serverId)
        assertEquals("/A", captured.directory)
        assertEquals("workspace-A", captured.workspaceId)
        assertEquals(5L, captured.time.created)
        assertEquals("project-A", captured.projectId)
        reducer.processEvent(SseEvent.SessionRenamed("parent", "Renamed only", 200), "A")
        val renamed = sessionMenuOriginalSnapshot("A", "parent", reducer.subagentEvidence.value["A"])!!
        assertEquals("Renamed only", renamed.title)
        assertEquals(captured.time.created, renamed.time.created)
        assertEquals(captured.projectId, renamed.projectId)
        assertEquals("/A", captured.directory) // Captured object remains immutable.
        assertNull(sessionMenuOriginalSnapshot("B", "parent", reducer.subagentEvidence.value["A"]))
        assertNull(sessionMenuOriginalSnapshot("A", "missing", reducer.subagentEvidence.value["A"]))
        reducer.processEvent(SseEvent.SessionArchiveChanged("parent", true, 300), "A")
        assertNull(sessionMenuOriginalSnapshot("A", "parent", reducer.subagentEvidence.value["A"]))
    }
}
