package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.FeatureUnavailableException
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.ServerArtifact
import dev.minios.ocremote.domain.model.Session
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArtifactManagerTest {
    private val session = Session("session", directory = "/a", time = Session.Time(1, 1))
    private fun content(id: String = "art_a", title: String = "A") = ServerArtifact.Content(
        ServerArtifact(id, "local", session.id, title, "index.html", "/api/experimental/artifacts/$id/view/",
            ServerArtifact.Time(1, 1)), mapOf("index.html" to "<h1>$title</h1>", "style.css" to "body {}"))

    private inner class Gateway : ArtifactGateway {
        val stored = linkedMapOf("art_a" to content(), "art_b" to content("art_b", "B"))
        val publications = mutableListOf<Triple<ArtifactTarget, String?, ArtifactDraftText>>()
        val removals = mutableListOf<Pair<ArtifactTarget, String>>()
        val reads = mutableListOf<Pair<ArtifactTarget, String>>()
        var available = true
        var readFailure = false
        var listFailure = false
        var publishFailure = false
        var capabilityGate: CompletableDeferred<Unit>? = null
        var readGate: CompletableDeferred<Unit>? = null
        var publishGate: CompletableDeferred<Unit>? = null
        override suspend fun requireAvailable(target: ArtifactTarget, force: Boolean) {
            capabilityGate?.let { withContext(NonCancellable) { it.await() } }
            if (!available) throw FeatureUnavailableException(FeatureAvailability.DISABLED)
        }
        override suspend fun providers(target: ArtifactTarget) = listOf(
            ServerArtifact.Provider("local", "Local", listOf("static"), true),
            ServerArtifact.Provider("custom", "Custom", listOf("static", "server-code"), false))
        override suspend fun list(target: ArtifactTarget): List<ServerArtifact> {
            if (listFailure) throw IOException("fixture list")
            return stored.values.map { it.info }
        }
        override suspend fun read(target: ArtifactTarget, id: String): ServerArtifact.Content {
            reads += target to id
            val captured = stored.getValue(id)
            readGate?.let { withContext(NonCancellable) { it.await() } }
            if (readFailure) throw IOException("fixture read")
            return captured
        }
        override suspend fun publish(target: ArtifactTarget, id: String?, text: ArtifactDraftText): ServerArtifact {
            publications += Triple(target, id, text)
            publishGate?.let { withContext(NonCancellable) { it.await() } }
            if (publishFailure) throw IOException("fixture write: acknowledgement unavailable")
            val actualId = id ?: "art_created_${publications.size}"
            val info = ServerArtifact(actualId, if (id == null) text.provider!! else stored.getValue(id).info.provider,
                target.sessionId, text.title.trim(), text.entry, "https://published.example/$actualId",
                ServerArtifact.Time(1, 2))
            stored[actualId] = ServerArtifact.Content(info, text.files)
            return info
        }
        override suspend fun remove(target: ArtifactTarget, id: String) {
            removals += target to id
            stored.remove(id)
        }
    }

    private fun TestScope.manager(gateway: Gateway, sessions: MutableStateFlow<List<Session>> = MutableStateFlow(listOf(session)),
        revision: MutableStateFlow<Long> = MutableStateFlow(0L), location: () -> Long = { 0L }, connected: () -> Boolean = { true },
        canOpen: () -> Boolean = { true }) =
        ArtifactManager(backgroundScope, gateway, connected, emptyFlow(), sessions, { revision.value }, { _ -> location() },
            revision.map { Unit }, "https://server.example", canOpen = canOpen)

    @Test fun turningExposureOffKeepsFilesAndPendingPublicationAccessibleWithoutDeletion() = runTest {
        var enabled = true
        val gateway = Gateway()
        val manager = manager(gateway, canOpen = { enabled })
        manager.open(session); runCurrent(); newDraft(manager)
        val files = manager.state.value.files
        val release = CompletableDeferred<Unit>()
        gateway.publishGate = release
        manager.publish(); runCurrent()
        enabled = false
        assertTrue(manager.state.value.visible)
        assertTrue(manager.state.value.working)
        assertEquals(files, manager.state.value.files)
        release.complete(Unit); runCurrent()
        assertNotNull(manager.state.value.acknowledged)
        assertEquals(files, manager.state.value.files)
        assertEquals(1, gateway.publications.size)
        assertTrue(gateway.removals.isEmpty())
        manager.close(); manager.open(session); runCurrent()
        assertFalse(manager.state.value.visible)
        assertEquals(files, manager.state.value.files)
    }

    private fun newDraft(manager: ArtifactManager) {
        manager.edit(true)
        manager.setTitle("My result")
        manager.putFile("index.html", "<h1>Draft</h1>")
    }

    @Test fun switchingArtifactsFilesAndDismissRetainsEveryKeystrokeAndPendingPath() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent()
        manager.read(gateway.stored.getValue("art_a").info); runCurrent(); manager.edit(false)
        manager.putFile("index.html", "A dirty html")
        manager.selectFile("style.css"); manager.putFile("style.css", "A dirty css")
        manager.setNewFilePath("pending/new.txt")
        val a = manager.state.value.draft!!
        manager.back(); runCurrent()
        manager.read(gateway.stored.getValue("art_b").info); runCurrent(); manager.edit(false)
        manager.putFile("index.html", "B dirty html")
        val b = manager.state.value.draft!!
        manager.resumeDraft(a.key)
        assertEquals(a, manager.state.value.draft)
        assertEquals("style.css", manager.state.value.draft?.selectedFile)
        manager.close(); manager.open(session); runCurrent()
        assertEquals(a, manager.state.value.draft)
        manager.resumeDraft(b.key)
        assertEquals(b, manager.state.value.draft)
        assertEquals(2, manager.state.value.drafts.size)
        assertTrue(gateway.publications.isEmpty())
    }

    @Test fun switchingSessionsAndNewDraftsDoesNotEvictWork() = runTest {
        val gateway = Gateway()
        val other = session.copy(id = "other", directory = "/other")
        val sessions = MutableStateFlow(listOf(session, other))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent(); newDraft(manager)
        val original = manager.state.value.draft!!
        manager.back(); runCurrent(); newDraft(manager)
        assertNotEquals(original.key, manager.state.value.draft?.key)
        manager.open(other); runCurrent(); newDraft(manager)
        manager.open(session); runCurrent()
        assertEquals(2, manager.state.value.drafts.size)
        manager.resumeDraft(original.key)
        assertEquals(original, manager.state.value.draft)
    }

    @Test fun localSaveIsOnlyCheckpointAndFurtherEditsRemainUnpublished() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent(); newDraft(manager)
        assertTrue(manager.state.value.draft!!.dirty)
        manager.saveLocalDraft()
        assertFalse(manager.state.value.draft!!.dirty)
        assertTrue(manager.state.value.draft!!.unpublished)
        assertNull(manager.state.value.acknowledged)
        assertTrue(gateway.publications.isEmpty())
        manager.putFile("index.html", "More changes")
        assertTrue(manager.state.value.draft!!.dirty)
        manager.back(); runCurrent()
        assertEquals("More changes", manager.state.value.drafts.single().text.files["index.html"])
    }

    @Test fun failedPublicationRetainsInputBlocksReplayAndExplicitNewCopyPreservesSource() = runTest {
        val gateway = Gateway().also { it.publishFailure = true }
        val manager = manager(gateway)
        manager.open(session); runCurrent(); newDraft(manager)
        val before = manager.state.value.draft!!
        manager.publish(); manager.publish(); runCurrent()
        assertEquals(1, gateway.publications.size)
        assertTrue(manager.state.value.error)
        assertTrue(manager.state.value.draft!!.uncertain)
        assertEquals(before.text, manager.state.value.draft?.text)
        manager.refresh(true); manager.close(); manager.open(session); runCurrent()
        manager.publish(); runCurrent()
        assertEquals(1, gateway.publications.size)
        gateway.publishFailure = false
        manager.prepareCopy(); runCurrent()
        assertEquals(1, gateway.publications.size)
        assertNull(manager.state.value.provider)
        manager.setProvider("local"); manager.publish(); runCurrent()
        assertEquals(2, gateway.publications.size)
        assertTrue(manager.state.value.drafts.first { it.key == before.key }.uncertain)
        assertNotNull(manager.state.value.acknowledged)
    }

    @Test fun publicationAckAndFailedReadRefreshStaySeparateAndCannotCreateDuplicate() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent(); newDraft(manager)
        gateway.readFailure = true
        manager.publish(); runCurrent()
        val ack = manager.state.value.acknowledged!!
        assertEquals("art_created_1", ack.id)
        assertFalse(manager.state.value.error)
        assertTrue(manager.state.value.refreshError)
        assertFalse(manager.state.value.draft!!.unpublished)
        assertEquals(ack, manager.state.value.draft?.base?.info)
        assertEquals(ack, manager.state.value.entries.first())
        manager.publish(); manager.refresh(true); runCurrent()
        assertEquals(1, gateway.publications.size)
        assertEquals(ack, manager.state.value.acknowledged)
        assertTrue(manager.state.value.refreshError)
        gateway.readFailure = false
        manager.refresh(true); runCurrent()
        assertFalse(manager.state.value.refreshError)
        manager.putFile("index.html", "Update after ack")
        manager.publish(); runCurrent()
        assertEquals(ack.id, gateway.publications.last().second)
    }

    @Test fun conflictRefreshNeverRebasesDirtyFilesAndNewCopyDoesNotOverwriteOriginal() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent()
        manager.read(gateway.stored.getValue("art_a").info); runCurrent(); manager.edit(false)
        manager.putFile("index.html", "Local edit")
        val base = manager.state.value.draft!!.base
        gateway.stored["art_a"] = content().copy(files = mapOf("index.html" to "Other writer"))
        manager.publish(); runCurrent()
        assertTrue(manager.state.value.conflict)
        assertTrue(gateway.publications.isEmpty())
        manager.refresh(true); runCurrent()
        assertEquals(base, manager.state.value.draft?.base)
        assertEquals("Local edit", manager.state.value.files["index.html"])
        manager.publish(); runCurrent()
        assertTrue(gateway.publications.isEmpty())
        manager.prepareCopy(); runCurrent(); manager.setProvider("local"); manager.publish(); runCurrent()
        assertNull(gateway.publications.single().second)
        assertEquals("Other writer", gateway.stored.getValue("art_a").files["index.html"])
    }

    @Test fun movedDraftKeepsLocalNavigationAndNeedsExplicitCopy() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent(); newDraft(manager); manager.putFile("extra.txt", "Keep me")
        val original = manager.state.value.draft!!
        sessions.value = listOf(session.copy(directory = "/b", workspaceId = "remote")); runCurrent()
        manager.selectFile("extra.txt"); manager.putFile("extra.txt", "Still editable")
        manager.publish(); runCurrent()
        assertTrue(manager.state.value.contextChanged)
        assertEquals("extra.txt", manager.state.value.draft?.selectedFile)
        assertTrue(gateway.publications.isEmpty())
        manager.close(); manager.open(sessions.value.single()); runCurrent()
        assertTrue(manager.state.value.contextChanged)
        manager.prepareCopy(); runCurrent(); manager.setProvider("local")
        assertFalse(manager.state.value.contextChanged)
        assertNotEquals(original.key, manager.state.value.draft?.key)
        manager.publish(); runCurrent()
        assertEquals("/b", gateway.publications.single().first.directory)
        assertEquals("remote", gateway.publications.single().first.workspaceId)
        assertEquals("Still editable", gateway.publications.single().third.files["extra.txt"])
    }

    @Test fun movedPublishedDraftRefreshesCatalogWithoutReadingOriginalArtifactInNewScope() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent()
        manager.read(gateway.stored.getValue("art_a").info); runCurrent(); manager.edit(false)
        manager.putFile("index.html", "Keep old-scope draft")
        val reads = gateway.reads.size
        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        manager.refresh(true); runCurrent()
        assertEquals(reads, gateway.reads.size)
        assertEquals("Keep old-scope draft", manager.state.value.files["index.html"])
        assertTrue(manager.state.value.contextChanged)
    }

    @Test fun configurationAndLocationAbaBlockDraftEvenWhenDirectoryReturns() = runTest {
        val gateway = Gateway()
        val revision = MutableStateFlow(0L)
        var location = 0L
        val manager = manager(gateway, revision = revision, location = { location })
        manager.open(session); runCurrent(); newDraft(manager)
        revision.value = 2 // A -> B -> A can conflate; monotonic revision still changes.
        manager.publish(); runCurrent()
        assertTrue(manager.state.value.contextChanged)
        assertTrue(gateway.publications.isEmpty())
        manager.prepareCopy(); runCurrent(); manager.setProvider("local")
        location = 2
        manager.publish(); runCurrent()
        assertTrue(manager.state.value.contextChanged)
        assertTrue(gateway.publications.isEmpty())
    }

    @Test fun contextChangeDuringCapabilityPreflightCannotSendWrite() = runTest {
        val gateway = Gateway()
        val revision = MutableStateFlow(0L)
        val manager = manager(gateway, revision = revision)
        manager.open(session); runCurrent(); newDraft(manager)
        val held = CompletableDeferred<Unit>()
        gateway.capabilityGate = held
        manager.publish(); runCurrent()
        revision.value = 1; runCurrent(); held.complete(Unit); runCurrent()
        assertTrue(gateway.publications.isEmpty())
        assertTrue(manager.state.value.contextChanged)
        assertFalse(manager.state.value.working)
    }

    @Test fun contextAbaDuringUpdateReadPreflightCannotSendWrite() = runTest {
        val gateway = Gateway()
        var location = 0L
        val manager = manager(gateway, location = { location })
        manager.open(session); runCurrent()
        manager.read(gateway.stored.getValue("art_a").info); runCurrent(); manager.edit(false)
        manager.putFile("index.html", "Local change")
        val held = CompletableDeferred<Unit>()
        gateway.readGate = held
        manager.publish(); runCurrent()
        location = 2
        held.complete(Unit); runCurrent()
        assertTrue(gateway.publications.isEmpty())
        assertTrue(manager.state.value.contextChanged)
    }

    @Test fun lateAckAfterMoveKeepsNewerKeystrokesAndIsNotAcknowledgementForNewScope() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent(); newDraft(manager)
        val held = CompletableDeferred<Unit>()
        gateway.publishGate = held
        manager.publish(); runCurrent()
        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        manager.putFile("index.html", "Typed after move")
        held.complete(Unit); runCurrent()
        assertEquals("Typed after move", manager.state.value.files["index.html"])
        assertEquals("<h1>Draft</h1>", manager.state.value.draft?.base?.files?.get("index.html"))
        assertNotNull(manager.state.value.draft?.acknowledgement)
        assertNull(manager.state.value.acknowledged)
        assertTrue(manager.state.value.contextChanged)
        assertTrue(manager.state.value.draft!!.unpublished)
        assertEquals(1, gateway.publications.size)
    }

    @Test fun lateReadAfterMoveAndAnotherDraftCannotReplaceActiveEditor() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent(); newDraft(manager)
        val key = manager.state.value.draft!!.key
        val held = CompletableDeferred<Unit>()
        gateway.readGate = held
        manager.read(gateway.stored.getValue("art_a").info); runCurrent()
        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        manager.resumeDraft(key)
        held.complete(Unit); runCurrent()
        assertEquals(key, manager.state.value.draft?.key)
        assertEquals("<h1>Draft</h1>", manager.state.value.files["index.html"])
        assertNull(manager.state.value.content)
    }

    @Test fun dismissDuringPublishDoesNotCancelOrResendAndDisconnectStillRetainsExactAck() = runTest {
        val gateway = Gateway()
        var connected = true
        val manager = manager(gateway, connected = { connected })
        manager.open(session); runCurrent(); newDraft(manager)
        val held = CompletableDeferred<Unit>()
        gateway.publishGate = held
        manager.publish(); runCurrent()
        manager.close(); manager.open(session); runCurrent()
        assertTrue(manager.state.value.working)
        connected = false
        held.complete(Unit); runCurrent()
        assertEquals(1, gateway.publications.size)
        assertNotNull(manager.state.value.acknowledged)
        assertFalse(manager.state.value.working)
        assertFalse(manager.state.value.contextChanged)
    }

    @Test fun deletedAckSurvivesListFailureAndLocalDraftStillRequiresNewCopy() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent()
        val original = gateway.stored.getValue("art_a").info
        manager.read(original); runCurrent(); manager.edit(false)
        manager.putFile("index.html", "Keep local after delete")
        val key = manager.state.value.draft!!.key
        manager.back(); runCurrent(); manager.read(original); runCurrent()
        gateway.listFailure = true
        manager.remove(original); runCurrent()
        assertTrue(manager.state.value.deleted)
        assertFalse(manager.state.value.error)
        assertTrue(manager.state.value.refreshError)
        assertEquals(1, gateway.removals.size)
        manager.resumeDraft(key)
        assertTrue(manager.state.value.conflict)
        assertEquals("Keep local after delete", manager.state.value.files["index.html"])
        manager.publish(); runCurrent()
        assertTrue(gateway.publications.isEmpty())
    }

    @Test fun oldDeleteSelectionAndCapabilityCompletionCannotCrossLocationEpoch() = runTest {
        val gateway = Gateway()
        val sessions = MutableStateFlow(listOf(session))
        val manager = manager(gateway, sessions)
        manager.open(session); runCurrent()
        val original = gateway.stored.getValue("art_a").info
        val held = CompletableDeferred<Unit>()
        gateway.capabilityGate = held
        manager.remove(original); runCurrent()
        sessions.value = listOf(session.copy(directory = "/b")); runCurrent()
        held.complete(Unit); runCurrent()
        manager.remove(original); runCurrent()
        assertTrue(gateway.removals.isEmpty())
    }

    @Test fun removingEntryNeedsExplicitReplacementAndInvalidChoicesNeverMutate() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent(); newDraft(manager)
        manager.setProvider("invented")
        assertEquals("local", manager.state.value.provider)
        manager.setEntry("missing.html")
        assertEquals("index.html", manager.state.value.entry)
        manager.putFile("../escape", "Invalid")
        assertFalse("../escape" in manager.state.value.files)
        manager.putFile("new.html", "New entry"); manager.removeFile("index.html")
        assertEquals("", manager.state.value.entry)
        manager.publish(); runCurrent()
        assertTrue(gateway.publications.isEmpty())
        manager.setEntry("new.html"); manager.publish(); runCurrent()
        assertEquals("new.html", gateway.publications.single().third.entry)
        manager.setProvider("custom")
        assertEquals("local", manager.state.value.provider) // Updates cannot switch provider.
    }

    @Test fun unavailableAndOfflineKeepDraftEditableWithoutPublication() = runTest {
        val gateway = Gateway().also { it.available = false }
        var connected = true
        val manager = manager(gateway, connected = { connected })
        manager.open(session); runCurrent(); newDraft(manager)
        assertEquals(FeatureAvailability.DISABLED, manager.state.value.availability)
        assertNull(manager.state.value.provider)
        manager.publish(); runCurrent()
        connected = false
        manager.putFile("index.html", "Offline text"); manager.saveLocalDraft()
        assertTrue(gateway.publications.isEmpty())
        gateway.available = true; connected = true
        manager.refresh(true); runCurrent()
        assertEquals(FeatureAvailability.AVAILABLE, manager.state.value.availability)
        assertNull(manager.state.value.provider)
        assertTrue(manager.state.value.providers.any { it.id == "local" })
        assertEquals("Offline text", manager.state.value.files["index.html"])
        assertTrue(gateway.publications.isEmpty())
        manager.publish(); runCurrent()
        assertTrue(gateway.publications.isEmpty())
        assertNull(manager.state.value.provider)
        assertEquals("Offline text", manager.state.value.files["index.html"])
        manager.setProvider("local"); runCurrent()
        assertEquals("local", manager.state.value.provider)
        assertTrue(gateway.publications.isEmpty())
        manager.publish(); runCurrent()
        assertEquals(1, gateway.publications.size)
        assertEquals("local", gateway.publications.single().third.provider)
        assertEquals("Offline text", gateway.publications.single().third.files["index.html"])
        assertNotNull(manager.state.value.acknowledged)
    }

    @Test fun blankOperationDirectoryFailsClosedBeforeAnyReadOrWrite() = runTest {
        val gateway = Gateway()
        val blank = session.copy(directory = "")
        val manager = manager(gateway, MutableStateFlow(listOf(blank)))
        manager.open(blank); manager.refresh(true); manager.edit(true); manager.publish(); runCurrent()
        assertNull(manager.state.value.target)
        assertNull(manager.state.value.draft)
        assertTrue(gateway.reads.isEmpty())
        assertTrue(gateway.publications.isEmpty())
    }

    @Test fun confirmedDiscardInvalidatesPendingReadAndOnlyRemovesThatDraft() = runTest {
        val gateway = Gateway()
        val manager = manager(gateway)
        manager.open(session); runCurrent(); newDraft(manager)
        val keep = manager.state.value.draft!!
        manager.back(); runCurrent()
        manager.read(gateway.stored.getValue("art_a").info); runCurrent(); manager.edit(false)
        manager.putFile("index.html", "Will discard explicitly")
        val held = CompletableDeferred<Unit>()
        gateway.readGate = held
        manager.refresh(true); runCurrent()
        manager.discardDraft()
        held.complete(Unit); runCurrent()
        assertNull(manager.state.value.draft)
        assertNull(manager.state.value.content)
        assertFalse(manager.state.value.loading)
        assertEquals(listOf(keep), manager.state.value.drafts)
    }
}
