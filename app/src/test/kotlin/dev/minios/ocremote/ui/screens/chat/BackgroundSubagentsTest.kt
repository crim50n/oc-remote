package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.PendingInteraction
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.domain.model.SubagentJob
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundSubagentsTest {
    private fun job(child: String = "child", owner: String = "parent", started: Long = 10,
        status: String = "running", completed: Long? = null, id: String = child) =
        SubagentJob(id, owner, child, "agent", "Task", null, status, started, completed)

    private fun session(id: String = "child", parent: String? = "parent", busy: Long? = null,
        idle: Long? = null, outcome: String? = null) =
        Session(id, parentId = parent, serverId = "A", outcome = outcome,
            time = Session.Time(1, maxOf(busy ?: 0, idle ?: 0, 1), busy = busy, idle = idle))

    private fun count(jobs: List<SubagentJob> = listOf(job()),
        evidence: ScopedSubagentEvidence = ScopedSubagentEvidence("A")) =
        activeBackgroundSubagentCount("A", "parent", evidence, BackgroundSubagentSnapshot("A", "parent", jobs))

    @Test fun dialogRowsAndCountShareNestedUnloadedAndRefreshedScopedJobsWithoutToolCards() {
        val direct = job("direct", started = 20)
        val nested = job("nested", owner = "direct", started = 30)
        val unloaded = job("unloaded", owner = "unloaded-owner", started = 40)
        val foreign = job("foreign", started = 50)
        val snapshot = BackgroundSubagentSnapshot("A", "parent", listOf(
            direct.copy(id = "old", status = "completed", started = 1, completed = 10),
            direct, nested, unloaded, foreign,
        ))
        var evidence = ScopedSubagentEvidence("A", sessions = mapOf(
            "direct" to session("direct"),
            "nested" to session("nested", "direct"),
            "foreign" to session("foreign").copy(serverId = "B"),
        ))
        fun selected(current: BackgroundSubagentSnapshot = snapshot) =
            activeBackgroundSubagentJobs("A", "parent", evidence, current)
        var state = ChatUiState(activeBackgroundSubagents = selected())
        assertEquals(listOf("unloaded", "nested", "direct"), state.activeBackgroundSubagents.map { it.childSessionId })
        assertEquals(3, state.activeBackgroundSubagentCount)
        assertEquals(emptyMap<String, dev.minios.ocremote.domain.model.SubagentActivity>(), state.subagentActivities)
        evidence = evidence.copy(statuses = mapOf("direct" to SessionStatus.Idle), unknownStatuses = setOf("nested"))
        state = state.copy(activeBackgroundSubagents = selected())
        assertEquals(listOf(unloaded), state.activeBackgroundSubagents)
        assertEquals(1, state.activeBackgroundSubagentCount)
        val refreshed = snapshot.copy(jobs = snapshot.jobs + unloaded.copy(
            id = "new-generation", started = 60, status = "cancelled", completed = 70))
        state = state.copy(activeBackgroundSubagents = selected(refreshed))
        assertEquals(emptyList<SubagentJob>(), state.activeBackgroundSubagents)
        assertEquals(0, state.activeBackgroundSubagentCount)
        assertEquals(emptyList<SubagentJob>(), activeBackgroundSubagentJobs("B", "parent", evidence, snapshot))
        assertEquals(emptyList<SubagentJob>(), activeBackgroundSubagentJobs("A", "other-parent", evidence, snapshot))
    }

    @Test fun authoritativeBackgroundJobDoesNotRequireAnyVisibleToolOrLoadedChild() {
        assertEquals(1, count())
        assertEquals(0, count(emptyList()))
        assertEquals(0, count(emptyList(), ScopedSubagentEvidence("A",
            sessions = mapOf("child" to session(busy = 20)),
            statuses = mapOf("child" to SessionStatus.Busy))))
    }

    @Test fun repeatedAndResumedJobsCountDistinctChildrenAndLatestGenerationOnly() {
        assertEquals(2, count(listOf(job(id = "one"), job(id = "duplicate"), job("second"))))
        assertEquals(0, count(listOf(job(), job(started = 20, status = "cancelled", completed = 30))))
        assertEquals(1, count(listOf(job(status = "completed", completed = 15), job(started = 20))))
        assertEquals(0, count(listOf(job(), job(status = "completed", completed = 15))))
        assertEquals(0, count(listOf(job(), job(status = "error"))))
    }

    @Test fun terminalOrUnknownJobStatusesNeverBecomeRunningEvenIfExecutionIsBusy() {
        val evidence = ScopedSubagentEvidence("A", statuses = mapOf("child" to SessionStatus.Busy))
        for (status in listOf("completed", "error", "cancelled", "future-status", "")) {
            assertEquals(status, 0, count(listOf(job(status = status)), evidence))
        }
        assertEquals(0, count(listOf(job(completed = 30)), evidence))
    }

    @Test fun pendingQuestionsPermissionsAndRetryAreNotRunning() {
        val pending = listOf(
            PendingInteraction.Permission(SseEvent.PermissionAsked("permission", "child", "bash")),
            PendingInteraction.Question(SseEvent.QuestionAsked("question", "child", emptyList())),
        )
        pending.forEach {
            assertEquals(0, count(evidence = ScopedSubagentEvidence("A", pending = listOf(it),
                statuses = mapOf("child" to SessionStatus.Busy))))
        }
        assertEquals(0, count(evidence = ScopedSubagentEvidence("A",
            statuses = mapOf("child" to SessionStatus.Retry(1, "retry", 100)))))
    }

    @Test fun idleUnknownAndLaterExecutionEndBeatStaleRunningJob() {
        assertEquals(0, count(evidence = ScopedSubagentEvidence("A",
            statuses = mapOf("child" to SessionStatus.Idle))))
        assertEquals(0, count(evidence = ScopedSubagentEvidence("A", unknownStatuses = setOf("child"))))
        for (outcome in listOf("succeeded", "failed", "interrupted", "future-outcome", null)) {
            assertEquals(outcome, 0, count(evidence = ScopedSubagentEvidence("A",
                sessions = mapOf("child" to session(busy = 10, idle = 20, outcome = outcome)),
                statuses = mapOf("child" to SessionStatus.Busy))))
        }
        assertEquals(1, count(listOf(job(started = 30)), ScopedSubagentEvidence("A",
            sessions = mapOf("child" to session(busy = 30, idle = 20, outcome = "succeeded")))))
    }

    @Test fun serverAndExactParentSnapshotAreRequiredEvenWhenEveryBareIdCollides() {
        val snapshot = BackgroundSubagentSnapshot("A", "parent", listOf(job()))
        val evidence = ScopedSubagentEvidence("A")
        assertEquals(0, activeBackgroundSubagentCount("B", "parent", evidence, snapshot))
        assertEquals(0, activeBackgroundSubagentCount("A", "other-parent", evidence, snapshot))
        assertEquals(0, activeBackgroundSubagentCount("A", "parent", evidence.copy(serverId = "B"), snapshot))
        assertEquals(0, activeBackgroundSubagentCount("A", "parent", evidence, snapshot.copy(serverId = "B")))
        assertEquals(0, activeBackgroundSubagentCount("A", "parent", evidence, null))
        assertEquals(0, count(evidence = evidence.copy(sessions = mapOf("child" to session().copy(serverId = "B")))))
    }

    @Test fun exactScopedEndpointIncludesNestedBackgroundWorkButNotAllBusyDescendants() {
        val sessions = listOf(session("parent", null), session("child", idle = 20, outcome = "succeeded"),
            session("nested", "child", busy = 30), session("foreground-only", "parent", busy = 30))
        val evidence = ScopedSubagentEvidence("A", sessions = sessions.associateBy { it.id })
        assertEquals(1, count(listOf(job("nested", "child", started = 30)), evidence))
        assertEquals(0, count(emptyList(), evidence))
        // Bounded family loading may omit an owner. The exact query response still proves membership.
        assertEquals(1, count(listOf(job("deep-child", "unloaded-owner")), evidence))
    }

    @Test fun knownWrongParentUnrelatedOwnerAndCyclesCannotSupplyCount() {
        assertEquals(0, count(evidence = ScopedSubagentEvidence("A",
            sessions = mapOf("child" to session(parent = "other-parent")))))
        assertEquals(0, count(listOf(job(owner = "other-root")), ScopedSubagentEvidence("A",
            sessions = mapOf("other-root" to session("other-root", null)))))
        assertEquals(0, count(listOf(job(owner = "cycle")), ScopedSubagentEvidence("A",
            sessions = mapOf("cycle" to session("cycle", "cycle")))))
        assertEquals(0, count(listOf(job("parent", "parent"))))
    }

    @Test fun parentIdleAndChildSseUpdateWithoutToolCardsAndForeignServerDoesNotContaminate() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(session("parent", null), session()))
        val snapshot = BackgroundSubagentSnapshot("A", "parent", listOf(job()))
        fun current() = activeBackgroundSubagentCount("A", "parent",
            reducer.subagentEvidence.value.getValue("A"), snapshot)
        reducer.processEvent(SseEvent.SessionStatus("child", SessionStatus.Busy, 10), "A")
        reducer.processEvent(SseEvent.SessionIdle("parent"), "A")
        assertEquals(1, current())
        reducer.processEvent(SseEvent.SessionIdle("child", timestamp = 20, outcome = "failed"), "B")
        assertEquals(1, current())
        reducer.processEvent(SseEvent.QuestionAsked("q", "child", emptyList()), "A")
        assertEquals(0, current())
        reducer.processEvent(SseEvent.QuestionReplied("child", "q"), "A")
        assertEquals(1, current())
        reducer.processEvent(SseEvent.SessionIdle("child", timestamp = 30, outcome = "interrupted"), "A")
        assertEquals(0, current())
    }

    @Test fun reconnectHidesUnknownUntilFreshStatusReconciliationWithoutParentActivity() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(session("parent", null), session(busy = 10)))
        fun current() = count(evidence = reducer.subagentEvidence.value.getValue("A"))
        assertEquals(1, current())
        reducer.clearTransientForServer("A")
        assertEquals(0, current())
        reducer.reconcileSubagentStatuses("A", reducer.captureSubagentRevision("A"),
            mapOf("child" to SessionStatus.Busy))
        assertEquals(1, current())
        reducer.reconcileSubagentStatuses("A", reducer.captureSubagentRevision("A"),
            mapOf("child" to SessionStatus.Idle))
        assertEquals(0, current())
    }

    @Test fun absentChildExecutionEndAndPendingEvidenceStillOverrideTheJobSnapshot() {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(session("parent", null)))
        fun current() = count(evidence = reducer.subagentEvidence.value.getValue("A"))
        assertEquals(1, current())
        reducer.processEvent(SseEvent.PermissionAsked("permission", "child", "bash"), "A")
        assertEquals(0, current())
        reducer.processEvent(SseEvent.PermissionReplied("child", "permission"), "A")
        assertEquals(1, current())
        reducer.processEvent(SseEvent.SessionIdle("child", outcome = "succeeded", timestamp = 20), "A")
        assertEquals(0, current())
    }

    @Test fun existingForegroundAlwaysWinsAndIdleWithoutBackgroundRemainsHidden() {
        assertEquals(ComposerActivity.FOREGROUND, composerActivity(true, false, true, 5))
        assertEquals(ComposerActivity.BACKGROUND, composerActivity(true, false, false, 2))
        assertEquals(ComposerActivity.HIDDEN, composerActivity(true, false, false, 0))
        assertEquals(ComposerActivity.HIDDEN, composerActivity(false, false, true, 5))
        assertEquals(ComposerActivity.HIDDEN, composerActivity(true, true, true, 5))
    }
}
