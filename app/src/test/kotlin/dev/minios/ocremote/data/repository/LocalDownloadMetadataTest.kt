package dev.minios.ocremote.data.repository

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Properties
import java.util.UUID

class LocalDownloadMetadataTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun actualEmptyAndLargeSizesAndCompletionTimeSurviveCatalogueRewrites() {
        val root = temporary.newFolder("catalogue")
        val completedAt = 1_794_986_700_123L
        for (size in listOf(0L, 3L * 1024 * 1024 * 1024 + 7)) {
            val original = LocalDownload(UUID.randomUUID().toString(), "app.apk", "content://fixture/payload",
                "application/vnd.android.package-archive", sizeBytes = size, completedAtMillis = completedAt)
            LocalDownloadStore(root).save(original)
            val restored = LocalDownloadStore(root).load().single { it.id == original.id }
            assertEquals(original, restored)
            LocalDownloadStore(root).save(restored.copy(name = "renamed.apk"))
            val renamed = LocalDownloadStore(root).load().single { it.id == original.id }
            assertEquals(size, renamed.sizeBytes)
            assertEquals(completedAt, renamed.completedAtMillis)
        }
    }

    @Test fun legacyCatalogueDoesNotInventZeroSizeOrUseMetadataModificationAsCompletion() {
        val root = temporary.newFolder("legacy")
        val id = UUID.randomUUID().toString()
        val metadata = writeLegacy(root, id)
        check(metadata.setLastModified(1_600_000_000_000L))
        val legacy = LocalDownloadStore(root).load().single()
        assertEquals(id, legacy.id)
        assertNull(legacy.sizeBytes)
        assertNull(legacy.completedAtMillis)
        LocalDownloadStore(root).save(legacy)
        val restored = LocalDownloadStore(root).load().single()
        assertNull(restored.sizeBytes)
        assertNull(restored.completedAtMillis)
    }

    @Test fun malformedOrNegativeOptionalMetadataDoesNotDiscardTheDownload() {
        val root = temporary.newFolder("invalid")
        val id = UUID.randomUUID().toString()
        for ((size, time) in listOf("-1" to "-1", "NaN" to "NaN", "9223372036854775808" to "0")) {
            writeLegacy(root, id, size, time)
            val restored = LocalDownloadStore(root).load().single()
            assertEquals("file.bin", restored.name)
            assertEquals("content://fixture/payload", restored.uri)
            assertNull(restored.sizeBytes)
            assertNull(restored.completedAtMillis)
        }
    }

    private fun writeLegacy(root: File, id: String, size: String? = null, time: String? = null): File {
        val properties = Properties().apply {
            setProperty("name", "file.bin")
            setProperty("uri", "content://fixture/payload")
            setProperty("mime", "application/octet-stream")
            size?.let { setProperty("sizeBytes", it) }
            time?.let { setProperty("completedAtMillis", it) }
        }
        return File(root, "$id.properties").also { file ->
            file.outputStream().use { properties.store(it, null) }
        }
    }
}
