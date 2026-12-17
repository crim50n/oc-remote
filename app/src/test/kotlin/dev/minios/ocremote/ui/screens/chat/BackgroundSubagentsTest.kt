package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.FamilyBackgroundJob
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.BackgroundJobRun
import dev.minios.ocremote.domain.model.BackgroundSubagentRow
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.domain.model.SubagentJob
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundSubagentsTest {
    private val root = session("parent", null)
    private val child = session("child")
    private val nested = session("nested", "child")

    private fun session(id: String, parent: String? = "parent") =
        Session(id, parentId = parent, serverId = "A", time = Session.Time(1, 1))

    private fun evidence(vararg children: Session) =
        ScopedSubagentEvidence("A", sessions = (listOf(root) + children).associateBy { it.id })

    private fun job(owner: String, id: String = "job-$owner", status: String = "running", started: Long = 10,
        completed: Long? = null) = FamilyBackgroundJob(id, owner, status, started, completed)

    private fun subagent(session: Session, id: String = "job-${session.id}", status: String = "running", started: Long = 10,
        completed: Long? = null): FamilyBackgroundJob {
        val owner = requireNotNull(session.parentId)
        return job(owner, id, status, started, completed).copy(
            subagent = SubagentJob(id, owner, session.id, "review", "Task", null, status, started, completed),
        )
    }

    private fun snapshot(vararg jobs: FamilyBackgroundJob) = BackgroundJobSnapshot("A", root.id, jobs.toList())

    private fun rows(evidence: ScopedSubagentEvidence, jobs: BackgroundJobSnapshot? = null) =
        activeBackgroundSubagents("A", root.id, evidence, jobs)

    private fun ids(evidence: ScopedSubagentEvidence, jobs: BackgroundJobSnapshot? = null) =
        rows(evidence, jobs).map { it.sessionId }

    @Test fun onlyTheBusyGrandchildAppearsWithoutAJobOrToolCardAndItClearsOnIdle() {
        val reducer = EventReducer()
        val sibling = session("sibling", null)
        val cousin = session("cousin", sibling.id)
        reducer.setSessions("A", listOf(root, child, nested, sibling, cousin))
        fun current() = reducer.subagentEvidence.value.getValue("A")
        reducer.reconcileSubagentStatuses("A", reducer.captureSubagentRevision("A"),
            mapOf(root.id to SessionStatus.Busy, nested.id to SessionStatus.Busy, cousin.id to SessionStatus.Busy))
        val state = ChatUiState(activeBackgroundSubagents = rows(current()))
        assertEquals(listOf(nested.id), state.activeBackgroundSubagents.map { it.sessionId })
        assertEquals(1, state.activeBackgroundSubagentCount)
        assertEquals(emptyMap<String, Any>(), state.subagentActivities)

        reducer.processEvent(SseEvent.SessionIdle(nested.id, timestamp = 20, outcome = "succeeded"), "B")
        assertEquals(listOf(nested.id), ids(current()))
        reducer.processEvent(SseEvent.SessionIdle(nested.id, timestamp = 30, outcome = "succeeded"), "A")
        assertEquals(emptyList<String>(), ids(current()))
    }

    @Test fun retryingDescendantStaysVisibleWithoutKeepingAnIdleAncestor() {
        val family = evidence(child, nested).copy(statuses = mapOf(nested.id to SessionStatus.Retry(2, "later", 4000)))
        assertEquals(listOf(nested.id), ids(family))
        assertEquals(true, rows(family).single().waiting)
        assertEquals(emptyList<String>(), ids(family.copy(unknownStatuses = setOf(nested.id))))
    }

    @Test fun aRunningJobKeepsItsIdleOwnerAndAncestorsButNotSiblingBranches() {
        val branch = session("branch")
        val family = evidence(child, nested, branch).copy(statuses = mapOf(
            root.id to SessionStatus.Idle, child.id to SessionStatus.Idle, nested.id to SessionStatus.Idle,
        ))
        assertEquals(listOf(child.id, nested.id), ids(family, snapshot(job(nested.id))))
        assertEquals(listOf(child.id), ids(family, snapshot(job(child.id))))
        assertEquals(emptyList<String>(), ids(family, snapshot(job(root.id))))
    }

    @Test fun theSubagentJobIsOwnedByTheChildItRunsEvenAfterItsReplyEnds() {
        val family = evidence(child, nested).copy(statuses = mapOf(
            child.id to SessionStatus.Idle, nested.id to SessionStatus.Idle,
        ))
        assertEquals(listOf(
            BackgroundSubagentRow(child.id, null, null),
            BackgroundSubagentRow(nested.id, "review", "Task"),
        ), rows(family, snapshot(subagent(nested))))
        assertEquals(emptyList<String>(), ids(family, snapshot(subagent(nested, status = "completed", completed = 11))))
        // A terminal job does not hide an independently running session.
        assertEquals(listOf(nested.id), ids(family.copy(statuses = mapOf(nested.id to SessionStatus.Busy)),
            snapshot(subagent(nested, status = "cancelled", completed = 11))))
    }

    @Test fun unverifiedArchivedAndForeignBranchesCannotAppearOrKeepAnAncestorVisible() {
        val archived = session("archived").copy(time = Session.Time(1, 2, archived = 2))
        val archivedDescendant = session("archived-descendant", archived.id)
        val foreign = session("foreign").copy(serverId = "B")
        val cycle = session("cycle", "cycle")
        val sibling = session("sibling", null)
        val family = evidence(child, nested, archived, archivedDescendant, foreign, cycle, sibling).copy(
            statuses = listOf("missing", archived.id, archivedDescendant.id, foreign.id, cycle.id, sibling.id)
                .associateWith { SessionStatus.Busy },
        )
        val jobs = snapshot(job("missing"), job(archivedDescendant.id), job(cycle.id), job(sibling.id),
            subagent(session("missing", child.id)), subagent(nested.copy(parentId = sibling.id)),
            subagent(child.copy(parentId = child.id)), subagent(root.copy(parentId = child.id)))
        assertEquals(emptyList<String>(), ids(family, jobs))
        val rootedCycle = family.copy(sessions = family.sessions + (root.id to root.copy(parentId = child.id)))
        assertEquals(emptyList<String>(), ids(rootedCycle, snapshot(job(nested.id))))
        assertEquals(emptyList<String>(), ids(family, snapshot(job(nested.id)).copy(serverId = "B")))
        assertEquals(emptyList<String>(), ids(family, snapshot(job(nested.id)).copy(parentSessionId = sibling.id)))
        assertEquals(emptyList<String>(), ids(family.copy(serverId = "B"), snapshot(job(nested.id))))
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(root, child, nested))
        reducer.processEvent(SseEvent.SessionDeleted(child), "A")
        assertEquals(emptyList<String>(), ids(reducer.subagentEvidence.value.getValue("A"), snapshot(job(nested.id))))
    }

    @Test fun finishedUnknownOrSupersededJobsAreNotKeptAndDuplicateRowsDoNotInflateTheCount() {
        val family = evidence(child, nested)
        for (status in listOf("completed", "error", "cancelled", "future-status")) {
            assertEquals(status, emptyList<String>(), ids(family, snapshot(job(nested.id, status = status))))
        }
        assertEquals(emptyList<String>(), ids(family, snapshot(job(nested.id, completed = 20))))
        assertEquals(emptyList<String>(), ids(family, snapshot(job(nested.id), job(nested.id, status = "completed"))))
        // A terminal job of another generation cannot hide a distinct job still running here.
        assertEquals(listOf(child.id, nested.id), ids(family, snapshot(
            subagent(nested), subagent(nested, id = "next", status = "cancelled", started = 20))))
        assertEquals(listOf(child.id, nested.id), ids(family, snapshot(
            subagent(nested), subagent(nested, id = "next"), job(nested.id, id = "other-kind"))))
    }

    @Test fun terminalJobEventsBeatDelayedRestButDoNotAffectOtherServersOwnersOrGenerations() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(root, child, nested))
        val running = job(nested.id)
        fun current(job: FamilyBackgroundJob = running) =
            ids(reducer.subagentEvidence.value.getValue("A"), snapshot(job))
        reducer.processEvent(SseEvent.BackgroundJobEnded(running.run, shell = false), "B")
        reducer.processEvent(SseEvent.BackgroundJobEnded(
            BackgroundJobRun(running.id, child.id, running.started), shell = false), "A")
        assertEquals(listOf(child.id, nested.id), current())
        reducer.processEvent(SseEvent.BackgroundJobEnded(running.run, shell = false), "A")
        assertEquals(emptyList<String>(), current())
        assertEquals(listOf(child.id, nested.id), current(running.copy(started = 20)))
    }

    @Test fun pendingInputOnlyChangesTheLabelAndReconnectDoesNotReuseHistoricActivity() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(root, child))
        fun current() = reducer.subagentEvidence.value.getValue("A")
        reducer.processEvent(SseEvent.PermissionAsked("request", child.id, "bash"), "A")
        assertEquals(emptyList<String>(), ids(current()))
        assertEquals(listOf(BackgroundSubagentRow(child.id, null, null, waiting = true)),
            rows(current(), snapshot(job(child.id))))
        reducer.processEvent(SseEvent.SessionStatus(child.id, SessionStatus.Busy, 20), "A")
        assertEquals(listOf(child.id), ids(current()))
        reducer.clearTransientForServer("A")
        assertEquals(emptyList<String>(), ids(current()))
        reducer.reconcileSubagentStatuses("A", reducer.captureSubagentRevision("A"), mapOf(child.id to SessionStatus.Busy))
        assertEquals(listOf(child.id), ids(current()))
    }

    @Test fun existingForegroundAlwaysWinsAndIdleWithoutBackgroundRemainsHidden() {
        assertEquals(ComposerActivity.FOREGROUND, composerActivity(true, false, true, 5))
        assertEquals(ComposerActivity.BACKGROUND, composerActivity(true, false, false, 2))
        assertEquals(ComposerActivity.HIDDEN, composerActivity(true, false, false, 0))
        assertEquals(ComposerActivity.HIDDEN, composerActivity(false, false, true, 5))
        assertEquals(ComposerActivity.HIDDEN, composerActivity(true, true, true, 5))
    }
}
