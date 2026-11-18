package dev.minios.ocremote.files

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.FileContent
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.ui.components.GlobalFileTransfers
import dev.minios.ocremote.ui.navigation.DesktopSessionTabs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Production manager/provider/root with disposable files and loopback-only HTTP. No live server. */
@RunWith(AndroidJUnit4::class)
class WorkspaceFileWorkflowTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun explicitOpenCompletesOnAnotherScreenOnceButPlainDownloadNeverLaunches() = runBlocking {
        val f = Fixture(hold = true)
        try {
            val workspace = mutableStateOf(true)
            val launched = CopyOnWriteArrayList<Intent>()
            compose.setContent {
                val host = LocalContext.current
                val capturingContext = remember(host) {
                    object : ContextWrapper(host) {
                        override fun startActivity(intent: Intent) { launched += intent }
                    }
                }
                CompositionLocalProvider(LocalContext provides capturingContext) {
                    MaterialTheme {
                        GlobalFileTransfers(f.manager, false, {}) { Text(if (workspace.value) "Workspace" else "Session") }
                    }
                }
            }
            val id = f.download(action = FileOpenAction.OPEN, await = false)
            compose.runOnIdle { workspace.value = false }
            f.admission.complete(Unit)
            f.completed(id)
            compose.waitUntil(10_000) { launched.size == 1 }
            assertEquals(f.manager.localFile(id)!!.uri, launched.single().data.toString())
            assertEquals(0, launched.single().flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            compose.runOnIdle { workspace.value = true }
            compose.runOnIdle { workspace.value = false }
            compose.waitForIdle()
            assertEquals(1, launched.size)
            val ordinary = f.download()
            f.completed(ordinary)
            compose.waitForIdle()
            assertEquals(1, launched.size)
            assertTrue(f.manager.openRequests.value.isEmpty())
        } finally { f.close() }
    }

    @Test fun failedExternalEditKeepsCopyRejectsNewEndpointAndExplicitRetryUploadsOnlyOriginal() = runBlocking {
        val f = Fixture()
        try {
            val id = f.download()
            val original = f.manager.localFile(id)!!
            val edit = requireNotNull(f.manager.prepareExternalEdit(id))
            assertNotEquals(original.uri, edit.uri)
            f.manager.setAppForeground(false)
            context.contentResolver.openOutputStream(Uri.parse(edit.uri), "wt")!!.use { it.write("edited".toByteArray()) }
            f.manager.setAppForeground(true)
            f.uploadSettled(GlobalTransferStatus.FAILED)
            f.endpoint.assertUploads("edited".toByteArray())
            assertEquals("edited", f.read(edit.uri))
            assertEquals("before", f.read(original.uri))
            f.manager.setAppForeground(false); f.manager.setAppForeground(true)
            delay(200)
            f.endpoint.assertUploads("edited".toByteArray()) // No automatic failed-upload retry.
            val decoy = f.server.copy(url = "http://127.0.0.1:1")
            f.connections.updateConfigurations(listOf(decoy))
            f.connections.updateConnectedServerIds(setOf(decoy.id))
            assertFalse(f.manager.retryEditedCopy(edit.id))
            f.connections.updateConfigurations(listOf(f.server))
            f.connections.updateConnectedServerIds(setOf(f.server.id))
            f.endpoint.uploadStatus = 204
            assertTrue(f.manager.retryEditedCopy(edit.id))
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads("edited".toByteArray(), "edited".toByteArray())
            assertEquals("edited", f.read(edit.uri))
        } finally { f.close() }
    }

