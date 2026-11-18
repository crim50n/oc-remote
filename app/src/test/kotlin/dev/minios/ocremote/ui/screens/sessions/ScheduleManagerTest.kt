package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.data.api.FeatureUnavailableException
import dev.minios.ocremote.domain.model.ServerSchedule
import dev.minios.ocremote.domain.model.Session
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleManagerTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val clock = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC)
    private val session = Session(id = "s", directory = "/a", time = Session.Time(1, 1))
    private val entry = ServerSchedule("sch_1", "s", "Build", buildJsonObject { put("every", "1 hour") },
        "UTC", "active", buildJsonObject { put("type", "prompt"); put("prompt", "Check build") }, runCount = 0)

    private inner class Gateway : ScheduleGateway {
        var entries = listOf(entry)
        var createCalls = 0
        var pauseCalls = 0
        var removeCalls = 0
        var listFailure = false
        var createFailure = false
        var available = true
        var gate: CompletableDeferred<Unit>? = null
        var createGate: CompletableDeferred<Unit>? = null
        val requests = mutableListOf<Pair<String, JsonObject>>()
        override suspend fun requireAvailable(session: Session, force: Boolean) {
            gate?.await()
            if (!available) throw FeatureUnavailableException(FeatureAvailability.DISABLED)
        }
        override suspend fun list(sessionId: String): List<ServerSchedule> {
            if (listFailure) throw IOException("fixture list failure")
            return entries
        }
        override suspend fun create(sessionId: String, request: JsonObject): ServerSchedule {
            createCalls++; requests += sessionId to request
            createGate?.let { withContext(NonCancellable) { it.await() } }
            if (createFailure) throw IOException("fixture write failure")
            return entry.also { entries = entries + it }
        }
        override suspend fun pause(id: String, pause: Boolean): ServerSchedule {
            pauseCalls++
            return entry.copy(status = if (pause) "paused" else "active").also { entries = listOf(it) }
        }
        override suspend fun remove(id: String) { removeCalls++; entries = emptyList() }
    }

    private fun TestScope.manager(gateway: Gateway, sessions: MutableStateFlow<List<Session>> = MutableStateFlow(listOf(session)),
        revision: MutableStateFlow<Long> = MutableStateFlow(0L), location: () -> Long = { 0L },
        canOpen: () -> Boolean = { true }): ScheduleManager =
        ScheduleManager(backgroundScope, gateway, { true }, json, sessions,
            configurationRevision = { revision.value }, locationRevision = { location() },
            revisionChanges = revision.map { Unit }, clock = clock, canOpen = canOpen)

    @Test fun turningExposureOffPreservesOpenedDraftAndSettlesPendingCreateWithoutStoppingSchedules() = runTest {
        var enabled = false
        val gateway = Gateway()
        val manager = manager(gateway, canOpen = { enabled })
        manager.open(session); runCurrent()
        assertFalse(manager.state.value.visible)
        enabled = true
        manager.open(session); runCurrent(); edit(manager)
        val draft = manager.state.value.draft
        val release = CompletableDeferred<Unit>()
        gateway.createGate = release
        manager.submit(); runCurrent()
        enabled = false
        assertTrue(manager.state.value.visible)
        assertTrue(manager.state.value.working)
        assertEquals(draft, manager.state.value.draft)
        release.complete(Unit); runCurrent()
        assertFalse(manager.state.value.working)
        assertNotNull(manager.state.value.acknowledgement)
        assertEquals(1, gateway.createCalls)
        assertEquals(0, gateway.pauseCalls)
        assertEquals(0, gateway.removeCalls)
        manager.close(); manager.open(session); runCurrent()
        assertFalse(manager.state.value.visible)
    }

    private fun edit(manager: ScheduleManager) {
        manager.edit()
        manager.updateDraft { it.copy(name = "Keep me", prompt = "First line\nSecond line") }
    }

    @Test fun dismissRefreshAndReopenRetainWholeDraftAndOnlyExplicitDiscardClearsIt() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent(); edit(manager)
        manager.updateDraft { it.copy(amount = "4", unit = ScheduleUnit.HOURS, advancedExpanded = true,
            advanced = """{"ends":{"times":3}}""") }
        val expected = manager.state.value.draft
        manager.close(); manager.open(session); runCurrent()
        assertEquals(expected, manager.state.value.draft)
        assertTrue(manager.state.value.editing)
        manager.refresh(force = true); runCurrent()
        assertEquals(expected, manager.state.value.draft)
        manager.keepDraft(); manager.edit()
        assertEquals(expected, manager.state.value.draft)
        assertEquals(0, gateway.createCalls)
        manager.discardDraft()
        assertNull(manager.state.value.draft)
    }

    @Test fun failedCreateKeepsInputAndRefreshNeverResubmitsExplicitRetryCanSucceed() = runTest {
        val gateway = Gateway().also { it.createFailure = true }
        val manager = manager(gateway)
        manager.open(session); runCurrent(); edit(manager)
        val expected = manager.state.value.draft
        manager.submit(); manager.submit(); runCurrent()
        assertEquals(1, gateway.createCalls)
        assertTrue(manager.state.value.error)
        assertEquals(expected, manager.state.value.draft)
        gateway.createFailure = false
        manager.close(); manager.open(session); runCurrent()
        assertEquals(1, gateway.createCalls)
        assertEquals(expected, manager.state.value.draft)
        manager.submit(); runCurrent()
        assertEquals(2, gateway.createCalls)
        assertEquals(gateway.requests[0], gateway.requests[1])
        assertNull(manager.state.value.draft)
        assertEquals(ScheduleAcknowledgement.CREATED, manager.state.value.acknowledgement)
    }

    @Test fun acknowledgedCreateAndSubsequentReadFailureRemainDistinct() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent(); edit(manager)
        gateway.listFailure = true
        manager.submit(); runCurrent()
        assertEquals(ScheduleAcknowledgement.CREATED, manager.state.value.acknowledgement)
        assertTrue(manager.state.value.refreshError)
        assertFalse(manager.state.value.error)
        assertNull(manager.state.value.draft)
        manager.refresh(true); runCurrent()
        assertEquals(1, gateway.createCalls)
    }

    @Test fun movedSessionKeepsDraftBlockedUntilExplicitPrepareAndNeverAutoSubmits() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent(); edit(manager)
        val expected = manager.state.value.draft
        sessions.value = listOf(session.copy(directory = "/b", workspaceId = "remote")); runCurrent()
        manager.submit(); runCurrent()
        assertTrue(manager.state.value.contextChanged)
        assertEquals(expected, manager.state.value.draft)
        assertEquals(0, gateway.createCalls)
        manager.prepareCopy(); runCurrent()
        assertFalse(manager.state.value.contextChanged)
        assertEquals(0, gateway.createCalls)
        assertEquals("/b", manager.state.value.draftTarget?.directory)
        manager.submit(); runCurrent()
        assertEquals(1, gateway.createCalls)
    }

    @Test fun conflatedConfigurationAbaIsCaughtByMonotonicRevision() = runTest {
        val gateway = Gateway()
        val revision = MutableStateFlow(0L)
        val manager = manager(gateway, revision = revision)
        manager.open(session); runCurrent(); edit(manager)
        revision.value = 2 // A -> B -> A can conflate; the revision cannot return to 0.
        manager.submit(); runCurrent()
        assertTrue(manager.state.value.contextChanged)
        assertEquals(0, gateway.createCalls)
        assertNotNull(manager.state.value.draft)
    }

    @Test fun locationAbaIsCaughtEvenWhenDirectoryReturnsToOriginal() = runTest {
        val gateway = Gateway()
        var location = 0L
        val manager = manager(gateway, location = { location })
        manager.open(session); runCurrent(); edit(manager)
        location = 2
        manager.submit(); runCurrent()
        assertTrue(manager.state.value.contextChanged)
        assertEquals(0, gateway.createCalls)
    }

    @Test fun contextChangeDuringCapabilityCheckPreventsMutation() = runTest {
        val gateway = Gateway()
        val revision = MutableStateFlow(0L)
        val manager = manager(gateway, revision = revision)
        manager.open(session); runCurrent(); edit(manager)
        val gate = CompletableDeferred<Unit>()
        gateway.gate = gate
        manager.submit(); runCurrent()
        assertTrue(manager.state.value.working)
        revision.value = 1
        gate.complete(Unit); runCurrent()
        assertEquals(0, gateway.createCalls)
        assertNotNull(manager.state.value.draft)
    }

    @Test fun lateNonCancellableWriteCannotClearDraftOrAcknowledgeNewScope() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent(); edit(manager)
        val expected = manager.state.value.draft
        val release = CompletableDeferred<Unit>()
        gateway.createGate = release
        manager.submit(); runCurrent()
        assertEquals(1, gateway.createCalls)
        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        release.complete(Unit); runCurrent()
        assertEquals(expected, manager.state.value.draft)
        assertNull(manager.state.value.acknowledgement)
        assertTrue(manager.state.value.contextChanged)
        assertFalse(manager.state.value.working)
    }

    @Test fun oldEntryCannotPauseOrDeleteAfterMoveAndNewReadControlsKnownState() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent()
        val old = manager.state.value.entries.single()
        sessions.value = listOf(session.copy(directory = "/b"))
        manager.pause(old); manager.remove(old); runCurrent()
        assertEquals(0, gateway.pauseCalls)
        assertEquals(0, gateway.removeCalls)
        manager.refresh(); runCurrent()
        manager.pause(manager.state.value.entries.single()); runCurrent()
        assertEquals("paused", manager.state.value.entries.single().status)
        assertEquals(ScheduleAcknowledgement.PAUSED, manager.state.value.acknowledgement)
        manager.pause(manager.state.value.entries.single()); runCurrent()
        assertEquals("active", manager.state.value.entries.single().status)
        assertEquals(ScheduleAcknowledgement.RESUMED, manager.state.value.acknowledgement)
    }

    @Test fun draftCanBeEditedOfflineWithoutBypassingCapabilityGate() = runTest {
        val gateway = Gateway()
        val manager = ScheduleManager(backgroundScope, gateway, { false }, json, clock = clock, canOpen = { true })
        manager.open(session); edit(manager); manager.submit(); runCurrent()
        assertEquals(0, gateway.createCalls)
        assertNotNull(manager.state.value.draft)
        assertNotEquals(FeatureAvailability.AVAILABLE, manager.state.value.availability)
    }

    @Test fun dismissDuringCreateDoesNotCancelOrRepeatTheRequestAndKeepsItsAcknowledgement() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent(); edit(manager)
        val release = CompletableDeferred<Unit>()
        gateway.createGate = release
        manager.submit(); runCurrent()
        manager.close(); manager.open(session); runCurrent()
        assertTrue(manager.state.value.working)
        assertEquals(1, gateway.createCalls)
        release.complete(Unit); runCurrent()
        assertEquals(ScheduleAcknowledgement.CREATED, manager.state.value.acknowledgement)
        assertNull(manager.state.value.draft)
        assertEquals(1, gateway.createCalls)
    }

    @Test fun disabledFeatureKeepsDraftEditableAndRequiresRefreshBeforeExplicitSubmission() = runTest {
        val gateway = Gateway().also { it.available = false }
        val manager = manager(gateway)
        manager.open(session); runCurrent(); edit(manager)
        assertEquals(FeatureAvailability.DISABLED, manager.state.value.availability)
        manager.updateDraft { it.copy(prompt = "Retained while disabled") }
        manager.submit(); runCurrent()
        assertEquals(0, gateway.createCalls)
        gateway.available = true
        manager.refresh(true); runCurrent()
        assertEquals(0, gateway.createCalls)
        assertEquals("Retained while disabled", manager.state.value.draft?.prompt)
        manager.submit(); runCurrent()
        assertEquals(1, gateway.createCalls)
    }
}
