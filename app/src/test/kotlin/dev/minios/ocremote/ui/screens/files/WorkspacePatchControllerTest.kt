package dev.minios.ocremote.ui.screens.files

import dev.minios.ocremote.data.api.MAX_WORKSPACE_PATCH_BYTES
import dev.minios.ocremote.data.api.VcsApplyException
import dev.minios.ocremote.domain.model.FeatureAvailability
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WorkspacePatchControllerTest {
    private suspend fun WorkspacePatchController.settled() = withTimeout(5_000) { state.first { !it.busy } }

    @Test fun applyEligibilityUsesTheEntireDraftNotTheVisiblePage(): Unit = runBlocking {
        val blankPage = " ".repeat(PATCH_PAGE_CHARS)
        var writes = 0
        val controller = WorkspacePatchController(this, { true }, { 1 }, { "" }, {
            writes++
            assertEquals("${blankPage}patch", it)
            true
        }, {}, canOpen = { true })
        controller.open()
        controller.editPage(blankPage)
        assertFalse(controller.state.value.draftHasContent)
        controller.applyDraft()
        assertEquals(0, writes)
        controller.importPatch(controller.prepareImport()!!) {
            ByteArrayInputStream("${blankPage}patch".toByteArray())
        }
        val imported = controller.settled()
        assertEquals(blankPage, imported.draftPage)
        assertTrue(imported.draftHasContent)
        controller.applyDraft()
        assertTrue(controller.settled().applied)
        assertEquals(1, writes)
    }

    @Test fun readsImportEditAndReopenNeverApplyAndFailuresPreserveDraft(): Unit = runBlocking {
        var writes = 0
        var refreshes = 0
        var failure: String? = "non-git"
        var acknowledged = false
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { 1 }, { "raw diff" }, {
                writes++
                assertEquals("edited patch\n", it)
                failure?.let { throw VcsApplyException(it) }
                acknowledged
            }, { refreshes++ }, canOpen = { true })
            controller.open()
            controller.loadRaw()
            controller.settled()
            assertEquals("raw diff", controller.copyRaw())
            controller.importPatch(controller.prepareImport()!!) { ByteArrayInputStream("imported".toByteArray()) }
            controller.settled()
            controller.editPage("edited patch\n")
            controller.close(); controller.open()
            assertEquals(0, writes)
            assertEquals("edited patch\n", controller.state.value.draftPage)
            for ((reason, error) in listOf("non-git" to WorkspacePatchError.NON_GIT, "not-clean" to WorkspacePatchError.NOT_CLEAN)) {
                failure = reason
                controller.applyDraft()
                assertEquals(error, controller.settled().error)
                assertEquals("edited patch\n", controller.state.value.draftPage)
                assertEquals(0, refreshes)
            }
            failure = null
            controller.applyDraft()
            assertEquals(WorkspacePatchError.NOT_APPLIED, controller.settled().error)
            acknowledged = true
            controller.applyDraft()
            assertTrue(controller.settled().applied)
            assertNull(controller.state.value.preview)
            assertEquals(1, refreshes)
            controller.applyDraft() // An acknowledged write is not silently repeated.
            assertEquals(4, writes)
            controller.loadRaw(); controller.settled()
            assertTrue(controller.state.value.applied)
            controller.applyDraft()
            assertEquals(4, writes)
        } finally { scope.cancel() }
    }

    @Test fun sourceOpenedAfterAtoBtoAIsClosedWithoutReadingAndCanBeSelectedAgain(): Unit = runBlocking {
        var revision = 1L
        var reads = 0
        var closed = false
        var writes = 0
        val opened = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { revision }, { "" }, { writes++; true }, {}, canOpen = { true })
            controller.open()
            controller.editPage("retained draft")
            val ticket = controller.prepareImport()!!
            controller.importPatch(ticket) {
                opened.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                object : ByteArrayInputStream("deferred patch".toByteArray()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int { reads++; return super.read(b, off, len) }
                    override fun close() { closed = true; super.close() }
                }
            }
            withTimeout(5_000) { opened.await() }
            revision += 2
            release.countDown()
            assertEquals(WorkspacePatchError.CONNECTION_CHANGED, controller.settled().error)
            assertTrue(closed)
            assertEquals(0, reads)
            assertEquals(0, writes)
            assertEquals("retained draft", controller.state.value.draftPage)
            controller.importPatch(controller.prepareImport()!!) { ByteArrayInputStream("retry patch".toByteArray()) }
            assertEquals("retry patch", controller.settled().draftPage)
            assertEquals(0, writes)
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun revisionChangeWhileReadingCannotReplaceDraftOrSubmitAnything(): Unit = runBlocking {
        var revision = 1L
        val reading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { revision }, { "" }, { fail("No apply"); false }, {}, canOpen = { true })
            controller.open(); controller.editPage("original")
            controller.importPatch(controller.prepareImport()!!) {
                object : ByteArrayInputStream("obsolete".toByteArray()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        reading.complete(Unit)
                        check(release.await(5, TimeUnit.SECONDS))
                        return super.read(b, off, len)
                    }
                }
            }
            withTimeout(5_000) { reading.await() }
            revision += 2
            release.countDown()
            assertEquals(WorkspacePatchError.CONNECTION_CHANGED, controller.settled().error)
            assertEquals("original", controller.state.value.draftPage)
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun pickerRevisionAndClosedDialogRejectDeferredCallbacksBeforeOpeningSource(): Unit = runBlocking {
        var revision = 1L
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { revision }, { "" }, { true }, {}, canOpen = { true })
            controller.open()
            val ticket = controller.prepareImport()!!
            revision++
            controller.importPatch(ticket) { error("Must not open obsolete source") }
            assertEquals(WorkspacePatchError.CONNECTION_CHANGED, controller.state.value.error)
            val closedTicket = controller.prepareImport()!!
            controller.close(); controller.open()
            controller.importPatch(closedTicket) { error("Must not open a dismissed picker") }
            assertEquals(0, controller.state.value.draftLength)
        } finally { scope.cancel() }
    }

    @Test fun cancelOldLoadCannotPublishOrStopNewLoad(): Unit = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val oldRelease = CompletableDeferred<Unit>()
        val newStarted = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        var loads = 0
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { 1 }, {
                if (++loads == 1) {
                    oldStarted.complete(Unit)
                    withContext(NonCancellable) { oldRelease.await() }
                    "obsolete"
                } else { newStarted.complete(Unit); newRelease.await(); "current" }
            }, { true }, {}, canOpen = { true })
            controller.open(); controller.loadRaw()
            oldStarted.await()
            controller.cancel(); controller.loadRaw()
            newStarted.await()
            oldRelease.complete(Unit)
            yield()
            assertTrue(controller.state.value.busy)
            assertNull(controller.state.value.preview)
            newRelease.complete(Unit)
            assertEquals("current", controller.settled().preview)
        } finally { oldRelease.complete(Unit); newRelease.complete(Unit); scope.cancel() }
    }

    @Test fun cancelMutationDiscardsLateAcknowledgementAndNeverRetriesOnReconnect(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        var refreshes = 0
        var connected = true
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { connected }, { 1 }, { "" }, {
                writes++; started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                true
            }, { refreshes++ }, canOpen = { true })
            controller.open(); controller.editPage("patch"); controller.applyDraft()
            started.await()
            connected = false; controller.connectionChanged()
            release.complete(Unit)
            yield()
            connected = true; controller.connectionChanged()
            controller.close(); controller.open()
            assertEquals(1, writes)
            assertEquals(0, refreshes)
            assertFalse(controller.state.value.applied)
            assertFalse(controller.state.value.busy)
            assertEquals("patch", controller.state.value.draftPage)
        } finally { release.complete(Unit); scope.cancel() }
    }

    @Test fun largeTextHasBoundedPreviewPagedEditingAndExactExportSnapshot(): Unit = runBlocking {
        var raw = "x".repeat(PATCH_COPY_BYTES + 1) + "\n😀\n"
        val original = raw
        var applied = ""
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { 1 }, { raw }, { applied = it; true }, {}, canOpen = { true })
            controller.open(); controller.loadRaw(); controller.settled()
            assertEquals(PATCH_PAGE_CHARS, controller.state.value.preview!!.length)
            assertTrue(controller.state.value.previewTruncated)
            assertNull(controller.copyRaw())
            assertEquals(WorkspacePatchError.COPY_SIZE, controller.state.value.error)
            val ticket = controller.prepareExport()!!
            raw = "new raw"; controller.loadRaw(); controller.settled()
            val output = ByteArrayOutputStream()
            controller.exportPatch(ticket) { output }
            assertTrue(controller.settled().exported)
            assertEquals(original, output.toString("UTF-8"))
            val draft = "a".repeat(PATCH_PAGE_CHARS - 1) + "😀" + "b".repeat(PATCH_PAGE_CHARS) + "\n"
            controller.importPatch(controller.prepareImport()!!) { ByteArrayInputStream(draft.toByteArray()) }
            controller.settled()
            assertTrue(controller.state.value.draftPage.length <= PATCH_PAGE_CHARS)
            controller.nextPage()
            assertTrue(controller.state.value.draftPage.startsWith("😀"))
            val page = controller.state.value.draftPage
            controller.editPage(page.replaceFirst("b", "B"))
            controller.previousPage()
            controller.applyDraft(); controller.settled()
            assertEquals(draft.replaceFirst("b", "B"), applied)
        } finally { scope.cancel() }
    }

    @Test fun failedImportAndOversizedPasteKeepExistingDraft(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { 1 }, { "" }, { true }, {}, canOpen = { true })
            controller.open(); controller.editPage("keep")
            controller.editPage("x".repeat(PATCH_PAGE_CHARS + 1))
            assertEquals(WorkspacePatchError.PAGE_SIZE, controller.state.value.error)
            assertEquals("keep", controller.state.value.draftPage)
            controller.importPatch(controller.prepareImport()!!) { ByteArrayInputStream(ByteArray(MAX_WORKSPACE_PATCH_BYTES + 1)) }
            assertEquals(WorkspacePatchError.SIZE, controller.settled().error)
            assertEquals("keep", controller.state.value.draftPage)
        } finally { scope.cancel() }
    }

    @Test fun unsupportedAndOfflineDoNotMasqueradeAsEmptySuccess(): Unit = runBlocking {
        var connected = false
        var loads = 0
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { connected }, { 1 }, { loads++; throw UnsupportedOperationException() }, { true }, {}, canOpen = { true })
            controller.open(); controller.loadRaw()
            assertEquals(0, loads)
            assertNull(controller.prepareImport())
            connected = true
            controller.loadRaw()
            assertEquals(FeatureAvailability.UNSUPPORTED, controller.settled().availability)
            assertNull(controller.state.value.preview)
            controller.loadRaw()
            assertEquals(1, loads)
        } finally { scope.cancel() }
    }

    @Test fun failedExportClearsPartialDocumentAndKeepsRawForExplicitRetry(): Unit = runBlocking {
        var opens = 0
        val bytes = ByteArrayOutputStream()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { 1 }, { "raw patch" }, { true }, {}, canOpen = { true })
            controller.open(); controller.loadRaw(); controller.settled()
            controller.exportPatch(controller.prepareExport()!!) {
                opens++
                bytes.reset() // SAF "wt" mode.
                if (opens > 1) bytes else object : java.io.OutputStream() {
                    override fun write(b: Int) { bytes.write(b); throw java.io.IOException("SECRET_PATCH_MUST_NOT_BE_LOGGED") }
                }
            }
            assertEquals(WorkspacePatchError.FAILED, controller.settled().error)
            assertEquals(2, opens)
            assertEquals(0, bytes.size())
            assertEquals("raw patch", controller.copyRaw())
            controller.exportPatch(controller.prepareExport()!!) { bytes }
            assertTrue(controller.settled().exported)
            assertEquals("raw patch", bytes.toString("UTF-8"))
        } finally { scope.cancel() }
    }

    @Test fun mutationIsSingleFlightAndCannotReplaceAnInFlightLoad(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        var loads = 0
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { 1 }, {
                loads++; started.complete(Unit); release.await(); "raw"
            }, { writes++; true }, {}, canOpen = { true })
            controller.open(); controller.editPage("draft"); controller.loadRaw()
            started.await()
            controller.applyDraft(); controller.loadRaw(); controller.editPage("new draft")
            assertEquals(0, writes)
            assertEquals(1, loads)
            assertEquals("draft", controller.state.value.draftPage)
            assertNull(controller.prepareImport())
            release.complete(Unit); controller.settled()
            controller.applyDraft(); controller.settled()
            assertEquals(1, writes)
        } finally { release.complete(Unit); scope.cancel() }
    }

    @Test fun revisionChangedBeforeQueuedOperationStartsPreventsNetworkDispatch(): Unit = runBlocking {
        var revision = 1L
        var loads = 0
        var writes = 0
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller = WorkspacePatchController(scope, { true }, { revision }, { loads++; "raw" }, { writes++; true }, {}, canOpen = { true })
            controller.open(); controller.editPage("draft"); controller.loadRaw()
            revision += 2
            assertEquals(WorkspacePatchError.CONNECTION_CHANGED, controller.settled().error)
            assertEquals(0, loads)
            controller.applyDraft()
            revision += 2
            assertEquals(WorkspacePatchError.CONNECTION_CHANGED, controller.settled().error)
            assertEquals(0, writes)
            controller.applyDraft(); controller.settled()
            assertEquals(1, writes)
        } finally { scope.cancel() }
    }
}