    @Test fun explicitExternalEditImmediatelyLaunchesSeparateExactWritableUriOnce() = runBlocking {
        val f = Fixture()
        try {
            val launched = CopyOnWriteArrayList<Intent>()
            compose.setContent {
                val host = LocalContext.current
                val capturingContext = remember(host) {
                    object : ContextWrapper(host) {
                        override fun startActivity(intent: Intent) { launched += intent }
                    }
                }
                CompositionLocalProvider(LocalContext provides capturingContext) {
                    MaterialTheme { GlobalFileTransfers(f.manager, false, {}) { Text("Session") } }
                }
            }
            val id = f.download(action = FileOpenAction.EDIT)
            val originalUri = f.manager.localFile(id)!!.uri
            compose.onNodeWithText(context.getString(R.string.downloads_edit_original_warning)).assertDoesNotExist()
            compose.waitUntil(10_000) { launched.size == 1 }
            val intent = launched.single()
            assertNotEquals(originalUri, intent.data.toString())
            assertEquals("workspace_edits", intent.data!!.pathSegments.first())
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            assertTrue(f.manager.openRequests.value.isEmpty())
            assertEquals("before", f.read(originalUri))
            f.endpoint.assertUploads()
        } finally { f.close() }
    }

    @Test fun explicitEditPreparationIsHiddenWhileOrdinaryDownloadOfSamePathRemainsVisible(): Unit = runBlocking {
        val f = Fixture(hold = true)
        try {
            val launched = CopyOnWriteArrayList<Intent>()
            compose.setContent {
                val host = LocalContext.current
                val capturing = remember(host) {
                    object : ContextWrapper(host) {
                        override fun startActivity(intent: Intent) { launched += intent }
                    }
                }
                CompositionLocalProvider(LocalContext provides capturing) {
                    MaterialTheme { GlobalFileTransfers(f.manager, true, {}) { Text("Session") } }
                }
            }
            val preparation = f.download(action = FileOpenAction.EDIT, await = false)
            withTimeout(10_000) { f.manager.isRestoring.first { !it } }
            assertTrue(f.manager.transfers.value.single { it.id == preparation }.let { it.editorOnly && it.active })
            compose.onNodeWithText("uploaded.bin").assertDoesNotExist()
            compose.onNodeWithTag("activeTransferBar").assertDoesNotExist()
            f.admission.complete(Unit)
            f.completed(preparation)
            withTimeout(10_000) { f.manager.downloads.first { files -> files.any { it.id == preparation && it.available } } }
            compose.waitUntil(10_000) { launched.size == 1 }
            assertTrue(f.manager.localFile(preparation)!!.editorOnly)
            assertTrue(f.manager.edits.value.isNotEmpty())
            compose.onNodeWithText("uploaded.bin").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_empty)).assertIsDisplayed()

