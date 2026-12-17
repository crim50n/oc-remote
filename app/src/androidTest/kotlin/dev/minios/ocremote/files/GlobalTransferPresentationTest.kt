package dev.minios.ocremote.files

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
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
import dev.minios.ocremote.data.repository.DownloadDescriptor
import dev.minios.ocremote.data.repository.GlobalFileTransferManager
import dev.minios.ocremote.data.repository.LocalDownloadStore
import dev.minios.ocremote.data.repository.ResumableDownloadStore
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.SpoolStage
import dev.minios.ocremote.data.repository.TransferFileCache
import dev.minios.ocremote.data.repository.TransferForeground
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.ui.components.GlobalFileTransfers
import dev.minios.ocremote.ui.components.LocalOpenFileTransfers
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class GlobalTransferPresentationTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = context.getString(id)

    @Composable
    private fun TransferEntry(screen: String) {
        val open = LocalOpenFileTransfers.current
        Column {
            Text(screen)
            Button(onClick = open) { Text(text(R.string.global_transfers_details)) }
        }
    }

    private fun removeItem() {
        compose.onNodeWithContentDescription(text(R.string.more_options)).performClick()
        compose.onNodeWithText(text(R.string.global_transfers_dismiss)).performClick()
    }

    @Test fun transferSurvivesWorkspaceRemovalAndCancelsHeldSave() {
        val f = Fixture()
        val token = UUID.randomUUID().toString()
        val uri = Uri.parse("content://${HeldTransferDocumentProvider.AUTHORITY}/$token")
        val resolver = context.contentResolver
        resolver.call(uri, "create", token, Bundle())
        try {
            val workspace = mutableStateOf(true)
            compose.setContent {
                MaterialTheme {
                    GlobalFileTransfers(f.manager, false, {}) {
                        TransferEntry(if (workspace.value) "Workspace child" else "Other screen")
                    }
                }
            }
            val id = requireNotNull(f.manager.saveImage("workspace", uri, byteArrayOf(1), "held-image.bin", "image/png"))
            assertTrue(resolver.call(uri, "awaitOpen", token, null)!!.getBoolean("opened"))
            compose.runOnIdle { workspace.value = false }
            compose.onNodeWithText("Other screen").assertIsDisplayed()
            compose.onNodeWithText("Workspace child").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_title, 1)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_details)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.global_transfers_channel)).assertDoesNotExist()
            assertTrue(f.manager.transfers.value.single().active)
            compose.onNodeWithContentDescription(text(R.string.global_transfers_details)).performClick()
            compose.onAllNodesWithText("held-image.bin").onLast().assertIsDisplayed()
            compose.onNodeWithText(text(R.string.global_transfers_dismiss)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            compose.runOnIdle { workspace.value = true }
            compose.onNodeWithText(text(R.string.global_transfers_channel)).assertDoesNotExist()
            assertTrue(f.manager.transfers.value.single().active)
            compose.onNodeWithContentDescription(text(R.string.global_transfers_details)).performClick()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_cancel)).assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_pause)).assertDoesNotExist()
            resolver.call(uri, "release", token, null)
            f.await { it.singleOrNull()?.status == GlobalTransferStatus.CANCELED }
            assertEquals(id, f.manager.transfers.value.single().id)
            assertEquals(0L, resolver.call(uri, "stats", token, null)!!.getLong("bytes"))
            assertTrue(f.manager.transfers.value.single().cancelRequested)
            compose.onAllNodesWithText(text(R.string.global_transfers_canceled)).onLast().assertIsDisplayed()
            compose.onNodeWithText(text(R.string.global_transfers_canceling)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_restart)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_cancel)).assertDoesNotExist()
            removeItem()
            f.await { it.isEmpty() }
            compose.onNodeWithText("held-image.bin").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_title, 1)).assertDoesNotExist()
        } finally {
            resolver.call(uri, "release", token, null)
            f.close()
            resolver.call(uri, "remove", token, null)
        }
    }

    @Test fun notificationRequestOpensOnceAndCanceledPausedDownloadCanBeDismissed() {
        val f = Fixture(paused = true, holdAdmission = true)
        try {
            val request = mutableStateOf(false)
            val consumed = AtomicInteger()
            compose.setContent {
                MaterialTheme {
                    GlobalFileTransfers(f.manager, request.value, {
                        consumed.incrementAndGet()
                        request.value = false
                    }) { TransferEntry("Workspace") }
                }
            }
            f.await { it.singleOrNull()?.status == GlobalTransferStatus.PAUSED }
            compose.waitUntil { !f.manager.isRestoring.value }
            compose.onNodeWithTag("activeTransferBar").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_title, 1)).assertDoesNotExist()
            compose.runOnIdle { request.value = true }
            compose.onNodeWithText(text(R.string.downloads_title)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_restart)).assertIsDisplayed()
            assertEquals(1, consumed.get())
            assertEquals(0, f.admissions.get())
            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            compose.onNodeWithText(text(R.string.global_transfers_channel)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.global_transfers_details)).performClick()
            assertEquals(1, consumed.get())
            // Hold admission so a real pause request can settle without contacting a server.
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).performClick()
            f.await { it.singleOrNull()?.let { item -> item.active && item.attempt == 2 && item.canPause } == true }
            compose.onNodeWithContentDescription(text(R.string.global_transfers_pause)).performClick()
            f.await { it.singleOrNull()?.status == GlobalTransferStatus.PAUSED }
            assertTrue(f.manager.transfers.value.single().pauseRequested)
            compose.onAllNodesWithText(text(R.string.global_transfers_paused)).onLast().assertIsDisplayed()
            compose.onNodeWithText(text(R.string.global_transfers_pausing)).assertDoesNotExist()
            f.releaseAdmission()
            // The restored fixture deliberately has no matching saved configuration. Resume must
            // be an explicit attempt, retaining the prefix when scope resolution fails locally.
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).performClick()
            f.await { it.singleOrNull()?.let { item -> !item.active && item.attempt == 3 } == true }
            assertEquals(2, f.admissions.get())
            assertEquals(2L, File(f.spoolRoot, "${f.pausedId}.part").length())
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_cancel)).performClick()
            f.await { it.singleOrNull()?.status == GlobalTransferStatus.CANCELED }
            assertTrue(f.manager.transfers.value.single().cancelRequested)
            compose.onAllNodesWithText(text(R.string.global_transfers_canceled)).onLast().assertIsDisplayed()
            compose.onNodeWithText(text(R.string.global_transfers_canceling)).assertDoesNotExist()
            assertFalse(File(f.spoolRoot, "${f.pausedId}.part").exists())
            assertFalse(File(f.spoolRoot, "${f.pausedId}.json").exists())
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_restart)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_cancel)).assertDoesNotExist()
            removeItem()
            f.await { it.isEmpty() }
            compose.onNodeWithText("partial.bin").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_title, 1)).assertDoesNotExist()
        } finally { f.close() }
    }

    @Test fun failedSaveOffersRestartWithoutRetryingOnRecomposition() {
        val f = Fixture()
        val token = UUID.randomUUID().toString()
        val uri = DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
        val resolver = context.contentResolver
        resolver.call(uri, "create", token, Bundle().apply {
            putString("package", context.packageName)
            putBoolean("denyOpen", true)
        })
        try {
            val screen = mutableStateOf(0)
            compose.setContent {
                MaterialTheme {
                    GlobalFileTransfers(f.manager, false, {}) { TransferEntry("Screen ${screen.value}") }
                }
            }
            requireNotNull(f.manager.saveImage("workspace", uri, byteArrayOf(1), "failed-image.bin", "image/png"))
            f.await { it.singleOrNull()?.status == GlobalTransferStatus.FAILED }
            compose.waitUntil { !f.manager.isRestoring.value }
            compose.onNodeWithTag("activeTransferBar").assertDoesNotExist()
            compose.onNodeWithText(text(R.string.global_transfers_details)).performClick()
            compose.onAllNodesWithText(text(R.string.transfer_failed)).onLast().assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_restart)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).assertDoesNotExist()
            repeat(3) { compose.runOnIdle { screen.value++ }; compose.waitForIdle() }
            assertEquals(1, f.admissions.get())
            assertEquals(1, f.manager.transfers.value.single().attempt)
            assertEquals(1, resolver.call(uri, "stats", token, null)!!.getInt("writes"))
            compose.onNodeWithContentDescription(text(R.string.global_transfers_cancel)).assertDoesNotExist()
            removeItem()
            f.await { it.isEmpty() }
            compose.onNodeWithText("failed-image.bin").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.global_transfers_title, 1)).assertDoesNotExist()
        } finally {
            f.close()
            resolver.call(uri, "remove", token, null)
        }
    }

    @Test fun completedSavePersistsInDownloadsAfterTransferDismissalAndKeepsDocument() {
        val f = Fixture()
        val token = UUID.randomUUID().toString()
        val uri = DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
        val resolver = context.contentResolver
        val payload = ByteArray(4096) { (it % 251).toByte() }
        resolver.call(uri, "create", token, Bundle().apply { putString("package", context.packageName) })
        try {
            compose.setContent {
                MaterialTheme { GlobalFileTransfers(f.manager, false, {}) { TransferEntry("Other screen") } }
            }
            val id = requireNotNull(f.manager.saveImage("workspace", uri, payload, "complete.bin", "image/png"))
            f.await { it.singleOrNull()?.status == GlobalTransferStatus.COMPLETED }
            runBlocking { withTimeout(10_000) { f.manager.downloads.first { it.any { file -> file.id == id && file.available } } } }
            compose.onNodeWithText(context.getString(R.string.global_transfers_title, 1)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.global_transfers_details)).performClick()
            compose.onNodeWithText("complete.bin").assertIsDisplayed()
            compose.onNodeWithText(Formatter.formatShortFileSize(context, payload.size.toLong()), substring = true).assertIsDisplayed()
            val savedMetadata = f.catalogueEntries().single { it.id == id }
            assertEquals(payload.size.toLong(), savedMetadata.sizeBytes)
            assertTrue(requireNotNull(savedMetadata.completedAtMillis) > 0)
            compose.onNodeWithContentDescription(text(R.string.workspace_open_file)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.workspace_share_file)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.close)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.close)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.downloads_save_as)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.downloads_delete_local)).assertDoesNotExist()
            assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .fetchSemanticsNodes().isEmpty())
            f.manager.dismiss(id)
            f.await { it.isEmpty() }
            compose.onNodeWithText("complete.bin").assertIsDisplayed()
            assertArrayEquals(payload, resolver.openInputStream(uri)!!.use { it.readBytes() })
            val stats = resolver.call(uri, "stats", token, null)!!
            assertTrue(stats.getBoolean("exists"))
            assertEquals(0, stats.getInt("deletes"))
        } finally {
            f.close()
            resolver.call(uri, "remove", token, null)
        }
    }

    @Test fun removeOneCompletedDownloadKeepsBothDocumentsAndDoesNotRestoreTheRow() {
        val f = Fixture()
        val resolver = context.contentResolver
        val documents = listOf("client.conf" to "mode=client\n", "server.conf" to "mode=server\n")
        val destinations = documents.map {
            val token = UUID.randomUUID().toString()
            token to DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
        }
        try {
            val ids = documents.zip(destinations).map { (document, destination) ->
                val (name, content) = document
                val (token, uri) = destination
                resolver.call(uri, "create", token, Bundle().apply { putString("package", context.packageName) })
                requireNotNull(f.manager.download("workspace", null, name, name, FileContent("text", content),
                    raw = false, destination = uri))
            }
            runBlocking {
                withTimeout(10_000) { f.manager.downloads.first { items -> ids.all { id -> items.any { it.id == id && it.available } } } }
            }
            val current = mutableStateOf(f.manager)
            compose.setContent {
                OpenCodeTheme(darkTheme = true, amoledDark = true) {
                    GlobalFileTransfers(current.value, false, {}) { TransferEntry("Workspace") }
                }
            }
            compose.onNodeWithText(text(R.string.global_transfers_details)).performClick()
            documents.forEach { (name, _) -> compose.onNodeWithText(name).assertIsDisplayed() }
            val remove = hasContentDescription(text(R.string.global_transfers_dismiss))
            compose.onAllNodes(remove).assertCountEquals(2)
            compose.onNodeWithContentDescription(text(R.string.downloads_delete_local)).assertDoesNotExist()
            f.captureAmoledDownloads("01-two-downloads")

            compose.onNode(remove and hasAnyAncestor(hasTestTag("downloadRow:${ids[0]}"))).performClick()
            compose.waitUntil(10_000) { f.manager.downloads.value.none { it.id == ids[0] } }
            compose.onNodeWithText(documents[0].first).assertDoesNotExist()
            compose.onNodeWithText(documents[1].first).assertIsDisplayed()
            assertEquals(listOf(ids[1]), f.catalogueEntries().map { it.id })
            assertEquals(listOf(ids[1]), f.manager.transfers.value.map { it.id })

            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            f.recreate()
            compose.runOnIdle { current.value = f.manager }
            compose.onNodeWithText(text(R.string.global_transfers_details)).performClick()
            compose.onNodeWithText(documents[0].first).assertDoesNotExist()
            compose.onNodeWithText(documents[1].first).assertIsDisplayed()
            compose.onAllNodes(remove).assertCountEquals(1)
            f.captureAmoledDownloads("02-one-download-after-recreation")

            documents.zip(destinations).forEach { (document, destination) ->
                val (token, uri) = destination
                assertArrayEquals(document.second.toByteArray(), resolver.openInputStream(uri)!!.use { it.readBytes() })
                val stats = resolver.call(uri, "stats", token, null)!!
                assertTrue(stats.getBoolean("exists"))
                assertEquals(1, stats.getInt("writes"))
                assertEquals(0, stats.getInt("deletes"))
            }
            assertEquals(2, f.admissions.get())
        } finally {
            f.close()
            destinations.forEach { (token, uri) -> resolver.call(uri, "remove", token, null) }
        }
    }

    @Test fun failedCatalogueRemovalKeepsCompletedDownloadForRetry() {
        val f = Fixture()
        val token = UUID.randomUUID().toString()
        val uri = DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
        val resolver = context.contentResolver
        val payload = byteArrayOf(4, 2)
        resolver.call(uri, "create", token, Bundle().apply { putString("package", context.packageName) })
        try {
            val id = requireNotNull(f.manager.saveImage("workspace", uri, payload, "retry.conf", "text/plain"))
            runBlocking { withTimeout(10_000) { f.manager.downloads.first { it.any { file -> file.id == id && file.available } } } }
            val current = mutableStateOf(f.manager)
            compose.setContent {
                MaterialTheme { GlobalFileTransfers(current.value, true, {}) { TransferEntry("Workspace") } }
            }
            val rollback = f.blockCatalogueRemoval(id)
            try {
                compose.onNodeWithContentDescription(text(R.string.global_transfers_dismiss)).performClick()
                val failure = text(R.string.global_transfers_action_failed)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("retry.conf").assertIsDisplayed()
                assertEquals(GlobalTransferStatus.COMPLETED, f.manager.transfers.value.single().status)
                assertArrayEquals(payload, resolver.openInputStream(uri)!!.use { it.readBytes() })
            } finally { rollback() }
            assertEquals(id, f.catalogueEntries().single().id)
            f.recreate()
            compose.runOnIdle { current.value = f.manager }
            assertTrue(f.manager.downloads.value.any { it.id == id && it.available })
            compose.onNodeWithText("retry.conf").assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_dismiss)).performClick()
            compose.waitUntil(10_000) {
                f.manager.downloads.value.isEmpty() &&
                    compose.onAllNodesWithText("retry.conf").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("retry.conf").assertDoesNotExist()
            assertTrue(f.catalogueEntries().isEmpty())
            assertArrayEquals(payload, resolver.openInputStream(uri)!!.use { it.readBytes() })
        } finally {
            f.close()
            resolver.call(uri, "remove", token, null)
        }
    }

    @Test fun appOwnedDownloadKeepsDeleteInsteadOfRemoveFromList() = runBlocking {
        val f = Fixture()
        try {
            val id = requireNotNull(f.manager.download("workspace", null, "cached.conf", "cached.conf",
                FileContent("text", "cache=owned\n"), raw = false, destination = null))
            val file = withTimeout(10_000) {
                f.manager.downloads.first { it.any { download -> download.id == id && download.available } }
            }.single { it.id == id }
            compose.setContent {
                MaterialTheme { GlobalFileTransfers(f.manager, true, {}) { TransferEntry("Workspace") } }
            }
            compose.onNodeWithContentDescription(text(R.string.downloads_delete_local)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_dismiss)).assertDoesNotExist()
            assertFalse(f.manager.removeFromList(file))
            assertEquals("cache=owned\n", context.contentResolver.openInputStream(Uri.parse(file.uri))!!
                .bufferedReader().use { it.readText() })
        } finally { f.close() }
    }

    @Test fun temporarilyUnreadableSavedDocumentIsHiddenWithoutLosingItsCatalogueOrPausedTransfer() = runBlocking {
        val f = Fixture(paused = true)
        val token = UUID.randomUUID().toString()
        val uri = DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
        val resolver = context.contentResolver
        val payload = byteArrayOf(4, 8, 15, 16, 23, 42)
        resolver.call(uri, "create", token, Bundle().apply { putString("package", context.packageName) })
        try {
            val id = requireNotNull(f.manager.saveImage("workspace", uri, payload, "saved-document.bin", "image/png"))
            withTimeout(10_000) { f.manager.downloads.first { files -> files.any { it.id == id && it.available } } }
            compose.setContent {
                MaterialTheme { GlobalFileTransfers(f.manager, true, {}) { TransferEntry("Other screen") } }
            }
            compose.onNodeWithText("saved-document.bin").assertIsDisplayed()
            compose.onNodeWithText("partial.bin").assertIsDisplayed()

            resolver.call(uri, "setReadAccess", token, Bundle().apply { putBoolean("allowed", false) })
            f.manager.refreshLocalFiles()
            assertFalse(f.manager.downloads.value.single { it.id == id }.available)
            assertTrue(f.catalogueEntries().any { it.id == id && it.uri == uri.toString() })
            compose.onNodeWithText("saved-document.bin").assertDoesNotExist()
            compose.onNodeWithText(text(R.string.downloads_missing)).assertDoesNotExist()
            compose.onNodeWithText("partial.bin").assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_resume)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.global_transfers_restart)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.global_transfers_empty)).assertDoesNotExist()
            val denied = resolver.call(uri, "stats", token, null)!!
            assertTrue(denied.getBoolean("exists")); assertEquals(0, denied.getInt("deletes"))
            assertEquals(2L, File(f.spoolRoot, "${f.pausedId}.part").length())

            resolver.call(uri, "setReadAccess", token, Bundle().apply { putBoolean("allowed", true) })
            f.manager.refreshLocalFiles()
            assertTrue(f.manager.downloads.value.single { it.id == id }.available)
            compose.onNodeWithText("saved-document.bin").assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.workspace_open_file)).assertIsDisplayed()
            assertArrayEquals(payload, resolver.openInputStream(uri)!!.use { it.readBytes() })
            val restored = resolver.call(uri, "stats", token, null)!!
            assertEquals(1, restored.getInt("writes")); assertEquals(0, restored.getInt("deletes"))
        } finally {
            f.close()
            resolver.call(uri, "remove", token, null)
        }
    }

    @Test fun validSavedResultRemainsVisibleWhenCataloguePersistenceFails() = runBlocking {
        val f = Fixture(catalogueBlocked = true)
        val token = UUID.randomUUID().toString()
        val uri = DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
        val resolver = context.contentResolver
        val payload = byteArrayOf(3, 1, 4, 1, 5, 9)
        resolver.call(uri, "create", token, Bundle().apply { putString("package", context.packageName) })
        try {
            val id = requireNotNull(f.manager.saveImage("workspace", uri, payload, "catalogue-unavailable.bin", "image/png"))
            withTimeout(10_000) { f.manager.downloads.first { files -> files.any { it.id == id && it.available } } }
            assertTrue("The fixture prevents catalogue persistence", f.catalogueEntries().isEmpty())
            assertArrayEquals(payload, resolver.openInputStream(uri)!!.use { it.readBytes() })
            compose.setContent {
                MaterialTheme { GlobalFileTransfers(f.manager, true, {}) { TransferEntry("Other screen") } }
            }
            compose.onAllNodesWithText("catalogue-unavailable.bin").assertCountEquals(1)
            compose.onNodeWithContentDescription(text(R.string.workspace_open_file)).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.workspace_share_file)).assertIsDisplayed()
            repeat(3) { f.manager.refreshLocalFiles() }
            assertEquals(1, f.manager.downloads.value.count { it.id == id })
            compose.onAllNodesWithText("catalogue-unavailable.bin").assertCountEquals(1)

            // An in-memory fallback is checked in the same way as a persisted download, not a raw
            // completed-transfer row which could display a missing or inaccessible payload.
            resolver.call(uri, "setReadAccess", token, Bundle().apply { putBoolean("allowed", false) })
            f.manager.refreshLocalFiles()
            assertFalse(f.manager.downloads.value.single { it.id == id }.available)
            compose.onNodeWithText("catalogue-unavailable.bin").assertDoesNotExist()
            compose.onNodeWithText(text(R.string.global_transfers_empty)).assertIsDisplayed()
            resolver.call(uri, "setReadAccess", token, Bundle().apply { putBoolean("allowed", true) })
            f.manager.refreshLocalFiles()
            compose.onAllNodesWithText("catalogue-unavailable.bin").assertCountEquals(1)
            assertArrayEquals(payload, resolver.openInputStream(uri)!!.use { it.readBytes() })
            val stats = resolver.call(uri, "stats", token, null)!!
            assertEquals(1, stats.getInt("writes")); assertEquals(0, stats.getInt("deletes"))
        } finally {
            f.close()
            resolver.call(uri, "remove", token, null)
        }
    }

    @Test fun restoredEditorPreparationKeepsItsResumeStateOutsideDownloads() {
        val f = Fixture(paused = true, editorOnlyPaused = true)
        try {
            f.await { items -> items.any { it.id == f.pausedId && it.status == GlobalTransferStatus.PAUSED } }
            compose.setContent {
                MaterialTheme { GlobalFileTransfers(f.manager, true, {}) { TransferEntry("Session") } }
            }
            compose.waitUntil(10_000) { f.manager.localFilesReady.value && !f.manager.isRestoring.value }
            val restored = f.manager.transfers.value.single { it.id == f.pausedId }
            assertTrue(restored.editorOnly); assertTrue(restored.canResume); assertTrue(restored.canRestart)
            assertEquals(2L, File(f.spoolRoot, "${f.pausedId}.part").length())
            assertTrue(File(f.spoolRoot, "${f.pausedId}.json").isFile)
            compose.onNodeWithText("partial.bin").assertDoesNotExist()
            compose.onNodeWithTag("activeTransferBar").assertDoesNotExist()
            compose.onNodeWithText(text(R.string.global_transfers_dismiss)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.global_transfers_empty)).assertIsDisplayed()
            assertEquals(0, f.admissions.get())
        } finally { f.close() }
    }

    private inner class Fixture(paused: Boolean = false, holdAdmission: Boolean = false,
        editorOnlyPaused: Boolean = false, catalogueBlocked: Boolean = false) {
        private val json = NetworkModule.provideJson()
        private val client = NetworkModule.provideHttpClient(json)
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        private val settings = SettingsRepository(preferences, json, context)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val root = File(context.cacheDir, "workspace/presentation-${UUID.randomUUID()}")
        val spoolRoot = File(context.noBackupFilesDir, "presentation-${UUID.randomUUID()}")
        private val catalogueRoot = File(context.noBackupFilesDir, "presentation-catalogue-${UUID.randomUUID()}").apply {
            // A real filesystem conflict makes LocalDownloadStore.save fail before publishing metadata.
            if (catalogueBlocked) check(createNewFile())
        }
        val pausedId = UUID.randomUUID().toString()
        val admissions = AtomicInteger()
        private val admission = CompletableDeferred<Unit>().apply { if (!holdAdmission) complete(Unit) }
        private val store = ResumableDownloadStore(spoolRoot, json)
        init {
            if (paused) {
                val connection = ServerConnection.from("http://127.0.0.1:1", "", "")
                store.create(DownloadDescriptor(id = pausedId, ownerId = "workspace", serverId = "fixture",
                    exactUrl = connection.baseUrl, configurationFingerprint = store.fingerprint(connection),
                    savedServer = false, directory = "/project", workspaceId = null, path = "partial.bin",
                    name = "partial.bin", destination = null, mime = "application/octet-stream",
                    etag = "\"fixture\"", total = 10, rangeSupported = true, stage = SpoolStage.PAUSED,
                    editorOnly = editorOnlyPaused))
                store.append(pausedId, byteArrayOf(1, 2), 2)
                store.checkpoint(pausedId)
            }
        }
        var manager = createManager()
            private set

        private fun createManager() = GlobalFileTransferManager(context, api, ServerConnectionStateRepository(), object : TransferForeground {
            override fun start(id: String) { admissions.incrementAndGet() }
            override suspend fun awaitReady(id: String) { admission.await() }
            override fun finished(id: String) = Unit
        }, scope, spools = ResumableDownloadStore(spoolRoot, json), completedCache = TransferFileCache(root),
            localCatalogue = LocalDownloadStore(catalogueRoot)).also { it.setAppForeground(true) }

        fun catalogueEntries() = LocalDownloadStore(catalogueRoot).load()

        fun blockCatalogueRemoval(id: String): () -> Unit {
            val record = File(catalogueRoot, "$id.properties")
            val data = record.readBytes()
            check(record.delete() && record.mkdir())
            val obstruction = File(record, "block-delete").apply { check(createNewFile()) }
            return {
                check(obstruction.delete() && record.delete())
                record.writeBytes(data)
            }
        }

        fun recreate() = runBlocking {
            check(manager.transfers.value.none { it.active })
            stopManager()
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            manager = createManager()
            withTimeout(10_000) {
                manager.localFilesReady.first { it }
                manager.isRestoring.first { !it }
            }
        }

        fun captureAmoledDownloads(name: String) {
            if (InstrumentationRegistry.getArguments().getString("downloadsCapture") != "true") return
            compose.waitForIdle()
            val frame = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            try {
                File(context.cacheDir, "downloads-capture/$name.png").apply { parentFile!!.mkdirs() }
                    .outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { frame.recycle() }
        }

        fun releaseAdmission() { admission.complete(Unit) }

        fun await(predicate: (List<dev.minios.ocremote.domain.model.GlobalFileTransfer>) -> Boolean) = runBlocking {
            withTimeout(10_000) { manager.transfers.first(predicate) }
        }

        fun close() = runBlocking {
            manager.transfers.value.filter { it.active }.forEach { manager.cancel(it.id) }
            withTimeout(10_000) { manager.transfers.first { items -> items.none { it.active } } }
            stopManager()
            client.close()
            root.deleteRecursively()
            spoolRoot.deleteRecursively()
            catalogueRoot.deleteRecursively()
        }

        private suspend fun stopManager() {
            scope.cancel()
            withTimeout(10_000) { scope.coroutineContext[Job]!!.join() }
        }
    }
}
