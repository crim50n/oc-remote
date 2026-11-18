package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.ServerConnection
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class LocalFileEditStoresTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun metadataStagingFilenameCannotReplaceWritableOriginalNewContent() {
        val store = ExternalEditStore(temporary.newFolder("edits"))
        for (name in listOf("original.new", "original.properties")) {
            val edit = store.create("server", "digest", "/project", "workspace", "/project/$name", name, "text/plain") {
                it.writeText("original")
            }
            assertNotEquals(name, edit.name)
            assertEquals("original", store.file(edit).readText())
            store.file(edit).writeText("modified")
            store.save(edit.copy(uploadAttempted = true))
            val restored = store.load().single { it.id == edit.id }
            assertEquals("/project/$name", restored.path)
            assertEquals("modified", store.file(restored).readText())
            assertTrue(restored.uploadAttempted)
        }
    }

    @Test fun sameSizeChangedBytesAreDetectedButTimestampAndNoOpSaveAreNotChanges() {
        val store = ExternalEditStore(temporary.newFolder("edits"))
        val edit = store.create("server", "digest", "/project", null, "same.txt", "same.txt", "text/plain") { it.writeText("AAAA") }
        store.file(edit).writeText("AAAA")
        store.file(edit).setLastModified(1)
        assertFalse(store.changed(edit))
        store.file(edit).writeText("BBBB")
        assertTrue(store.changed(edit))
        store.save(edit.copy(uploadedHash = ExternalEditStore.hash(store.file(edit))))
        assertFalse(store.changed(store.load().single()))
    }

    @Test fun failedAttemptAndExactOriginalSurviveRestoreWithoutDeletingEditedCopy() {
        val root = temporary.newFolder("edits")
        val store = ExternalEditStore(root)
        val edit = store.create("original-server", "credential-digest", "/original", "original-workspace",
            "/original/file.txt", "file.txt", "text/plain") { it.writeText("before") }
        store.file(edit).writeText("after")
        store.save(edit.copy(uploadAttempted = true, externalSaveFailed = true))
        val restored = ExternalEditStore(root).load().single()
        assertTrue(restored.uploadAttempted)
        assertTrue(restored.externalSaveFailed)
        assertEquals("original-server", restored.serverId)
        assertEquals("/original", restored.directory)
        assertEquals("original-workspace", restored.workspaceId)
        assertEquals("/original/file.txt", restored.path)
        assertEquals("after", store.file(restored).readText())
        assertTrue(store.changed(restored))
        assertTrue(store.delete(restored))
        assertFalse(store.file(restored).exists())
        assertTrue(store.load().isEmpty())
    }

    @Test fun ordinaryDownloadsAndMetadataSiblingsNeverReceiveExternalWriteAccess() {
        val store = ExternalEditStore(temporary.newFolder("edits"))
        val edit = store.create("server", "digest", "/project", null, "file.txt", "file.txt", "text/plain") { it.writeText("text") }
        assertTrue(externalEditWriteAllowed(listOf("workspace_edits", edit.id, edit.name), listOf(edit)))
        for (parts in listOf(
            listOf("workspace", edit.id, edit.name),
            listOf("workspace_local", edit.id, edit.name),
            listOf("workspace_edits", edit.id, "original.new"),
            listOf("workspace_edits", edit.id, "original.properties"),
            listOf("workspace_edits", UUID.randomUUID().toString(), edit.name),
            listOf("workspace_edits", edit.id, edit.name, "extra"),
        )) assertFalse(parts.toString(), externalEditWriteAllowed(parts, listOf(edit)))
    }

    @Test fun locallyEditedCopySurvivesCacheAgeAndBytePressureAndCanBeReopened() {
        val id = UUID.randomUUID().toString()
        var now = 100L
        val cache = TransferFileCache(temporary.newFolder("cache"), maxBytes = 8, maxAgeMs = 10,
            sharingGraceMs = 0, clockMs = { now })
        val lease = cache.acquire(id, "file.txt", 8)
        lease.file.writeText("original"); lease.complete()
        val protectedRoot = temporary.newFolder("files")
        val protected = ProtectedLocalCopies(protectedRoot).saveText(id, "file.txt", "user's only edited text")
        now = 1000
        cache.prune()
        assertFalse(lease.file.exists())
        val pressure = cache.acquire(UUID.randomUUID().toString(), "new.txt", 8)
        pressure.file.writeText("pressure"); pressure.complete()
        assertEquals("user's only edited text", protected.readText())
        assertEquals(protected, ProtectedLocalCopies(protectedRoot).file(id, "file.txt"))
    }

    @Test fun downloadCataloguePreservesColdNotificationEditTargetWithoutCredentials() {
        val root = temporary.newFolder("catalogue")
        val remote = FileTransferScope("server", ServerConnection("https://fixture.invalid", "Basic fixture-secret"),
            4, "/original", "workspace")
        val original = DownloadOriginal(remote.serverId, ExternalEditStore.fingerprint(remote),
            remote.directory, remote.workspaceId, "/original/file.txt")
        val item = LocalDownload(UUID.randomUUID().toString(), "file.txt", "content://fixture/file", "text/plain", original = original)
        LocalDownloadStore(root).save(item)
        assertEquals(item, LocalDownloadStore(root).load().single())
        val preparation = item.copy(editorOnly = true)
        LocalDownloadStore(root).save(preparation)
        assertEquals(preparation, LocalDownloadStore(root).load().single())
        // Existing catalogues predate the flag; absence must preserve ordinary Downloads behavior.
        val metadata = root.listFiles()!!.single()
        val legacy = java.util.Properties().apply { metadata.inputStream().use(::load); remove("editorOnly") }
        metadata.outputStream().use { legacy.store(it, null) }
        assertEquals(item, LocalDownloadStore(root).load().single())
        assertFalse(root.listFiles()!!.single().readText().contains("fixture-secret"))
        assertNotEquals(original.fingerprint, ExternalEditStore.fingerprint(
            FileTransferScope("server", remote.connection.copy(authHeader = "Basic different"), 4, "/original", "workspace")))
        LocalDownloadStore(root).remove(item.id)
        assertTrue(LocalDownloadStore(root).load().isEmpty())
    }
}