            // Same server/path/name: only the explicit EDIT intent controls presentation.
            val ordinary = f.download()
            assertFalse(f.manager.localFile(ordinary)!!.editorOnly)
            compose.onAllNodesWithText("uploaded.bin").assertCountEquals(1)
            compose.onNodeWithText("uploaded.bin").assertIsDisplayed()
            assertTrue(f.catalogueEntries().single { it.id == preparation }.editorOnly)
            assertFalse(f.catalogueEntries().single { it.id == ordinary }.editorOnly)
            val editedUri = launched.single().data.toString()
            f.recreate()
            withTimeout(10_000) { f.manager.localFilesReady.first { it } }
            assertTrue(f.manager.localFile(preparation)!!.editorOnly)
            assertFalse(f.manager.localFile(ordinary)!!.editorOnly)
            assertEquals("before", f.read(editedUri))
        } finally { f.close() }
    }

    @Test fun closeWriteAfterResumeScanQueuesWholeFileWithoutAnotherActivityResume() = runBlocking {
        val f = Fixture()
        try {
            f.endpoint.uploadStatus = 204
            val edit = requireNotNull(f.manager.prepareExternalEdit(f.download()))
            f.manager.setAppForeground(false)
            val output = context.contentResolver.openOutputStream(Uri.parse(edit.uri), "wa")!!
            f.manager.setAppForeground(true)
            delay(200) // Initial resume sees unchanged content while the editor still owns its FD.
            f.endpoint.assertUploads()
            output.use { it.write("+late".toByteArray()) }
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads("before+late".toByteArray())
        } finally { f.close() }
    }

    @Test fun heldTruncatingDescriptorNeverUploadsEmptyOrPartialBytesAndReleaseUploadsFinalSave() = runBlocking {
        val f = Fixture()
        try {
            f.endpoint.uploadStatus = 204
            val edit = requireNotNull(f.manager.prepareExternalEdit(f.download()))
            f.manager.setAppForeground(false)
            val output = context.contentResolver.openOutputStream(Uri.parse(edit.uri), "wt")!!
            try {
                f.manager.setAppForeground(true)
                delay(200)
                assertTrue(f.manager.transfers.value.none { it.file.kind == TransferKind.UPLOAD })
                f.endpoint.assertUploads()
                output.write("partial".toByteArray()); output.flush()
                f.manager.setAppForeground(false); f.manager.setAppForeground(true)
                delay(200)
                assertTrue(f.manager.transfers.value.none { it.file.kind == TransferKind.UPLOAD })
                f.endpoint.assertUploads()
                output.write("+finished".toByteArray()); output.flush()
            } finally { output.close() }
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads("partial+finished".toByteArray())
        } finally { f.close() }
    }

    @Test fun deliberatelyCompletedEmptyExternalSaveIsUploadedOnlyAfterDescriptorRelease() = runBlocking {
        val f = Fixture()
        try {
            f.endpoint.uploadStatus = 204
            val edit = requireNotNull(f.manager.prepareExternalEdit(f.download()))
            f.manager.setAppForeground(false)
            val output = context.contentResolver.openOutputStream(Uri.parse(edit.uri), "wt")!!
            f.manager.setAppForeground(true)
            delay(200)
            f.endpoint.assertUploads()
            output.close()
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads(byteArrayOf())
        } finally { f.close() }
    }

    @Test fun closeWithErrorRetainsPartialCopyWithoutUploadAndLaterGoodSaveRestoresSynchronization() = runBlocking {
        val f = Fixture()
        try {
            f.endpoint.uploadStatus = 204
            val id = f.download()
            val original = f.manager.localFile(id)!!
            val edit = requireNotNull(f.manager.prepareExternalEdit(id))
            val descriptor = context.contentResolver.openFileDescriptor(Uri.parse(edit.uri), "wt")!!
            val raw = descriptor.fileDescriptor
            android.system.Os.write(raw, "partial".toByteArray(), 0, 7)
            descriptor.closeWithError("Fixture editor save failed")
            assertFalse("Error release must not leak a writable descriptor", raw.valid())
            withTimeout(10_000) { f.manager.edits.first { copies -> copies.any { it.id == edit.id && it.saveFailed } } }
            assertEquals(0, EditWriteHandles.shared.version(edit.id).active)
            f.manager.setAppForeground(false); f.manager.setAppForeground(true)
            delay(200)
            assertTrue(f.manager.transfers.value.none { it.file.kind == TransferKind.UPLOAD })
            f.endpoint.assertUploads()
            assertEquals("partial", f.read(edit.uri))
            assertEquals("before", f.read(original.uri))
            assertTrue(ExternalEditStore(File(context.filesDir, "workspace-edits")).load()
                .single { it.id == edit.id }.externalSaveFailed)
            context.contentResolver.openOutputStream(Uri.parse(edit.uri), "wt")!!.use { it.write("completed".toByteArray()) }
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads("completed".toByteArray())
            assertFalse(f.manager.edits.value.single { it.id == edit.id }.saveFailed)
        } finally { f.close() }
    }

    @Test fun explicitRetryCanUploadRetainedErrorCopyWithoutReplayingOnResume() = runBlocking {
        val f = Fixture()
        try {
            f.endpoint.uploadStatus = 204
            val edit = requireNotNull(f.manager.prepareExternalEdit(f.download()))
            val descriptor = context.contentResolver.openFileDescriptor(Uri.parse(edit.uri), "wt")!!
            val bytes = "retained".toByteArray()
            android.system.Os.write(descriptor.fileDescriptor, bytes, 0, bytes.size)
            descriptor.closeWithError("Fixture editor save failed")
            withTimeout(10_000) { f.manager.edits.first { copies -> copies.any { it.id == edit.id && it.saveFailed } } }
            f.endpoint.assertUploads()
            assertTrue(f.manager.retryEditedCopy(edit.id))
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads(bytes)
            assertFalse(f.manager.edits.value.single { it.id == edit.id }.saveFailed)
        } finally { f.close() }
    }

    @Test fun coldEditNotificationAssociationAndLocallyEditedCopySurviveManagerRecreation() = runBlocking {
        val f = Fixture()
        try {
            val id = f.download()
            val cached = f.manager.localFile(id)!!
            assertTrue(f.manager.saveLocalText(cached, "protected local edit"))
            val saved = f.manager.localFile(id)!!
            assertNotEquals(cached.uri, saved.uri)
            assertTrue(Uri.parse(saved.uri).pathSegments.first() == "workspace_local")
            f.recreate()
            f.manager.localFilesReady.first { it }
            assertTrue(f.manager.openRequests.value.isEmpty())
            assertEquals("protected local edit", f.read(f.manager.localFile(id)!!.uri))
            assertTrue(f.manager.canEditOriginal(id))
            val edit = requireNotNull(f.manager.prepareExternalEdit(id))
            assertEquals("protected local edit", f.read(edit.uri))
            f.endpoint.assertUploads() // Neither local text saving nor cold preparation writes remotely.
            assertTrue(f.manager.deleteLocalCopy(f.manager.localFile(id)!!))
            assertNull(f.manager.localFile(id))
            assertEquals("protected local edit", f.read(edit.uri)) // Delete touches only the local download.
        } finally { f.close() }
    }

    @Test fun completedDownloadMetadataSurvivesRecreationAndSharingWithoutChangingCompletionTime() = runBlocking {
        val f = Fixture()
        try {
            val startedAt = System.currentTimeMillis()
            val id = f.download()
            val downloaded = requireNotNull(f.manager.localFile(id))
            val completedAt = requireNotNull(downloaded.completedAtMillis)
            assertTrue(completedAt in startedAt..System.currentTimeMillis())
            assertEquals(f.read(downloaded.uri).toByteArray(Charsets.UTF_8).size.toLong(), downloaded.sizeBytes)
            assertEquals(downloaded.sizeBytes, f.catalogueEntries().single { it.id == id }.sizeBytes)
            assertEquals(completedAt, f.catalogueEntries().single { it.id == id }.completedAtMillis)
            assertTrue(f.manager.retainForSharing(Uri.parse(downloaded.uri)))
            f.recreate()
            withTimeout(10_000) { f.manager.localFilesReady.first { it } }
            val restored = requireNotNull(f.manager.localFile(id))
            assertEquals(downloaded.sizeBytes, restored.sizeBytes)
            assertEquals(completedAt, restored.completedAtMillis)
            f.manager.refreshLocalFiles()
            assertEquals(completedAt, f.manager.localFile(id)!!.completedAtMillis)
        } finally { f.close() }
    }

    @Test fun legacyDownloadLearnsActualSizeWithoutInventingCompletionTime() = runBlocking {
        val f = Fixture()
        try {
            val id = f.download()
            val actualSize = f.read(f.manager.localFile(id)!!.uri).toByteArray(Charsets.UTF_8).size.toLong()
            f.recreate(beforeRestore = { f.removeStoredDownloadMetadata(id) })
            withTimeout(10_000) { f.manager.localFilesReady.first { it } }
            val legacy = requireNotNull(f.manager.localFile(id))
            assertTrue(legacy.available)
            assertEquals(actualSize, legacy.sizeBytes)
            assertNull(legacy.completedAtMillis)
            val persisted = f.catalogueEntries().single { it.id == id }
            assertEquals(actualSize, persisted.sizeBytes)
            assertNull(persisted.completedAtMillis)
            f.recreate()
            withTimeout(10_000) { f.manager.localFilesReady.first { it } }
            assertEquals(actualSize, f.manager.localFile(id)!!.sizeBytes)
            assertNull(f.manager.localFile(id)!!.completedAtMillis)
        } finally { f.close() }
    }

    @Test fun foregroundBeforeRestoreWaitsAndSynchronizesRestoredChangedCopy() = runBlocking {
        val f = Fixture()
        try {
            f.endpoint.uploadStatus = 204
            val store = ExternalEditStore(File(context.filesDir, "workspace-edits"))
            val remote = requireNotNull(f.manager.captureScope(f.server.id, f.connection, "/project"))
            val edit = store.create(f.server.id, ExternalEditStore.fingerprint(remote), "/project", null,
                PATH, "uploaded.bin", "text/plain") { it.writeText("before") }
            store.file(edit).writeText("restored")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blocked = object : ContextWrapper(context) {
                override fun getFilesDir(): File {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return context.filesDir
                }
            }
            f.recreate(blocked)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            f.manager.setAppForeground(true)
            f.endpoint.assertUploads()
            release.countDown()
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads("restored".toByteArray())
        } finally { f.close() }
    }

    @Test fun desktopDownloadsEntryRemovesMissingCacheAndDoesNotRestoreItsGhost(): Unit = runBlocking {
        val f = Fixture()
        fun captureDownloads(name: String) {
            compose.waitForIdle()
            val image = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) {
                "Downloads screenshot is unavailable"
            }
            try {
                File(context.cacheDir, name).outputStream().use {
                    check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { image.recycle() }
        }
        try {
            val id = f.download()
            val local = requireNotNull(f.manager.localFile(id))
            compose.setContent {
                MaterialTheme {
                    GlobalFileTransfers(f.manager, false, {}) {
                        DesktopSessionTabs(emptyList(), emptyList(), emptyMap(), emptySet(), emptySet(), null,
                            {}, {}, { _, _ -> }, {}, sessionActive = false)
                    }
                }
            }
            compose.onNodeWithContentDescription(context.getString(R.string.more_options)).performClick()
            compose.onNodeWithText(context.getString(R.string.downloads_title)).performClick()
            compose.onNodeWithText(context.getString(R.string.downloads_title)).assertIsDisplayed()
            compose.onNodeWithText("uploaded.bin").assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.workspace_open_file)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.workspace_share_file)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.downloads_save_as)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.downloads_delete_local)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.downloads_edit_local)).assertDoesNotExist()
            compose.onNodeWithContentDescription(context.getString(R.string.workspace_edit_external)).assertDoesNotExist()
            compose.onNodeWithContentDescription(context.getString(R.string.workspace_upload_file)).assertDoesNotExist()

            captureDownloads("downloads-valid-only.png")

            // Keep the completed queue entry: reconciliation must remove it as well as its catalogue
            // record, otherwise the missing file comes back as a completed TransferItem.
            context.contentResolver.delete(Uri.parse(local.uri), null, null)
            f.manager.refreshLocalFiles()
            assertNull(f.manager.localFile(id))
            assertTrue(f.manager.downloads.value.none { it.id == id })
            assertTrue(f.manager.transfers.value.none { it.id == id })
            assertTrue(f.catalogueEntries().none { it.id == id })
            compose.onNodeWithText("uploaded.bin").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.downloads_missing)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_empty)).assertIsDisplayed()
            captureDownloads("downloads-existing-only.png")
            f.recreate()
            withTimeout(10_000) { f.manager.localFilesReady.first { it } }
            assertNull(f.manager.localFile(id))
            assertTrue(f.catalogueEntries().isEmpty())
        } finally { f.close() }
    }

    @Test fun downloadsExcludeExternalEditCopiesAndAutomaticWriteBackHistory(): Unit = runBlocking {
        val f = Fixture()
        try {
            f.endpoint.uploadStatus = 204
            val id = f.download()
            val original = requireNotNull(f.manager.localFile(id))
            val edit = requireNotNull(f.manager.prepareExternalEdit(id))
            assertTrue(f.manager.deleteLocalCopy(original))
            assertEquals("before", f.read(edit.uri))
            compose.setContent {
                MaterialTheme { GlobalFileTransfers(f.manager, true, {}) { Text("Session") } }
            }
            compose.onNodeWithText(context.getString(R.string.downloads_title)).assertIsDisplayed()
            compose.onNodeWithText("uploaded.bin").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_empty)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.downloads_edit_local)).assertDoesNotExist()
            compose.onNodeWithContentDescription(context.getString(R.string.workspace_edit_external)).assertDoesNotExist()
            compose.onNodeWithContentDescription(context.getString(R.string.workspace_upload_file)).assertDoesNotExist()
            compose.onNodeWithContentDescription(context.getString(R.string.retry)).assertDoesNotExist()

            f.manager.setAppForeground(false)
            context.contentResolver.openOutputStream(Uri.parse(edit.uri), "wt")!!.use {
                it.write("automatic edit".toByteArray())
            }
            f.manager.setAppForeground(true)
            f.uploadSettled(GlobalTransferStatus.COMPLETED)
            f.endpoint.assertUploads("automatic edit".toByteArray())
            assertTrue(f.manager.transfers.value.any { it.ownerId == "edit:${edit.id}" })
            assertTrue(f.manager.edits.value.any { it.id == edit.id && it.available })
            assertEquals("automatic edit", f.read(edit.uri))
            compose.onNodeWithText("uploaded.bin").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.workspace_upload_complete)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_empty)).assertIsDisplayed()
        } finally { f.close() }
    }

    @Test fun localSaveAndDeleteAreAtomicAndStaleSaveCannotResurrectDeletedCopy(): Unit = runBlocking {
        val copies = object : ProtectedLocalCopies(File(context.filesDir, "workspace-local")) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val writes = java.util.concurrent.atomic.AtomicInteger()
            @Volatile var hold = false
            override fun saveText(id: String, name: String, text: String): File {
                writes.incrementAndGet()
                if (hold) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return super.saveText(id, name, text)
            }
        }
        val f = Fixture(copies = copies)
        try {
            val id = f.download()
            assertTrue(f.manager.saveLocalText(f.manager.localFile(id)!!, "first protected text"))
            val file = f.manager.localFile(id)!!
            copies.hold = true
            val saving = async(Dispatchers.IO) { f.manager.saveLocalText(file, "second protected text") }
            try {
                assertTrue(copies.entered.await(5, TimeUnit.SECONDS))
                withContext(Dispatchers.IO) {
                    // Same IO dispatcher + UNDISPATCHED makes this advance synchronously until
                    // the real manager suspends at the contended catalogue mutex, not a timer.
                    val deleting = async(start = CoroutineStart.UNDISPATCHED) { f.manager.deleteLocalCopy(file) }
                    assertFalse("Delete must wait while content and catalogue are committing", deleting.isCompleted)
                    copies.release.countDown()
                    assertTrue(saving.await())
                    assertTrue(deleting.await())
                }
                assertNull(f.manager.localFile(id))
                assertFalse(copies.file(id, file.name).exists())
                copies.hold = false
                val writes = copies.writes.get()
                assertFalse("Deleted-before-admission save must be rejected", f.manager.saveLocalText(file, "stale text"))
                assertEquals("Rejected save must not write content", writes, copies.writes.get())
                assertNull(f.manager.localFile(id))
            } finally {
                copies.release.countDown()
                saving.cancelAndJoin()
            }
        } finally { f.close() }
    }

    private inner class Fixture(hold: Boolean = false, private val copies: ProtectedLocalCopies? = null) {
        val endpoint = UploadHttpEndpoint("edit-workflow")
        private val json = NetworkModule.provideJson()
        private val client = NetworkModule.provideHttpClient(json)
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        private val api = OpenCodeApi(client, json, SettingsRepository(preferences, json, context), MessageImageCache(context))
        private val servers = ServerRepository(preferences, api, json)
        val server = runBlocking { servers.addServer(endpoint.url) }
        val connection = ServerConnection.from(server.url, server.username, server.password)
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(server)); updateConnectedServerIds(setOf(server.id))
        }
        private val catalogueRoot = File(context.noBackupFilesDir, "file-workflow-${UUID.randomUUID()}")
        private val scopes = mutableListOf<CoroutineScope>()
        private val ids = mutableListOf<String>()
        val admission = CompletableDeferred<Unit>().apply { if (!hold) complete(Unit) }
        var manager = createManager(context)

        private fun createManager(managerContext: Context): GlobalFileTransferManager {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
            return GlobalFileTransferManager(managerContext, api, connections, object : TransferForeground {
                override fun start(id: String) = Unit
                override suspend fun awaitReady(id: String) { admission.await() }
                override fun finished(id: String) = Unit
            }, scope, savedServers = servers, localCatalogue = LocalDownloadStore(catalogueRoot),
                protectedLocalCopies = copies).also {
                it.setAppForeground(true)
            }
        }

        suspend fun recreate(managerContext: Context = context, beforeRestore: () -> Unit = {}) {
            scopes.last().cancel()
            withTimeout(10_000) { scopes.last().coroutineContext[Job]!!.join() }
            beforeRestore()
            manager = createManager(managerContext)
        }

        fun removeStoredDownloadMetadata(id: String) {
            val file = File(catalogueRoot, "$id.properties")
            val properties = java.util.Properties().apply {
                file.inputStream().use(::load)
                remove("sizeBytes")
                remove("completedAtMillis")
            }
            file.outputStream().use { properties.store(it, null) }
            check(file.setLastModified(1_600_000_000_000L))
        }

        suspend fun download(action: FileOpenAction? = null, await: Boolean = true): String {
            val remote = requireNotNull(manager.captureScope(server.id, connection, "/project"))
            val id = requireNotNull(manager.download("workspace", remote, "uploaded.bin", PATH,
                FileContent("text", "before", mimeType = "text/plain"), false, null, action, allowEdit = true))
            ids += id
            if (await) {
                completed(id)
                // Local-edit actions are offered only for a published Downloads record.
                withTimeout(10_000) { manager.downloads.first { items -> items.any { it.id == id && it.available } } }
            }
            return id
        }

        fun catalogueEntries(): List<LocalDownload> = LocalDownloadStore(catalogueRoot).load()

        suspend fun completed(id: String) {
            withTimeout(10_000) { manager.transfers.first { items ->
                items.any { it.id == id && it.status == GlobalTransferStatus.COMPLETED }
            } }
        }

        suspend fun uploadSettled(status: GlobalTransferStatus) {
            withTimeout(10_000) { manager.transfers.first { items ->
                items.any { it.file.kind == TransferKind.UPLOAD && it.status == status }
            } }
        }

        fun read(uri: String): String = context.contentResolver.openInputStream(Uri.parse(uri))!!.use {
            it.readBytes().toString(Charsets.UTF_8)
        }

        suspend fun close() {
            admission.complete(Unit)
            scopes.forEach { it.cancel() }
            scopes.forEach { withTimeout(10_000) { it.coroutineContext[Job]!!.join() } }
            ids.forEach { id ->
                manager.localFile(id)?.let { manager.deleteLocalCopy(it) }
                File(context.cacheDir, "workspace/resumable/$id").deleteRecursively()
                File(context.filesDir, "workspace-local/$id").deleteRecursively()
            }
            ExternalEditStore(File(context.filesDir, "workspace-edits")).load().filter { it.serverId == server.id }.forEach {
                File(context.filesDir, "workspace-edits/${it.id}").deleteRecursively()
            }
            catalogueRoot.deleteRecursively()
            client.close(); endpoint.close()
            ServerProtocolRegistry.clear()
        }
    }

    private companion object { const val PATH = "/project/uploaded.bin" }
}
