package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.ServerShellJob
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionDetails
import dev.minios.ocremote.domain.model.SessionStatistics
import dev.minios.ocremote.domain.model.TimeInfo
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionDetailsManagerTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val session = Session(id = "s", directory = "/a", time = Session.Time(1, 1))
    private val shell = ServerShellJob("sh_1", "running", "pwd", "/a", "sh", "capture.out",
        metadata = buildJsonObject { put("sessionID", "s") }, time = ServerShellJob.Time(1))
    private val entry = SessionDetails.Instruction("notes", JsonPrimitive("server text"))
    private val message = MessageWithParts(Message.User("m", "s", time = TimeInfo(1)), listOf(Part.Text("t", "s", "m", "Meaningful context")))

    private inner class Gateway : SessionDetailsGateway {
        var instructionEntries = listOf(entry)
        var messages = listOf(message)
        var running = emptyList<ServerShellJob>()
        var known = mutableMapOf(shell.id to shell)
        var listFailure = false
        var putFailure = false
        var createFailure = false
        var createResult = shell
        var createGate: CompletableDeferred<Unit>? = null
        var contextGate: CompletableDeferred<Unit>? = null
        var instructionGate: CompletableDeferred<Unit>? = null
        var outputGate: CompletableDeferred<Unit>? = null
        var creates = 0
        var puts = 0
        var removes = 0
        val createDirectories = mutableListOf<String>()
        val outputCursors = mutableListOf<Long>()
        val reads = mutableListOf<String>()
        val directoryJobRequests = mutableListOf<Pair<String, String>>()
        override suspend fun instructions(session: Session): List<SessionDetails.Instruction> {
            val result = instructionEntries
            instructionGate?.let { withContext(NonCancellable) { it.await() } }
            if (listFailure) throw IOException("fixture read failure")
            return result
        }
        override suspend fun references(session: Session) = emptyList<SessionDetails.Reference>()
        override suspend fun context(session: Session): List<MessageWithParts> {
            reads += session.directory
            val result = messages
            contextGate?.let { withContext(NonCancellable) { it.await() } }
            return result
        }
        override suspend fun goal(session: Session): SessionDetails.Goal? = null
        override suspend fun statistics(from: Long?, to: Long?, project: String?, timezone: String): SessionStatistics = error("Unused fixture")
        override suspend fun put(session: Session, key: String, value: JsonElement) {
            puts++
            if (putFailure) throw IOException("fixture response lost")
            instructionEntries = listOf(SessionDetails.Instruction(key, value))
        }
        override suspend fun remove(session: Session, key: String) { removes++; instructionEntries = emptyList() }
        override suspend fun jobs(session: Session): List<ServerShellJob> {
            directoryJobRequests += "list" to session.directory
            if (listFailure) throw IOException("fixture read failure")
            return running
        }
        override suspend fun job(session: Session, id: String): ServerShellJob {
            directoryJobRequests += "get/$id" to session.directory
            return known[id] ?: throw OpenCodeHttpException(404, "ShellNotFoundError")
        }
        override suspend fun output(session: Session, id: String, cursor: Long): ServerShellJob.Output {
            directoryJobRequests += "output/$id" to session.directory
            outputCursors += cursor
            outputGate?.let { withContext(NonCancellable) { it.await() } }
            return ServerShellJob.Output("page at $cursor", cursor + 10, 30, false)
        }
        override suspend fun createJob(session: Session, command: String): ServerShellJob {
            directoryJobRequests += "create" to session.directory
            creates++; createDirectories += session.directory
            createGate?.let { withContext(NonCancellable) { it.await() } }
            if (createFailure) throw IOException("fixture response lost")
            return createResult.copy(command = command, cwd = session.directory).also { known[it.id] = it }
        }
        override suspend fun removeJob(session: Session, id: String) {
            directoryJobRequests += "remove/$id" to session.directory
            removes++; known.remove(id); running = running.filterNot { it.id == id }
        }
    }

    private fun TestScope.manager(gateway: Gateway, sessions: MutableStateFlow<List<Session>> = MutableStateFlow(listOf(session)),
        revision: MutableStateFlow<Long> = MutableStateFlow(0L), location: () -> Long = { 0L },
        drafts: SessionDetailsDraftStore = SessionDetailsDraftStore(), serverId: String = "server",
        connected: () -> Boolean = { true },
        canOpen: () -> Boolean = { true },
    ) = SessionDetailsManager(backgroundScope, gateway, connected, json, emptyFlow(), sessions,
        configurationRevision = { revision.value }, locationRevision = { location() }, revisionChanges = revision.map { Unit },
        serverId = serverId, serverLabel = "https://fixture", drafts = drafts, canOpen = canOpen)

    @Test fun turningExposureOffDoesNotCancelPendingJobOrRemoveItsResultAndDraft() = runTest {
        var enabled = true
        val gateway = Gateway()
        val manager = manager(gateway, canOpen = { enabled })
        manager.openJobs(session); runCurrent()
        val release = CompletableDeferred<Unit>()
        gateway.createGate = release
        manager.createJob("printf retained") {}; runCurrent()
        enabled = false
        assertTrue(manager.state.value.visible)
        assertTrue(manager.state.value.working)
        release.complete(Unit); runCurrent()
        assertFalse(manager.state.value.working)
        assertEquals(1, gateway.creates)
        assertEquals(0, gateway.removes)
        assertNotNull(manager.state.value.acknowledgement)
        manager.close(); manager.openJobs(session); runCurrent()
        assertFalse(manager.state.value.visible)
        assertEquals(0, gateway.removes)
    }

    private fun edit(manager: SessionDetailsManager) {
        manager.setPanel(SessionDetailsPanel.INSTRUCTIONS)
        manager.editInstruction()
        manager.updateInstructionDraft { it.copy(key = "notes", text = "Keep my draft\nAnd quotes \"here\"") }
    }

    @Test fun draftSurvivesClosePanelSwitchReadFailureAndViewModelRecreation() = runTest {
        val gateway = Gateway()
        val drafts = SessionDetailsDraftStore()
        val manager = manager(gateway, drafts = drafts)
        manager.open(session); edit(manager); runCurrent()
        val expected = manager.state.value.instructionDraft
        gateway.listFailure = true
        manager.refresh(); runCurrent()
        assertTrue(manager.state.value.refreshError)
        assertEquals(expected, manager.state.value.instructionDraft)
        manager.close(); manager.open(session); manager.setPanel(SessionDetailsPanel.REFERENCES); runCurrent()
        assertEquals(expected, manager.state.value.instructionDraft)
        val recreated = manager(gateway, drafts = drafts)
        recreated.open(session); recreated.setPanel(SessionDetailsPanel.INSTRUCTIONS); recreated.editInstruction()
        assertEquals(expected, recreated.state.value.instructionDraft)
        assertEquals(0, gateway.puts)
    }

    @Test fun refreshStartedBeforeTypingCannotReplaceTheDraftOnCompletion() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = Gateway().also { it.instructionGate = gate }
        val manager = manager(gateway)
        manager.open(session); manager.setPanel(SessionDetailsPanel.INSTRUCTIONS); runCurrent()
        manager.editInstruction(); manager.updateInstructionDraft { it.copy(key = "new", text = "Typed while loading") }
        gate.complete(Unit); runCurrent()
        assertEquals("Typed while loading", manager.state.value.instructionDraft?.text)
        assertEquals(listOf(entry), manager.state.value.instructions)
    }

    @Test fun failedInstructionWriteRetainsDraftAndAcknowledgedWriteSurvivesRefreshFailure() = runTest {
        val gateway = Gateway().also { it.putFailure = true }
        val manager = manager(gateway)
        manager.open(session); edit(manager); runCurrent()
        val expected = manager.state.value.instructionDraft
        manager.saveInstruction(); runCurrent()
        assertEquals(expected, manager.state.value.instructionDraft)
        assertTrue(manager.state.value.mutationUncertain)
        gateway.putFailure = false; gateway.listFailure = true
        manager.saveInstruction(); runCurrent()
        assertEquals(DetailsAcknowledgement.INSTRUCTION_SAVED, manager.state.value.acknowledgement)
        assertTrue(manager.state.value.refreshError)
        assertFalse(manager.state.value.mutationUncertain)
        assertNull(manager.state.value.instructionDraft)
        assertEquals(expected!!.text, (manager.state.value.instructions.single().value as JsonPrimitive).content)
    }

    @Test fun invalidInstructionNeverCallsApiAndStructuredDraftCannotSilentlySwitchToText() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); edit(manager)
        manager.updateInstructionDraft { it.copy(key = "Bad key") }
        manager.saveInstruction(); runCurrent()
        assertEquals(0, gateway.puts)
        assertEquals(InstructionIssue.KEY, manager.state.value.instructionIssue)
        manager.updateInstructionDraft { it.copy(key = "valid", advanced = true, jsonText = "{\"x\":1}") }
        manager.useAdvancedInstruction(false)
        assertTrue(manager.state.value.instructionDraft!!.advanced)
        assertEquals("{\"x\":1}", manager.state.value.instructionDraft?.jsonText)
    }

    @Test fun configAndLocationAbaBlockDraftSubmissionUntilExplicitRetarget() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val revision = MutableStateFlow(0L)
        var location = 0L
        val manager = manager(gateway, sessions, revision, { location })
        manager.open(session); edit(manager); runCurrent()
        val text = manager.state.value.instructionDraft?.text
        // Both intermediate values can be conflated; monotonic revisions still identify the ABA.
        revision.value = 1; revision.value = 2
        sessions.value = listOf(session.copy(directory = "/b")); location++
        sessions.value = listOf(session); location++
        manager.saveInstruction(); runCurrent()
        assertEquals(0, gateway.puts)
        assertTrue(manager.state.value.instructionContextChanged)
        assertEquals(text, manager.state.value.instructionDraft?.text)
        manager.prepareInstructionCopy(); manager.saveInstruction(); runCurrent()
        assertEquals(1, gateway.puts)
    }

    @Test fun staleContextCompletionAfterLocationAbaCannotPublishOrRestoreSelection() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        var location = 0L
        val manager = manager(gateway, sessions, location = { location })
        manager.open(session); manager.setPanel(SessionDetailsPanel.CONTEXT); runCurrent()
        manager.selectContext("m")
        val gate = CompletableDeferred<Unit>(); gateway.contextGate = gate
        manager.refresh(); runCurrent()
        sessions.value = listOf(session.copy(directory = "/b")); location++
        sessions.value = listOf(session); location++
        gate.complete(Unit); runCurrent()
        assertTrue(manager.state.value.context.isEmpty())
        assertNull(manager.state.value.selectedContextId)
        assertFalse(manager.state.value.loading)
        gateway.contextGate = null; gateway.messages = emptyList()
        manager.refresh(); runCurrent()
        assertNull(manager.state.value.selectedContextId)
    }

    @Test fun contextRefreshRemovingSelectedMessageReturnsToListWithoutChoosingAnUnrelatedMessage() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); manager.setPanel(SessionDetailsPanel.CONTEXT); runCurrent(); manager.selectContext("m")
        gateway.messages = listOf(message.copy(info = Message.User("other", "s", time = TimeInfo(2))))
        manager.refresh(); runCurrent()
        assertNull(manager.state.value.selectedContextId)
        assertEquals("other", manager.state.value.context.single().info.id)
    }

    @Test fun uncertainCommandIsRetainedAndCannotBeReplayedByRefreshReopenOrRecreation() = runTest {
        val gateway = Gateway().also { it.createFailure = true }
        val drafts = SessionDetailsDraftStore()
        val manager = manager(gateway, drafts = drafts)
        manager.openJobs(session); runCurrent(); manager.editCommand(); manager.updateCommand("touch result")
        manager.createJob("touch result") {}; manager.createJob("touch result") {}; runCurrent()
        assertEquals(1, gateway.creates)
        assertTrue(manager.state.value.commandUncertain)
        assertEquals("touch result", manager.state.value.command)
        manager.refresh(); runCurrent(); manager.close(); manager.openJobs(session); runCurrent()
        manager.createJob("touch result") {}; runCurrent()
        val recreated = manager(gateway, drafts = drafts)
        recreated.openJobs(session); runCurrent(); recreated.createJob("touch result") {}; runCurrent()
        assertEquals(1, gateway.creates)
        assertTrue(recreated.state.value.commandUncertain)
        // Explicitly preparing is a separate user decision; it does not execute anything itself.
        recreated.prepareAnotherCommand(); runCurrent()
        assertEquals(1, gateway.creates)
        gateway.createFailure = false
        recreated.createJob("touch result") {}; runCurrent()
        assertEquals(2, gateway.creates)
        assertEquals(DetailsAcknowledgement.JOB_CREATED, recreated.state.value.acknowledgement)
    }

    @Test fun commandInFlightReservesOnceAndRetainsUncertainCopyBeforeTheResponse() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = Gateway().also { it.createGate = gate }
        val drafts = SessionDetailsDraftStore()
        val manager = manager(gateway, drafts = drafts)
        manager.openJobs(session); runCurrent(); manager.createJob("pwd") {}; manager.createJob("pwd") {}; runCurrent()
        assertEquals(1, gateway.creates)
        val recreated = manager(gateway, drafts = drafts)
        recreated.openJobs(session); runCurrent()
        assertTrue(recreated.state.value.commandUncertain)
        assertEquals("pwd", recreated.state.value.command)
        recreated.createJob("pwd") {}; runCurrent()
        assertEquals(1, gateway.creates)
        gate.complete(Unit); runCurrent()
    }

    @Test fun cancelledControllerCannotAcknowledgeLateNonCancellableResponse() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = Gateway().also { it.createGate = gate }
        val drafts = SessionDetailsDraftStore()
        val owner = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + owner)
        val manager = SessionDetailsManager(scope, gateway, { true }, json, emptyFlow(), MutableStateFlow(listOf(session)),
            serverId = "server", drafts = drafts, canOpen = { true })
        var callbacks = 0
        manager.openJobs(session); runCurrent(); manager.createJob("pwd") { callbacks++ }; runCurrent()
        owner.cancel()
        gate.complete(Unit); runCurrent()
        assertEquals(0, callbacks)
        assertNull(manager.state.value.acknowledgement)
        val recreated = manager(gateway, drafts = drafts)
        recreated.openJobs(session); runCurrent()
        assertTrue(recreated.state.value.commandUncertain)
        assertEquals("pwd", recreated.state.value.command)
    }

    @Test fun acknowledgedCommandIsNotReportedAsFailedWhenTheFollowupListFails() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.openJobs(session); runCurrent()
        gateway.listFailure = true
        manager.createJob("pwd") {}; runCurrent()
        assertEquals(DetailsAcknowledgement.JOB_CREATED, manager.state.value.acknowledgement)
        assertEquals(shell.id, manager.state.value.selectedJob?.id)
        assertTrue(manager.state.value.refreshError)
        assertFalse(manager.state.value.commandUncertain)
        assertFalse(manager.state.value.mutationUncertain)
        assertEquals("", manager.state.value.command)
        manager.refresh(); runCurrent()
        assertEquals(1, gateway.creates)
    }

    @Test fun disconnectedCreateAcknowledgementKeepsCompletedJobForLookupAfterReconnectWithoutReplay() = runTest {
        var connected = true
        val sessions = MutableStateFlow(listOf(session))
        val gate = CompletableDeferred<Unit>()
        val gateway = Gateway().also {
            it.createGate = gate
            it.createResult = shell.copy(status = "exited", exit = 0.0, time = ServerShellJob.Time(1, 2))
        }
        val manager = manager(gateway, sessions, connected = { connected })
        var callbacks = 0
        manager.openJobs(session); runCurrent()
        manager.createJob("pwd") { callbacks++ }; runCurrent()
        assertEquals(1, gateway.creates)
        val requestsBeforeResponse = gateway.directoryJobRequests.toList()
        connected = false
        gate.complete(Unit); runCurrent()

        assertEquals(DetailsAcknowledgement.JOB_CREATED, manager.state.value.acknowledgement)
        assertEquals(shell.id, manager.state.value.selectedJob?.id)
        assertEquals("exited", manager.state.value.jobs.single().status)
        assertFalse(manager.state.value.commandUncertain)
        assertFalse(manager.state.value.mutationUncertain)
        assertFalse(manager.state.value.working)
        assertEquals("", manager.state.value.command)
        assertEquals(0, callbacks)
        assertEquals(requestsBeforeResponse, gateway.directoryJobRequests)

        manager.refresh(); manager.close(); manager.openJobs(session); runCurrent()
        assertEquals(requestsBeforeResponse, gateway.directoryJobRequests)
        connected = true
        // The completed command is never in LIST. Its acknowledged ID must still drive GET/output.
        assertTrue(gateway.running.isEmpty())
        manager.openJobs(session); runCurrent()
        assertEquals("exited", manager.state.value.selectedJob?.status)
        assertEquals("page at 0", manager.state.value.jobOutput?.output)
        assertTrue(gateway.directoryJobRequests.contains("get/${shell.id}" to "/a"))
        manager.selectJob(null); runCurrent()
        manager.selectJob(manager.state.value.jobs.single()); runCurrent()
        assertEquals(shell.id, manager.state.value.selectedJob?.id)
        assertEquals(DetailsAcknowledgement.JOB_CREATED, manager.state.value.acknowledgement)
        assertEquals(1, gateway.creates)
        assertEquals(0, callbacks)

        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        manager.refresh(); runCurrent()
        assertNull(manager.state.value.selectedJob)
        assertNull(manager.state.value.jobOutput)
        assertNull(manager.state.value.acknowledgement)
        assertFalse(gateway.directoryJobRequests.any { it.first.startsWith("get/") && it.second == "/b" })
        assertEquals(1, gateway.creates)
    }

    @Test fun disconnectedCreateCannotAcknowledgeIntoChangedConfigurationOrLocationAba() = runTest {
        for (configurationChange in listOf(false, true)) {
            var connected = true
            var location = 0L
            val revision = MutableStateFlow(0L)
            val sessions = MutableStateFlow(listOf(session))
            val gate = CompletableDeferred<Unit>()
            val gateway = Gateway().also { it.createGate = gate }
            val manager = manager(gateway, sessions, revision, { location }, connected = { connected })
            var callbacks = 0
            manager.openJobs(session); runCurrent()
            manager.createJob("pwd") { callbacks++ }; runCurrent()
            connected = false
            if (configurationChange) {
                revision.value = 1; revision.value = 2
            } else {
                sessions.value = listOf(session.copy(directory = "/b")); location++
                sessions.value = listOf(session); location++
            }
            // Reconcile at response publication too: intermediate flow emissions may be conflated.
            gate.complete(Unit); runCurrent()
            assertNull(manager.state.value.acknowledgement)
            assertNull(manager.state.value.selectedJob)
            assertTrue(manager.state.value.jobs.isEmpty())
            assertTrue(manager.state.value.commandUncertain)
            assertEquals("pwd", manager.state.value.command)
            assertEquals(0, callbacks)
            connected = true
            manager.refresh(); runCurrent()
            assertNull(manager.state.value.selectedJob)
            assertTrue(manager.state.value.jobs.isEmpty())
            assertEquals(1, gateway.creates)
        }
    }

    @Test fun unresolvedBlankDirectoryAllowsDraftEditingButMakesZeroJobApiCalls() = runTest {
        for (directory in listOf("", " \t\n")) {
            // Session.directory defaults to the empty string while its location is unresolved.
            val unresolved = Session(id = session.id, time = session.time).copy(directory = directory)
            val gateway = Gateway()
            val sessions = MutableStateFlow(listOf(unresolved))
            val manager = manager(gateway, sessions)
            manager.openJobs(unresolved); runCurrent()
            assertFalse(manager.state.value.jobsContextAvailable)
            manager.editCommand(); manager.updateCommand("Keep my local command")
            manager.createJob("Keep my local command") {}; manager.refresh(force = true)
            manager.selectJob(shell); manager.nextJobOutput(); manager.previousJobOutput()
            manager.removeJob(shell, manager.state.value.target); manager.prepareAnotherCommand()
            manager.close(); manager.openJobs(unresolved); runCurrent()
            assertEquals("Keep my local command", manager.state.value.command)
            assertFalse(manager.state.value.commandUncertain)
            assertFalse(manager.state.value.working)
            assertFalse(manager.state.value.loading)
            assertTrue(gateway.directoryJobRequests.isEmpty())

            // Resolution is a target change, not permission to submit the old draft automatically.
            sessions.value = listOf(session); runCurrent()
            assertTrue(manager.state.value.jobsContextAvailable)
            assertTrue(manager.state.value.commandContextChanged)
            manager.createJob("Keep my local command") {}; runCurrent()
            assertEquals(0, gateway.creates)
            manager.prepareAnotherCommand()
            manager.createJob("Keep my local command") {}; runCurrent()
            assertEquals(listOf("/a"), gateway.createDirectories)
            assertTrue(gateway.directoryJobRequests.all { it.second.isNotBlank() })
        }
    }

    @Test fun losingResolvedDirectoryBlocksQueuedJobReadsAndStaleRemoveCallbacks() = runTest {
        val gateway = Gateway().also { it.running = listOf(shell) }
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.openJobs(session); runCurrent(); manager.selectJob(shell); runCurrent()
        val captured = manager.state.value.target
        val previousRequests = gateway.directoryJobRequests.toList()
        // Queue a read, then invalidate its location before its coroutine gets to the gateway.
        manager.refresh()
        sessions.value = listOf(session.copy(directory = ""))
        runCurrent()
        manager.removeJob(shell, captured)
        manager.nextJobOutput(); manager.previousJobOutput(); runCurrent()
        assertFalse(manager.state.value.jobsContextAvailable)
        assertNull(manager.state.value.selectedJob)
        assertNull(manager.state.value.jobOutput)
        assertEquals(previousRequests, gateway.directoryJobRequests)
        assertEquals(0, gateway.removes)
    }

    @Test fun movedCommandDraftCannotRunInAnotherDirectoryAndLateCreateCannotInvokeUiCallback() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.openJobs(session); runCurrent(); manager.updateCommand("pwd")
        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        manager.createJob("pwd") {}; runCurrent()
        assertEquals(0, gateway.creates)
        assertTrue(manager.state.value.commandContextChanged)
        manager.prepareAnotherCommand()
        val gate = CompletableDeferred<Unit>(); gateway.createGate = gate
        var callbacks = 0
        manager.createJob("pwd") { callbacks++ }; runCurrent()
        sessions.value = listOf(session.copy(directory = "/c")); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("/b"), gateway.createDirectories)
        assertEquals(0, callbacks)
        assertNull(manager.state.value.selectedJob)
        assertTrue(manager.state.value.commandUncertain)
        assertEquals("pwd", manager.state.value.command)
    }

    @Test fun completedJobsRemainInspectableEvenThoughRunningListOmitsThemAndOutputUsesAbsoluteCursor() = runTest {
        val gateway = Gateway().also { it.running = listOf(shell) }
        val manager = manager(gateway)
        manager.openJobs(session); runCurrent(); manager.selectJob(shell); runCurrent()
        assertEquals(listOf(0L), gateway.outputCursors)
        manager.nextJobOutput(); runCurrent()
        assertEquals(listOf(0L, 10L), gateway.outputCursors)
        gateway.running = emptyList()
        gateway.known[shell.id] = shell.copy(status = "exited", exit = 0.0, time = ServerShellJob.Time(1, 2))
        manager.refresh(); runCurrent()
        assertEquals("exited", manager.state.value.selectedJob?.status)
        manager.selectJob(null); runCurrent()
        assertEquals("exited", manager.state.value.jobs.single().status)
        manager.selectJob(manager.state.value.jobs.single()); runCurrent()
        assertEquals(0L, gateway.outputCursors.last())
    }

    @Test fun missingJobClearsOutputAndStaleConfirmationCannotRemoveAnythingAtANewTarget() = runTest {
        val gateway = Gateway().also { it.running = listOf(shell) }
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.openJobs(session); runCurrent(); manager.selectJob(shell); runCurrent()
        val captured = manager.state.value.target
        gateway.running = emptyList(); gateway.known.clear()
        manager.refresh(); runCurrent()
        assertTrue(manager.state.value.jobMissing)
        assertNull(manager.state.value.jobOutput)
        manager.removeJob(shell, captured); runCurrent()
        assertEquals(0, gateway.removes)
        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        manager.removeJob(shell, captured); runCurrent()
        assertEquals(0, gateway.removes)
    }

    @Test fun navigationRecoveryIsServerScopedAndCapacityNeverEvictsAnotherDirtyDraft() = runTest {
        val gateway = Gateway()
        val drafts = SessionDetailsDraftStore(capacity = 1)
        val first = manager(gateway, drafts = drafts)
        first.open(session); edit(first)
        val second = manager(gateway, drafts = drafts, serverId = "other-server")
        second.open(session); second.editInstruction()
        assertNull(second.state.value.instructionDraft)
        assertTrue(second.state.value.recoveryFull)
        val restored = manager(gateway, drafts = drafts)
        restored.open(session)
        assertEquals("Keep my draft\nAnd quotes \"here\"", restored.state.value.instructionDraft?.text)
    }
}
