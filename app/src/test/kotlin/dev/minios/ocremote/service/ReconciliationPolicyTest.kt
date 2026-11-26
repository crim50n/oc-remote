package dev.minios.ocremote.service

import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReconciliationPolicyTest {
    @Test
    fun `disconnect retires scheduled work and late ingress cannot read`() = runTest {
        val lock = Any()
        val sseJob = Job(backgroundScope.coroutineContext[Job])
        var owner: Job? = sseJob
        val registry = ServerReconciliationJobs(backgroundScope, lock) { owner }
        var reads = 0

        registry.start("profile", sseJob) { reads++ }
        synchronized(lock) {
            owner = null
            sseJob.cancel()
            registry.cancel("profile")
        }
        registry.start("profile", sseJob) { reads++ }
        runCurrent()
        assertEquals(0, reads)
    }

    @Test
    fun `retired SSE job cannot replace current reconciliation for the same profile`() = runTest {
        val lock = Any()
        val first = Job(backgroundScope.coroutineContext[Job])
        val second = Job(backgroundScope.coroutineContext[Job])
        var owner: Job? = first
        val registry = ServerReconciliationJobs(backgroundScope, lock) { owner }
        val events = mutableListOf<String>()

        fun start(job: Job, label: String) {
            registry.start("profile", job) {
                events += "start $label"
                try {
                    awaitCancellation()
                } finally {
                    events += "cancel $label"
                }
            }
        }

        start(first, "first")
        runCurrent()
        synchronized(lock) {
            owner = second
            registry.cancel("profile")
        }
        start(second, "second")
        runCurrent()
        start(first, "late")
        runCurrent()
        assertEquals(listOf("start first", "cancel first", "start second"), events)

        registry.cancel("profile")
        runCurrent()
        assertEquals("cancel second", events.last())
    }

    @Test
    fun `message reconciliation keeps only newest changed sessions`() {
        val remote = (1L..25L).map { updated -> session("session-$updated", updated) }

        val selected = sessionsNeedingMessageReconciliation(emptyMap(), remote)

        assertEquals(20, selected.size)
        assertEquals((25L downTo 6L).toList(), selected.map { it.time.updated })
    }

    @Test
    fun `message reconciliation skips unchanged sessions`() {
        val local = session("same", updated = 10)
        val changed = session("changed", updated = 11)

        val selected = sessionsNeedingMessageReconciliation(
            localSessions = mapOf(local.id to local, changed.id to changed.copy(time = Session.Time(1, 10))),
            remoteSessions = listOf(local, changed),
        )

        assertEquals(listOf("changed"), selected.map(Session::id))
    }

    private fun session(id: String, updated: Long) = Session(
        id = id,
        time = Session.Time(created = 1, updated = updated),
    )
}
