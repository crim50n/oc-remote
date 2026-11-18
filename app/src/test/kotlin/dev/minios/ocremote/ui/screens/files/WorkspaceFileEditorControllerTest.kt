package dev.minios.ocremote.ui.screens.files

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFileEditorControllerTest {
    private class Fixture(scope: TestScope) {
        var context: WorkspaceFileEditContext? = WorkspaceFileEditContext(
            WorkspaceFileEditLocation("server-a", 1, "/project", "workspace-a", "endpoint-a"), 1,
        )
        var preview = preview("a.txt", "original A", 1)
        var write: suspend (WorkspaceFileEditTarget, String) -> Unit = { _, _ -> }
        val writes = mutableListOf<Pair<WorkspaceFileEditTarget, String>>()
        val failures = mutableListOf<Exception>()
        var publications = 0
        val controller = WorkspaceFileEditorController(
            scope = scope,
            currentContext = { context },
            currentPreview = { preview },
            writable = { true },
            write = { target, text -> writes += target to text; write(target, text) },
            publishSavedPreview = { publications++; preview = preview.copy(text = it.text) },
            logFailure = { failures += it },
        )

        fun preview(name: String, text: String, version: Int) = WorkspaceFileEditPreview(
            WorkspaceFileEditTarget(context!!.location, "/project/$name"), version, name, text,
        )

        fun openAndEdit(text: String): WorkspaceFileDraft {
            controller.open()
            controller.edit(controller.state.value.draft!!.id, text)
            return controller.state.value.draft!!
        }

        fun navigate(name: String, text: String, version: Int) {
            controller.close()
            preview = preview(name, text, version)
        }
    }

    @Test
    fun failedWriteKeepsEditorAndDirtyDraftThenExplicitRetrySucceeds() = runTest {
        val f = Fixture(this)
        val original = f.openAndEdit("edited A")
        f.write = { _, _ -> throw IOException("write rejected") }

        f.controller.save()
        assertEquals(WorkspaceFileSaveStatus.PENDING, f.controller.state.value.draft!!.saveStatus)
        assertNotNull(f.controller.state.value.editor)
        f.controller.save() // Before the launched coroutine has even started.
        runCurrent()

        assertEquals(1, f.writes.size)
        assertEquals(1, f.failures.size)
        assertEquals(0, f.publications)
        assertEquals("original A", f.preview.text)
        assertEquals(original.id, f.controller.state.value.draft!!.id)
        assertEquals("edited A", f.controller.state.value.draft!!.text)
        assertEquals(WorkspaceFileSaveStatus.ERROR, f.controller.state.value.draft!!.saveStatus)
        assertNull(f.controller.state.value.pending)
        f.controller.closeSavedEditor()
        assertNotNull(f.controller.state.value.editor)

        // Reopening after a real failed write must not initialize from the old preview.
        f.controller.close()
        f.controller.open()
        assertEquals("edited A", f.controller.state.value.draft!!.text)
        assertEquals(WorkspaceFileSaveStatus.ERROR, f.controller.state.value.draft!!.saveStatus)
        f.write = { _, _ -> }
        f.controller.save()
        runCurrent()

        assertEquals(listOf("edited A", "edited A"), f.writes.map { it.second })
        assertEquals(WorkspaceFileSaveStatus.SUCCESS, f.controller.state.value.draft!!.saveStatus)
        assertEquals("edited A", f.preview.text)
        f.controller.closeSavedEditor()
        assertNull(f.controller.state.value.editor)
    }

    @Test
    fun dirtyCloseReopenAndOtherFileEditsRetainSeparateDrafts() = runTest {
        val f = Fixture(this)
        val a = f.openAndEdit("dirty A")
        f.controller.close()
        f.controller.open()
        assertEquals(a, f.controller.state.value.draft)

        f.navigate("b.txt", "original B", 2)
        val b = f.openAndEdit("dirty B")
        assertNotEquals(a.id, b.id)
        f.navigate("a.txt", "refreshed A", 3)
        f.controller.open()
        assertEquals(a, f.controller.state.value.draft)
        assertEquals(b, f.controller.state.value.drafts[b.target])
        assertEquals(0, f.writes.size)
    }

    @Test
    fun heldSaveThenNavigateFromAToBDoesNotReplacePreviewCloseEditorOrClearBDraft() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.write = { _, _ -> release.await() }
        val a = f.openAndEdit("submitted A")
        f.controller.save()
        runCurrent()
        // The editor is read-only during its save, including stale onValueChange callbacks.
        f.controller.edit(a.id, "must not replace submitted text")
        assertEquals("submitted A", f.controller.state.value.draft!!.text)

        f.navigate("b.txt", "original B", 2)
        val b = f.openAndEdit("dirty B")
        val bEditor = f.controller.state.value.editor
        f.controller.save() // The global guard also protects writes from another editor.
        release.complete(Unit)
        runCurrent()
        f.controller.closeSavedEditor()

        assertEquals(1, f.writes.size)
        assertEquals(a.target, f.writes.single().first)
        assertEquals("original B", f.preview.text)
        assertEquals(0, f.publications)
        assertEquals(bEditor, f.controller.state.value.editor)
        assertEquals(b, f.controller.state.value.draft)
        assertEquals(WorkspaceFileSaveStatus.SUCCESS, f.controller.state.value.drafts[a.target]!!.saveStatus)
    }

    @Test
    fun heldSaveCannotCloseReopenedEditorEvenForSameDraftAndPreview() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.write = { _, _ -> release.await() }
        val a = f.openAndEdit("submitted A")
        f.controller.save()
        runCurrent()
        val submittedEditor = f.controller.state.value.editor
        f.controller.close()
        f.controller.open()
        assertEquals(a.id, f.controller.state.value.draft!!.id)
        assertNotEquals(submittedEditor, f.controller.state.value.editor)
        release.complete(Unit)
        runCurrent()
        f.controller.closeSavedEditor()
        assertNotNull(f.controller.state.value.editor)

        // An edit entered after completion but before a UI success effect must also survive.
        f.controller.edit(a.id, "newer unsaved edit")
        f.controller.closeSavedEditor()
        assertEquals("newer unsaved edit", f.controller.state.value.draft!!.text)
        assertEquals(a.revision + 1, f.controller.state.value.draft!!.revision)
    }

    @Test
    fun navigationAToBToADoesNotPublishIntoNewPreviewGeneration() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.write = { _, _ -> release.await() }
        f.openAndEdit("submitted A")
        f.controller.save()
        runCurrent()
        f.navigate("b.txt", "original B", 2)
        f.navigate("a.txt", "newly loaded A", 3)
        f.controller.open()
        release.complete(Unit)
        runCurrent()
        f.controller.closeSavedEditor()
        assertEquals("newly loaded A", f.preview.text)
        assertEquals(0, f.publications)
        assertNotNull(f.controller.state.value.editor)
    }

    @Test
    fun successEffectCannotCloseExactEditorAfterANewerRevisionWasEntered() = runTest {
        val f = Fixture(this)
        val a = f.openAndEdit("submitted A")
        f.controller.save()
        runCurrent()
        assertEquals(WorkspaceFileSaveStatus.SUCCESS, f.controller.state.value.draft!!.saveStatus)
        val submittedEditor = f.controller.state.value.editor
        f.controller.edit(a.id, "newer unsaved edit")
        f.controller.closeSavedEditor()
        assertEquals(submittedEditor, f.controller.state.value.editor)
        assertEquals("newer unsaved edit", f.controller.state.value.draft!!.text)
        f.controller.close()
        f.controller.open()
        assertEquals("newer unsaved edit", f.controller.state.value.draft!!.text)
    }

    @Test
    fun configurationABABeforeLaunchDoesNotWriteAndKeepsDirtyDraft() = runTest {
        val f = Fixture(this)
        val a = f.openAndEdit("dirty A")
        f.controller.save()
        // Same server/config values returned, but the repository's monotonic revision advanced.
        f.context = f.context!!.copy(location = f.context!!.location.copy(configurationRevision = 3))
        runCurrent()
        assertEquals(0, f.writes.size)
        assertEquals(WorkspaceFileSaveStatus.ERROR, f.controller.state.value.draft!!.saveStatus)
        assertEquals(a.text, f.controller.state.value.draft!!.text)
        assertNull(f.controller.state.value.pending)
        f.controller.save()
        runCurrent()
        assertEquals(0, f.writes.size) // An obsolete draft cannot be retried against a new config.
    }

    @Test
    fun configurationABAWhileSaveIsHeldRejectsLateSuccessAndPreservesOtherDraft() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.write = { _, _ -> release.await() }
        val a = f.openAndEdit("submitted A")
        f.controller.save()
        runCurrent()
        f.context = f.context!!.copy(location = f.context!!.location.copy(configurationRevision = 3))
        f.navigate("b.txt", "new config B", 2)
        val b = f.openAndEdit("new config dirty B")
        release.complete(Unit)
        runCurrent()
        f.controller.closeSavedEditor()
        assertEquals("new config B", f.preview.text)
        assertEquals(0, f.publications)
        assertEquals(b, f.controller.state.value.draft)
        assertEquals(a.text, f.controller.state.value.drafts[a.target]!!.text)
        assertEquals(WorkspaceFileSaveStatus.ERROR, f.controller.state.value.drafts[a.target]!!.saveStatus)
        assertNull(f.controller.state.value.pending)
    }

    @Test
    fun serverLocationAndConnectionEpochChangesCannotAcknowledgeOldSave() = runTest {
        val initial = Fixture(this).context!!
        val changed = listOf(
            initial.copy(location = initial.location.copy(serverId = "server-b")),
            initial.copy(location = initial.location.copy(directory = "/other-project")),
            initial.copy(location = initial.location.copy(workspaceId = "workspace-b")),
            initial.copy(connectionRevision = initial.connectionRevision + 2),
            null,
        )
        for (context in changed) {
            val f = Fixture(this)
            val release = CompletableDeferred<Unit>()
            f.write = { _, _ -> release.await() }
            f.openAndEdit("dirty A")
            f.controller.save()
            runCurrent()
            f.context = context
            release.complete(Unit)
            runCurrent()
            f.controller.closeSavedEditor()
            assertEquals(WorkspaceFileSaveStatus.ERROR, f.controller.state.value.draft!!.saveStatus)
            assertEquals("dirty A", f.controller.state.value.draft!!.text)
            assertEquals(0, f.publications)
            assertNotNull(f.controller.state.value.editor)
        }
    }

    @Test
    fun dirtyCloseConfigurationABAReloadReopenOffersExplicitCopyBeforeNewSave() = runTest {
        val f = Fixture(this)
        val aContext = f.context!!
        val a = f.openAndEdit("retained dirty A")
        f.controller.close()
        f.context = aContext.copy(location = aContext.location.copy(configurationRevision = 2, endpointIdentity = "endpoint-b"))
        f.navigate("a.txt", "other endpoint content", 2)
        f.controller.open()
        assertEquals(emptyList<WorkspaceFileDraft>(), f.controller.state.value.recoverableDrafts)

        f.controller.close()
        f.context = aContext.copy(location = aContext.location.copy(configurationRevision = 3), connectionRevision = 3)
        f.navigate("a.txt", "reloaded A", 3)
        f.controller.open()
        assertEquals("reloaded A", f.controller.state.value.draft!!.text)
        assertEquals(listOf(a), f.controller.state.value.recoverableDrafts)
        assertEquals(0, f.writes.size)

        f.controller.recoverDraft(a.id, f.controller.state.value.editor!!.id)
        val recovered = f.controller.state.value.draft!!
        assertEquals("retained dirty A", recovered.text)
        assertEquals(3L, recovered.target.location.configurationRevision)
        assertNotEquals(a.id, recovered.id)
        assertEquals(a.id, recovered.recoveredFromDraftId)
        assertNull(recovered.savedSubmission)
        assertEquals(a, f.controller.state.value.drafts[a.target])
        runCurrent()
        assertEquals(0, f.writes.size) // Recovery is local and never retries a retired submission.
        f.controller.close()
        f.controller.open()
        assertEquals(recovered, f.controller.state.value.draft)
        f.controller.save()
        runCurrent()
        assertEquals(listOf(recovered.target to "retained dirty A"), f.writes)
        f.controller.closeSavedEditor()
        assertNull(f.controller.state.value.editor)
    }

    @Test
    fun recoveryIsIsolatedByEndpointServerDirectoryWorkspaceAndPath() = runTest {
        val original = Fixture(this).context!!
        val locations = listOf(
            original.location.copy(endpointIdentity = "endpoint-b"),
            original.location.copy(serverId = "server-b"),
            original.location.copy(directory = "/other"),
            original.location.copy(workspaceId = "other"),
            original.location.copy(endpointIdentity = ""),
        )
        for (location in locations) {
            val f = Fixture(this)
            val draft = f.openAndEdit("private dirty text")
            f.controller.close()
            f.context = original.copy(location = location.copy(configurationRevision = 3))
            f.navigate("a.txt", "current content", 2)
            f.controller.open()
            assertEquals(emptyList<WorkspaceFileDraft>(), f.controller.state.value.recoverableDrafts)
            f.controller.recoverDraft(draft.id, f.controller.state.value.editor!!.id)
            assertEquals("current content", f.controller.state.value.draft!!.text)
            assertEquals(0, f.writes.size)
        }
        val f = Fixture(this)
        f.openAndEdit("dirty A")
        f.context = original.copy(location = original.location.copy(configurationRevision = 3))
        f.navigate("b.txt", "different file", 2)
        f.controller.open()
        assertEquals(emptyList<WorkspaceFileDraft>(), f.controller.state.value.recoverableDrafts)
    }

    @Test
    fun recoveryRejectsStaleActionAndNeverReplacesCurrentEdits() = runTest {
        val f = Fixture(this)
        val a = f.openAndEdit("old dirty A")
        f.context = f.context!!.copy(location = f.context!!.location.copy(configurationRevision = 3))
        f.navigate("a.txt", "reloaded A", 2)
        f.controller.open()
        val staleEditorId = f.controller.state.value.editor!!.id
        f.controller.close()
        f.controller.open()
        f.controller.recoverDraft(a.id, staleEditorId)
        assertEquals("reloaded A", f.controller.state.value.draft!!.text)
        val current = f.controller.state.value.draft!!
        f.controller.edit(current.id, "new current edit")
        f.controller.recoverDraft(a.id, f.controller.state.value.editor!!.id)
        assertEquals("new current edit", f.controller.state.value.draft!!.text)
        f.context = f.context!!.copy(location = f.context!!.location.copy(configurationRevision = 5))
        f.controller.recoverDraft(a.id, f.controller.state.value.editor!!.id)
        assertEquals("new current edit", f.controller.state.value.draft!!.text)
        assertEquals(0, f.writes.size)
    }
}
