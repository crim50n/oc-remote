package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.BackgroundCommandsApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.ServerShellJob
import dev.minios.ocremote.domain.model.BackgroundSubagentRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundCommandsTest {
    private fun job(id: String = "sh_one", status: String = "running", started: Long = 10) =
        BackgroundCommand(id, "child", id, "./gradlew test", "Build", status, started)
    private fun shell(job: BackgroundCommand, status: String = "running", exit: Double? = null) =
        ServerShellJob(job.shellId, status, job.command, "/child", "bash", "/capture", exit = exit,
            metadata = buildJsonObject { put("sessionID", job.sessionId) }, time = ServerShellJob.Time(9))
    private fun binding(server: String = "A", revision: Long = 1) =
        BackgroundCommandsBinding(server, "parent", ServerConnection("https://fixture.example", null), revision, "/parent")

    private open inner class Backend : BackgroundCommandsBackend {
        var jobs: List<BackgroundCommand>? = listOf(job())
        var shellStatus = "running"
        var exit: Double? = null
        var lists = 0
        var reads = 0
        var resolves = 0
        var failure = false
        override suspend fun list(binding: BackgroundCommandsBinding): List<BackgroundCommand>? {
            lists++
            if (failure) throw IOException("fixture")
            return jobs
        }
        override suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand): BackgroundCommandsApi.Target {
            resolves++
            return BackgroundCommandsApi.Target(binding.parentSessionId, job, "/child", shell(job, shellStatus, exit))
        }
        override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
            cursor: Long): ServerShellJob.Output {
            reads++
            return ServerShellJob.Output("page-$cursor", cursor + 4, 12, false)
        }
    }

    @Test fun completedJobIsNotExitCodeSuccessAndUnknownStatesAreNotRunning() {
        val completed = job(status = "completed")
        assertEquals(BackgroundCommandStatus.COMPLETED, BackgroundCommandItem(completed).status)
        assertEquals(BackgroundCommandStatus.FAILED,
            BackgroundCommandItem(completed, shell = shell(completed, "exited", 7.0)).status)
        assertEquals(BackgroundCommandStatus.SUCCEEDED,
            BackgroundCommandItem(completed, shell = shell(completed, "exited", 0.0)).status)
        assertEquals(BackgroundCommandStatus.COMPLETED,
            BackgroundCommandItem(completed, shell = shell(completed, "exited")).status)
        assertEquals(BackgroundCommandStatus.UNKNOWN, BackgroundCommandItem(job(status = "future")).status)
        assertEquals(BackgroundCommandStatus.UNKNOWN, BackgroundCommandItem(job(), observed = false).status)
        assertEquals(BackgroundCommandStatus.CANCELLED, BackgroundCommandItem(job(status = "cancelled")).status)
        assertEquals(BackgroundCommandStatus.FAILED, BackgroundCommandItem(job(status = "error")).status)
        assertEquals(BackgroundCommandStatus.FAILED,
            BackgroundCommandItem(job(), shell = shell(job(), "timeout")).status)
    }

    @Test fun completedDescendantHistoryKeepsOwnerLabelsWithoutIncreasingRunningCount() = runTest {
        val first = job("job-a", status = "completed").copy(sessionId = "child-a")
        val second = job("job-b", status = "completed").copy(sessionId = "child-b")
        val local = job("job-root").copy(sessionId = "parent")
        val agents = listOf("child-a" to "Check tablet", "child-b" to "Check phone").map { (id, task) ->
            BackgroundSubagentRow(id, "build", task)
        }
        val backend = object : Backend() {
            override suspend fun retainedOwners(binding: BackgroundCommandsBinding, candidates: Set<String>) = emptySet<String>()
        }.apply { jobs = listOf(first, first, second, local) }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        val state = controller.state.value
        assertEquals(listOf(local.key), state.runningItems.map { it.job.key })
        assertEquals(mapOf("child-a" to "Check tablet", "child-b" to "Check phone", "parent" to "Current session"),
            backgroundCommandOwnerLabels(state, agents, "parent", "Current session"))
        backend.jobs = listOf(first)
        controller.refresh()
        advanceTimeBy(251)
        runCurrent()
        assertFalse(controller.openCommand(second.key, requireRunning = false))
        assertEquals(setOf(first.key, local.key), controller.state.value.overviewItems.map { it.job.key }.toSet())
    }

    @Test fun missingSnapshotRetainsBoundedUnknownHistoryNotInventedCompletion() {
        val old = (0 until 100).map { BackgroundCommandItem(job("sh_$it", started = it.toLong())) }
        val next = mergeBackgroundCommands(old, listOf(job("sh_current")))
        assertEquals(65, next.size)
        assertEquals(1, next.count { it.status == BackgroundCommandStatus.RUNNING })
        assertEquals(64, next.count { it.status == BackgroundCommandStatus.UNKNOWN })
        assertEquals(listOf(99L, 98L), next.drop(1).take(2).map { it.job.started })
        assertEquals(1, mergeBackgroundCommands(emptyList(), listOf(job(), job())).size)
    }

    @Test fun commandBadgeOnlyShowsActiveTasksInLoadedChat() {
        val running = BackgroundCommandsState(connected = true, supported = true,
            items = listOf(BackgroundCommandItem(job())))
        assertTrue(showBackgroundCommandActivity(true, false, running))
        assertFalse(showBackgroundCommandActivity(true, true, running))
        assertFalse(showBackgroundCommandActivity(false, false, running))
        assertFalse(showBackgroundCommandActivity(true, false, BackgroundCommandsState(supported = false)))
        val completed = running.copy(items = listOf(BackgroundCommandItem(job(status = "completed"))))
        assertEquals(0, completed.runningCount)
        assertFalse(showBackgroundCommandActivity(true, false, completed))
        assertEquals(1, completed.items.size) // History remains available through the session menu.
        for (status in listOf("completed", "cancelled", "error", "future")) {
            assertFalse(showBackgroundCommandActivity(true, false,
                running.copy(items = listOf(BackgroundCommandItem(job(status = status))))))
        }
        assertFalse(showBackgroundCommandActivity(true, false, running.copy(connected = false)))
        assertFalse(showBackgroundCommandActivity(true, false, running.copy(supported = null)))
        // The sibling subagent activity still has its own label/count; commands never modify it.
        assertEquals(ComposerActivity.BACKGROUND, composerActivity(true, false, false, 2))
    }

    @Test fun idleParentAndHistorylessChatDiscoverCommandsAndSseRefreshesExitStatus() = runTest {
        val backend = Backend()
        val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding(), signals)
        runCurrent()
        assertEquals(1, controller.state.value.runningCount)
        assertEquals(0, backend.reads) // no output polling while the panel is closed
        backend.jobs = emptyList()
        backend.shellStatus = "exited"
        backend.exit = 3.0
        signals.emit(Unit)
        runCurrent()
        advanceTimeBy(251)
        runCurrent()
        assertEquals(0, controller.state.value.runningCount)
        assertEquals(BackgroundCommandStatus.FAILED, controller.state.value.items.single().status)
        assertEquals(0, backend.reads)
    }

    @Test fun disconnectedUnknownStateRecoversWithoutParentActivityAndScopeSwapDoesNotLeak() = runTest {
        val backend = Backend()
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        assertEquals(1, controller.state.value.runningCount)
        controller.bind(null)
        assertEquals(0, controller.state.value.runningCount)
        assertEquals(BackgroundCommandStatus.UNKNOWN, controller.state.value.items.single().status)
        val before = backend.lists
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(before, backend.lists)
        controller.bind(binding())
        runCurrent()
        assertEquals(1, controller.state.value.runningCount)
        backend.jobs = emptyList()
        controller.bind(binding("B"))
        runCurrent()
        assertTrue(controller.state.value.items.isEmpty())
    }

    @Test fun unsupportedAndFailedReadsNeverBecomeEmptySuccessfulHistory() = runTest {
        val backend = Backend()
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        backend.failure = true
        controller.refresh()
        runCurrent()
        advanceTimeBy(251)
        runCurrent()
        assertTrue(controller.state.value.refreshFailed)
        assertEquals(BackgroundCommandStatus.UNKNOWN, controller.state.value.items.single().status)
        backend.failure = false
        backend.jobs = null
        controller.refresh()
        runCurrent()
        advanceTimeBy(251)
        runCurrent()
        assertEquals(false, controller.state.value.supported)
        assertEquals(0, controller.state.value.runningCount)
        assertEquals(1, controller.state.value.items.size)
    }

    @Test fun detailsReadOnlyWhenOpenedAndPageMemoryIsBounded() = runTest {
        val backend = Backend()
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        controller.open()
        controller.select(job().key)
        runCurrent()
        assertEquals("page-0", controller.state.value.output?.output)
        controller.nextPage()
        runCurrent()
        assertEquals("page-4", controller.state.value.output?.output)
        assertEquals(listOf(0L), controller.state.value.previousCursors)
        controller.previousPage()
        runCurrent()
        assertEquals("page-0", controller.state.value.output?.output)
        assertTrue(controller.state.value.previousCursors.isEmpty())
        controller.close()
        assertNull(controller.state.value.output)
    }

    @Test fun overviewOnlyOpensTheExactCurrentlyRunningCommandAndKeepsItsOutputViewer() = runTest {
        val retired = job(started = 9)
        val running = job(started = 10)
        val completed = job(id = "sh_done", status = "completed")
        val backend = Backend().apply { jobs = listOf(running, completed) }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()

        controller.openRunning(retired.key)
        controller.openRunning(completed.key)
        assertFalse(controller.state.value.open)
        assertNull(controller.state.value.selected)
        assertEquals(0, backend.reads)

        controller.openRunning(running.key)
        runCurrent()
        assertTrue(controller.state.value.open)
        assertEquals(running.key, controller.state.value.selected)
        assertEquals("page-0", controller.state.value.output?.output)
        controller.close()
        controller.bind(null)
        controller.openRunning(running.key)
        assertFalse(controller.state.value.open)
        assertNull(controller.state.value.selected)
    }

    @Test fun unifiedOverviewPrefersObservedJobOverReusedIdAndOpensHistoryOnlyByExactRun() = runTest {
        val old = job(started = 9)
        val running = job(started = 10)
        val completed = job(id = "sh_done", status = "completed")
        val state = BackgroundCommandsState(
            connected = true, supported = true,
            items = listOf(BackgroundCommandItem(old, observed = false), BackgroundCommandItem(completed),
                BackgroundCommandItem(running)),
        )
        assertEquals(setOf(running.key, completed.key), state.overviewItems.map { it.job.key }.toSet())
        assertEquals(listOf(running.key), state.runningItems.map { it.job.key })

        val backend = Backend().apply { jobs = listOf(completed, running) }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        assertFalse(controller.openCommand(old.key, requireRunning = false))
        assertFalse(controller.openCommand(completed.key, requireRunning = true))
        assertTrue(controller.openCommand(completed.key, requireRunning = false))
        assertFalse(controller.openCommand(running.key, requireRunning = true))
        runCurrent()
        assertEquals(completed.key, controller.state.value.selected)
        assertEquals("page-0", controller.state.value.output?.output)
    }

    @Test fun newestRunRemainsVisibleAndCancellableAlongsideOlderSettledRegistrationsOfTheSameShell() {
        val active = job(started = 10)
        val old = active.copy(started = 4, status = "completed", completed = 9)
        val verified = BackgroundCommandItem(active, shell = shell(active), ownerDirectory = "/child")
        for (items in listOf(listOf(BackgroundCommandItem(old), verified), listOf(verified, BackgroundCommandItem(old)))) {
            val state = BackgroundCommandsState(items = items, connected = true, supported = true, open = true,
                selected = active.key, cancellationSupported = true)
            assertEquals(listOf(verified), state.overviewItems)
            assertEquals(listOf(verified), state.runningItems)
            assertTrue(state.canCancel(active.key))
            assertNull(state.verifiedRunning(old.key))
            val consumed = mergeBackgroundCommands(items, listOf(active)).single { it.job.key == old.key }
            assertFalse(consumed.observed)
            assertEquals(BackgroundCommandStatus.COMPLETED, consumed.status)
        }
    }

    @Test fun conflictingRunsCannotIncreaseTheActiveCountOrArmStop() {
        val active = job(started = 10)
        val verified = BackgroundCommandItem(active, shell = shell(active), ownerDirectory = "/child")
        val state = BackgroundCommandsState(items = listOf(verified), connected = true, supported = true, open = true,
            selected = active.key, cancellationSupported = true)
        for (other in listOf(active.copy(started = 4), active.copy(started = 11), active.copy(status = "completed"),
            active.copy(status = "completed", started = 11), active.copy(started = 4, status = "future"))) {
            val ambiguous = state.copy(items = listOf(verified, BackgroundCommandItem(other)))
            assertEquals(0, ambiguous.runningCount)
            assertFalse(ambiguous.canCancel(active.key))
        }
        val duplicate = state.copy(items = mergeBackgroundCommands(state.items, listOf(active, active)))
        assertEquals(0, duplicate.runningCount)
        assertFalse(duplicate.canCancel(active.key))
        val replaced = state.copy(items = listOf(verified,
            BackgroundCommandItem(active.copy(started = 4, status = "completed", shellId = "sh_different"))))
        assertEquals(1, replaced.runningCount)
        assertFalse(replaced.canCancel(active.key))
    }

    @Test fun delayedOldServerSnapshotCannotPublishAfterRebind() = runTest {
        val entered = CompletableDeferred<Unit>()
        val held = CompletableDeferred<List<BackgroundCommand>>()
        val backend = object : Backend() {
            override suspend fun list(binding: BackgroundCommandsBinding): List<BackgroundCommand>? {
                if (binding.serverId == "A") {
                    entered.complete(Unit)
                    return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { held.await() }
                }
                return emptyList()
            }
        }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        assertTrue(entered.isCompleted)
        controller.bind(binding("B"))
        runCurrent()
        held.complete(listOf(job()))
        runCurrent()
        assertTrue(controller.state.value.items.isEmpty())
    }

    @Test fun lateOutputCannotReplaceAnotherTaskAndConfigurationChangeResetsDetails() = runTest {
        val first = job("sh_first")
        val second = job("sh_second")
        val entered = CompletableDeferred<Unit>()
        val held = CompletableDeferred<ServerShellJob.Output>()
        val backend = object : Backend() {
            override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
                cursor: Long): ServerShellJob.Output {
                if (target.job.shellId == first.shellId) {
                    entered.complete(Unit)
                    return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { held.await() }
                }
                return ServerShellJob.Output("second task", 4, 4, false)
            }
        }.apply { jobs = listOf(first, second) }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        controller.open()
        controller.select(first.key)
        runCurrent()
        assertTrue(entered.isCompleted)
        controller.select(second.key)
        runCurrent()
        assertEquals("second task", controller.state.value.output?.output)
        held.complete(ServerShellJob.Output("first task late", 4, 4, false))
        runCurrent()
        assertEquals("second task", controller.state.value.output?.output)
        controller.bind(binding(revision = 2))
        assertNull(controller.state.value.output)
        assertNull(controller.state.value.selected)
        assertFalse(controller.state.value.open)
        runCurrent()
        assertEquals(2, controller.state.value.runningCount)
    }

    @Test fun closingViewerCancelsObservationNotCommandsAndRejectsLateOutput() = runTest {
        val entered = CompletableDeferred<Unit>()
        val held = CompletableDeferred<ServerShellJob.Output>()
        val backend = object : Backend() {
            override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
                cursor: Long): ServerShellJob.Output {
                entered.complete(Unit)
                return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { held.await() }
            }
        }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        controller.open()
        controller.select(job().key)
        runCurrent()
        assertTrue(entered.isCompleted)
        controller.close()
        held.complete(ServerShellJob.Output("late closed output", 4, 4, false))
        runCurrent()
        assertFalse(controller.state.value.open)
        assertNull(controller.state.value.output)
        assertFalse(controller.state.value.detailLoading)
        assertEquals(1, controller.state.value.runningCount)
    }

    @Test fun slowHealthyOutputSurvivesPeriodicAndFrequentSseReconciliation() = runTest {
        for (frequentSse in listOf(false, true)) {
            val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val backend = object : Backend() {
                override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
                    cursor: Long): ServerShellJob.Output {
                    reads++
                    delay(11_000)
                    return ServerShellJob.Output("slow healthy output", 4, 4, false)
                }
            }
            val controller = BackgroundCommandsController(backgroundScope, backend)
            controller.bind(binding(), signals)
            runCurrent()
            controller.open()
            controller.select(job().key)
            runCurrent()
            repeat(20) {
                if (frequentSse) signals.emit(Unit)
                advanceTimeBy(500)
                runCurrent()
            }
            assertTrue(backend.lists >= 3)
            assertEquals(1, backend.reads)
            assertTrue(controller.state.value.detailLoading)
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals("slow healthy output", controller.state.value.output?.output)
            assertFalse(controller.state.value.outputUnavailable)
            assertFalse(controller.state.value.detailLoading)
            assertEquals(1, backend.reads)
            controller.bind(null)
            runCurrent()
        }
    }

    @Test fun configurationSwitchStillCancelsSlowOutputAndManualRefreshDeliberatelyRetries() = runTest {
        var cancelled = 0
        val backend = object : Backend() {
            override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
                cursor: Long): ServerShellJob.Output {
                reads++
                if (reads <= 2) {
                    try { awaitCancellation() }
                    finally { cancelled++ }
                }
                return ServerShellJob.Output("manual retry output", 4, 4, false)
            }
        }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        controller.open()
        controller.select(job().key)
        runCurrent()
        assertEquals(1, backend.reads)
        controller.bind(binding(revision = 2))
        runCurrent()
        assertEquals(1, cancelled)
        assertNull(controller.state.value.selected)
        assertNull(controller.state.value.output)
        assertFalse(controller.state.value.open)
        controller.open()
        controller.select(job().key)
        runCurrent()
        assertEquals(2, backend.reads)
        controller.refresh()
        runCurrent()
        assertEquals(2, cancelled)
        assertEquals(3, backend.reads)
        assertEquals("manual retry output", controller.state.value.output?.output)
        controller.bind(null)
        runCurrent()
    }

    @Test fun fixedSelectedTaskDoesNotStarveRotatingPoolAndPoolChangesKeepCursorSafe() = runTest {
        val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val rounds = mutableListOf<MutableList<String>>()
        val ended = mutableSetOf<String>()
        val backend = object : Backend() {
            override suspend fun list(binding: BackgroundCommandsBinding): List<BackgroundCommand>? {
                rounds.add(mutableListOf())
                return super.list(binding)
            }
            override suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand): BackgroundCommandsApi.Target {
                rounds.last().add(job.shellId)
                if (job.shellId in ended)
                    return BackgroundCommandsApi.Target(binding.parentSessionId, job, "/child", shell(job, "exited", 0.0))
                return super.resolve(binding, job)
            }
        }.apply { jobs = (0 until 24).map { job("sh_$it") } }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding(), signals)
        runCurrent()
        controller.open()
        controller.select(job("sh_0").key)
        runCurrent()
        repeat(4) {
            signals.emit(Unit)
            runCurrent()
            advanceTimeBy(251)
            runCurrent()
        }
        val fixedRounds = rounds.drop(1)
        assertEquals((0 until 24).map { "sh_$it" }.toSet(), fixedRounds.flatten().toSet())
        fixedRounds.forEach {
            assertTrue("Eight status slots including the prioritized task", it.distinct().size <= 8)
            assertTrue("Selected task keeps priority", "sh_0" in it)
        }
        // Completed/absent entries shrink the candidate pool, new jobs grow it, and a
        // different selected key is excluded from the new rotating pool.
        ended += (0 until 24).map { "sh_$it" }.filter { it !in setOf("sh_8", "sh_23") }
        backend.jobs = listOf(8, 23, 24, 25, 26).map { job("sh_$it") }
        controller.select(job("sh_23").key)
        runCurrent()
        val changedAt = rounds.size
        repeat(8) {
            signals.emit(Unit)
            runCurrent()
            advanceTimeBy(251)
            runCurrent()
        }
        val changedRounds = rounds.drop(changedAt)
        assertTrue(changedRounds.flatten().toSet().containsAll(setOf("sh_24", "sh_25", "sh_26")))
        changedRounds.forEach {
            assertTrue(it.distinct().size <= 8)
            assertTrue("sh_23" in it)
        }
        controller.bind(null)
        runCurrent()
    }

    @Test fun statusReadsAreCappedAndRotateAndHungReadHasDeadline() = runTest {
        val backend = Backend().apply { jobs = (0 until 24).map { job("sh_$it") } }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        assertEquals(8, backend.resolves)
        assertEquals(24, controller.state.value.runningCount)
        repeat(2) { controller.refresh(); runCurrent(); advanceTimeBy(251); runCurrent() }
        assertEquals(24, backend.resolves)
        val hung = object : Backend() {
            override suspend fun list(binding: BackgroundCommandsBinding): List<BackgroundCommand>? = awaitCancellation()
        }
        val limited = BackgroundCommandsController(backgroundScope, hung)
        limited.bind(binding())
        runCurrent()
        advanceTimeBy(12_001)
        runCurrent()
        assertTrue(limited.state.value.refreshFailed)
        assertFalse(limited.state.value.refreshing)
    }

    @Test fun explicitCancellationTargetsOneJobAndReconcilesWithoutOptimisticSuccess() = runTest {
        val selected = job("sh_first").copy(id = "job-selected")
        val sibling = job("sh_second").copy(id = "job-sibling")
        val requests = mutableListOf<String>()
        val backend = object : Backend() {
            override suspend fun supportsCancellation(binding: BackgroundCommandsBinding) = true
            override suspend fun cancel(binding: BackgroundCommandsBinding, target: BackgroundCommandCancellationTarget,
                admit: () -> Boolean): BackgroundCommandsApi.CancelResult {
                if (!admit()) return BackgroundCommandsApi.CancelResult.NOT_VERIFIED
                requests += target.job.id
                return BackgroundCommandsApi.CancelResult.ACKNOWLEDGED
            }
        }.apply { jobs = listOf(selected, sibling) }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        controller.open()
        controller.select(selected.key)
        runCurrent()
        controller.requestCancel(controller.state.value.items.first())
        val target = checkNotNull(controller.state.value.cancelConfirmation)
        assertTrue(requests.isEmpty())
        controller.confirmCancel(target)
        controller.confirmCancel(target)
        runCurrent()
        assertEquals(listOf("job-selected"), requests)
        assertEquals(BackgroundCommandCancellationStatus.REQUESTED,
            controller.state.value.cancellationStatuses[selected.key])
        assertEquals(2, controller.state.value.runningCount)
        assertFalse(controller.state.value.canCancel(selected.key))

        // A read-back, not HTTP 204, changes the execution status. The other job stays running.
        val before = backend.lists
        backend.jobs = listOf(selected.copy(status = "cancelled"), sibling)
        advanceTimeBy(251)
        runCurrent()
        assertTrue(backend.lists > before)
        assertEquals(BackgroundCommandStatus.CANCELLED, controller.state.value.items.first().status)
        assertEquals(1, controller.state.value.runningCount)
        backend.jobs = listOf(sibling)
        controller.refresh()
        runCurrent()
        advanceTimeBy(251)
        runCurrent()
        val consumed = controller.state.value.items.single { it.job.id == "job-selected" }
        assertFalse(consumed.observed)
        assertEquals(BackgroundCommandStatus.CANCELLED, consumed.status)
        assertEquals(listOf("job-selected"), requests)
    }

    @Test fun selectionAbaAndOwnerMoveDuringHeldPreflightCannotPost() = runTest {
        for (ownerMoves in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var ownerRevision = 0L
            var posts = 0
            val backend = object : Backend() {
                override suspend fun supportsCancellation(binding: BackgroundCommandsBinding) = true
                override suspend fun cancel(binding: BackgroundCommandsBinding, target: BackgroundCommandCancellationTarget,
                    admit: () -> Boolean): BackgroundCommandsApi.CancelResult {
                    entered.complete(Unit)
                    release.await()
                    if (!admit()) return BackgroundCommandsApi.CancelResult.NOT_VERIFIED
                    posts++
                    return BackgroundCommandsApi.CancelResult.ACKNOWLEDGED
                }
            }
            val controller = BackgroundCommandsController(backgroundScope, backend, ownerLocationRevision = { ownerRevision })
            controller.bind(binding())
            runCurrent()
            controller.open()
            controller.select(job().key)
            runCurrent()
            controller.requestCancel(controller.state.value.items.single())
            controller.confirmCancel(checkNotNull(controller.state.value.cancelConfirmation))
            runCurrent()
            assertTrue(entered.isCompleted)
            if (ownerMoves) ownerRevision += 2
            else {
                controller.select(null)
                controller.select(job().key)
            }
            release.complete(Unit)
            runCurrent()
            assertEquals(0, posts)
            assertEquals(BackgroundCommandCancellationStatus.NOT_VERIFIED,
                controller.state.value.cancellationStatuses[job().key])
            controller.bind(null)
        }
    }

    @Test fun failedAdmissionIsUnconfirmedAndNeverAutomaticallyRetried() = runTest {
        var calls = 0
        val backend = object : Backend() {
            override suspend fun supportsCancellation(binding: BackgroundCommandsBinding) = true
            override suspend fun cancel(binding: BackgroundCommandsBinding, target: BackgroundCommandCancellationTarget,
                admit: () -> Boolean): BackgroundCommandsApi.CancelResult {
                assertTrue(admit())
                calls++
                throw IOException("response lost after admission")
            }
        }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        controller.open()
        controller.select(job().key)
        runCurrent()
        controller.requestCancel(controller.state.value.items.single())
        controller.confirmCancel(checkNotNull(controller.state.value.cancelConfirmation))
        runCurrent()
        assertEquals(BackgroundCommandCancellationStatus.UNCONFIRMED,
            controller.state.value.cancellationStatuses[job().key])
        assertFalse(controller.state.value.canCancel(job().key))
        controller.refresh()
        advanceTimeBy(16_000)
        runCurrent()
        assertEquals(1, calls)
        assertEquals(BackgroundCommandStatus.RUNNING, controller.state.value.items.single().status)
    }

    @Test fun disconnectAfterDispatchKeepsUnconfirmedStatusOnReconnect() = runTest {
        val dispatched = CompletableDeferred<Unit>()
        val backend = object : Backend() {
            override suspend fun supportsCancellation(binding: BackgroundCommandsBinding) = true
            override suspend fun cancel(binding: BackgroundCommandsBinding, target: BackgroundCommandCancellationTarget,
                admit: () -> Boolean): BackgroundCommandsApi.CancelResult {
                assertTrue(admit())
                dispatched.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val controller = BackgroundCommandsController(backgroundScope, backend)
        controller.bind(binding())
        runCurrent()
        controller.open()
        controller.select(job().key)
        runCurrent()
        controller.requestCancel(controller.state.value.items.single())
        controller.confirmCancel(checkNotNull(controller.state.value.cancelConfirmation))
        runCurrent()
        assertTrue(dispatched.isCompleted)
        controller.bind(null)
        controller.bind(binding().copy(connectionRevision = 2))
        runCurrent()
        assertEquals(BackgroundCommandCancellationStatus.UNCONFIRMED,
            controller.state.value.cancellationStatuses[job().key])
        assertFalse(controller.state.value.canCancel(job().key))
    }
}
