package dev.minios.ocremote.data.api

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

class GenerationFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun write(owner: GenerationCache.Owner, bytes: ByteArray): File = owner.create().let {
        it.writeBytes(bytes)
        owner.finish(it)
    }

    @Test fun defaultGenerationCacheDoesNotCapAggregateStorageAt128MiBOrOneGiB() {
        val root = temporary.newFolder("generation-cache")
        val cache = GenerationCache(root, slot = 1024L * 1024 * 1024 + 1)
        val owner = cache.owner()
        val reservation = owner.create()
        assertTrue(reservation.isFile)
        owner.release(reservation)
        owner.close()
        val second = cache.owner()
        assertTrue(second.create().isFile)
        second.close()
        // User-triggered Android Clear cache may remove this subtree without deleting app data.
        assertTrue(root.deleteRecursively())
        assertFalse(reservation.exists())
    }

    @Test fun crossControllerCachePressureNeverEvictsLiveOrStalePinnedDrafts() {
        val root = temporary.newFolder()
        val a = GenerationCache(root, limit = 48, slot = 16).owner()
        val b = GenerationCache(root, limit = 48, slot = 16).owner()
        val first = write(a, ByteArray(16) { 1 })
        val modeDraft = write(a, ByteArray(16) { 2 })
        val otherController = write(b, ByteArray(16) { 3 })
        first.setLastModified(1); modeDraft.setLastModified(1)
        try { b.create(); fail("Pinned files were evicted to admit a new writer") }
        catch (_: IllegalStateException) { }
        assertTrue(first.exists()); assertTrue(modeDraft.exists()); assertTrue(otherController.exists())
        a.release(first)
        val replacement = b.create()
        assertFalse(first.exists())
        assertTrue(modeDraft.exists()); assertTrue(otherController.exists()); assertTrue(replacement.exists())
        a.close(); b.close()
    }

    @Test fun exportSnapshotPinSurvivesResultReplacementAndOwnerDisposalUntilReleased() = runBlocking {
        val root = temporary.newFolder()
        val cache = GenerationCache(root, limit = 32, slot = 16)
        val a = cache.owner()
        val b = cache.owner()
        val bytes = ByteArray(16) { it.toByte() }
        val source = write(a, bytes)
        val snapshot = GenerationExport.Image(GenerationAsset(source, "image/png", "result.png"), a.pin(source))
        a.release(source); a.close() // Clear/replacement/disposal must not release the export lease.
        val newer = write(b, ByteArray(16) { 9 })
        try { b.create(); fail("Pending export evicted") } catch (_: IllegalStateException) { }
        val output = ByteArrayOutputStream()
        writeGenerationExport(snapshot, { output })
        assertArrayEquals(bytes, output.toByteArray())
        snapshot.close(); snapshot.close()
        val next = b.create()
        assertFalse(source.exists()); assertTrue(newer.exists()); assertTrue(next.exists())
        b.close()
    }

    @Test fun missingOrOversizedExportSourceNeverOpensOrDeletesExistingDestination() = runBlocking {
        val source = temporary.newFile()
        val destination = temporary.newFile().apply { writeText("existing document") }
        var opens = 0
        var cleanups = 0
        val snapshot = GenerationExport.Image(GenerationAsset(source, "image/png", "result.png"), java.io.Closeable {})
        for (missing in listOf(true, false)) {
            if (missing) source.delete()
            else RandomAccessFile(source, "rw").use { it.setLength(GENERATION_FILE_LIMIT.toLong() + 1) }
            try {
                writeGenerationExport(snapshot, { opens++; destination.outputStream() }, { cleanups++; destination.delete() })
                fail("Invalid export source accepted")
            } catch (_: IllegalArgumentException) { }
            assertEquals("existing document", destination.readText())
            assertEquals(0, opens); assertEquals(0, cleanups)
        }
    }

    @Test fun sourceIsAlreadyOpenBeforeDestinationIsTouchedAndFailedWritesCleanUpOnlyOpenedDestination() = runBlocking {
        val source = temporary.newFile().apply { writeText("snapshot bytes") }
        val snapshot = GenerationExport.Image(GenerationAsset(source, "image/png", "result.png"), java.io.Closeable {})
        val output = ByteArrayOutputStream()
        writeGenerationExport(snapshot, { source.delete(); output })
        assertEquals("snapshot bytes", output.toString("UTF-8"))
        var cleaned = false
        try {
            writeGenerationExport(GenerationExport.Text("full text"), { object : java.io.OutputStream() {
                override fun write(value: Int) { throw java.io.IOException("write failed") }
            } }, { cleaned = true })
            fail("failed write reported success")
        } catch (_: java.io.IOException) { }
        assertTrue(cleaned)
    }

    @Test fun clipboardLimitUsesUtf8BytesAndFullTextExportDoesNotUseThatLimit() = runBlocking {
        assertEquals("a".repeat(GENERATION_COPY_LIMIT), generationCopyText("a".repeat(GENERATION_COPY_LIMIT)))
        val text = "🙂".repeat(20_000)
        assertTrue(text.length < GENERATION_COPY_LIMIT)
        try { generationCopyText(text); fail("UTF-8 clipboard limit ignored") } catch (_: IllegalArgumentException) { }
        val output = ByteArrayOutputStream()
        writeGenerationExport(GenerationExport.Text(text), { output })
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), output.toByteArray())
        try { GenerationExport.Text("a".repeat(1024 * 1024 + 1)); fail("Unbounded text snapshot") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun sharedFileLeaseSurvivesOwnerCloseButExpiresWithoutEvictingOtherLiveFiles() {
        val root = temporary.newFolder()
        var time = System.currentTimeMillis()
        val cache = GenerationCache(root, limit = 16, slot = 16, now = { time })
        val a = cache.owner()
        val shared = write(a, ByteArray(16))
        a.retainForSharing(shared); a.close()
        val b = cache.owner()
        try { b.create(); fail("Shared file evicted") } catch (_: IllegalStateException) { }
        assertTrue(shared.exists())
        time += 24 * 60 * 60 * 1000L + 1
        val next = b.create()
        assertFalse(shared.exists()); assertTrue(next.exists())
        b.close()
    }
}
