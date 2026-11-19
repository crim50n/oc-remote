package dev.minios.ocremote.cache

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.GenerationCache
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.repository.TransferFileCache
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.util.UUID

/**
 * Cache assets use Android's clearable internal cacheDir. Deleting cache entries does not
 * delete preferences, stored server settings or filesDir user edits.
 * Never invoke system Clear cache from instrumentation; it could erase application state.
 */
@RunWith(AndroidJUnit4::class)
class AndroidCacheOwnershipTest {
    @Test fun messageImagesLiveInClearableInternalCacheWithoutTouchingApplicationData() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.cacheDir, "ownership-test-" + UUID.randomUUID())
        val isolated = object : ContextWrapper(context) {
            override fun getCacheDir(): File = testRoot
        }
        val sentinel = File(context.filesDir, "cache-test-" + UUID.randomUUID() + ".txt")
        sentinel.writeText("preserve settings and edits")
        try {
            val result = MessageImageCache(isolated).cacheDataUrl(
                "data:image/png;base64,AQIDBAUGBwg=")
            val cached = File(URI(requireNotNull(result)))
            assertTrue(cached.isFile)
            assertTrue(cached.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
            assertTrue(cached.canonicalPath.startsWith(testRoot.canonicalPath + File.separator))
            assertFalse(cached.canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator))
            assertTrue(testRoot.deleteRecursively()) // Delete only our test-owned cache subtree.
            assertEquals("preserve settings and edits", sentinel.readText())
        } finally {
            testRoot.deleteRecursively()
            sentinel.delete()
        }
    }

    @Test fun transferAndGenerationCacheAreAlsoOwnedByAndroidCacheDir() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.cacheDir, "ownership-test-" + UUID.randomUUID())
        try {
            val transfer = TransferFileCache(File(testRoot, "workspace/resumable"))
            val lease = transfer.acquire(UUID.randomUUID().toString(), "sample.bin", expectedBytes = 4)
            val transferFile = lease.file
            assertTrue(transferFile.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
            assertTrue(lease.abort())

            val generated = GenerationCache(File(testRoot, "workspace/generation"))
            val owner = generated.owner()
            try {
                val entry = owner.create()
                assertTrue(entry.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
                owner.release(entry)
            } finally {
                owner.close()
            }
        } finally {
            testRoot.deleteRecursively()
        }
    }
}
