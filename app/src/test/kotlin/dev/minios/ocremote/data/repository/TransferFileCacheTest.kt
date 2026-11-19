package dev.minios.ocremote.data.repository

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class TransferFileCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun defaultAndroidCacheHasNoOneGiBCapNoAgeLimitAndCanBeCleared() {
        val root = temporary.newFolder("android-cache")
        var now = System.currentTimeMillis()
        val cache = TransferFileCache(root, clockMs = { now })
        // No actual 1-GiB allocation: admission only reserves the space and abort releases it.
        val large = cache.acquire(UUID.randomUUID().toString(), "bigger-than-one-gib.bin",
            1024L * 1024 * 1024 + 1)
        assertTrue(large.abort())
        val kept = complete(cache, 4)
        now += 30L * 24 * 60 * 60 * 1000
        cache.prune()
        assertTrue("Default cache must not delete files just for being old", kept.exists())
        repeat(140) { complete(cache, 0) }
        assertEquals(141, root.walkTopDown().count { it.isFile })
        // Android's standard Clear cache removes this whole cacheDir subtree externally.
        assertTrue(root.deleteRecursively())
        assertFalse(kept.exists())
        assertTrue(complete(cache, 1).isFile)
    }

    @Test fun freeSpaceFloorIsNotSilentlyBypassedByUnlimitedCache() {
        val root = temporary.newFolder("limited-disk")
        val cache = TransferFileCache(root, freeReserveBytes = Long.MAX_VALUE)
        try {
            cache.acquire(UUID.randomUUID().toString(), "cannot-overcommit", 1)
            fail("Device reserve must stop new writes")
        } catch (_: TransferCacheLimit) { }
    }

    @Test fun repeatedCompletionsStayWithinByteBudgetWithoutEvictingSharingGrace() {
        var now = 100_000L
        val root = temporary.newFolder()
        val cache = TransferFileCache(root, maxBytes = 10, maxAgeMs = 100_000, sharingGraceMs = 1000, clockMs = { now })
        val first = complete(cache, 6)
        try { cache.acquire(UUID.randomUUID().toString(), "next.bin", 6); fail("Evicted a recently shared result") }
        catch (_: TransferCacheLimit) { }
        assertTrue(first.exists())
        repeat(20) {
            now += 1001
            val result = complete(cache, 6)
            assertTrue(result.exists())
            assertTrue(root.walkTopDown().filter { it.isFile }.sumOf { it.length() } <= 10)
        }
        assertFalse(first.exists())
    }

    @Test fun activeOutputRemainsPinnedEvenPastTheAgeBudget() {
        var now = 100_000L
        val cache = TransferFileCache(temporary.newFolder(), maxBytes = 10, maxAgeMs = 2000,
            sharingGraceMs = 1000, clockMs = { now })
        val lease = cache.acquire(UUID.randomUUID().toString(), "active.bin", 6)
        lease.output(lease.file.outputStream()).use { it.write(ByteArray(6)) }
        lease.file.setLastModified(now)
        now += 10_000
        cache.prune()
        assertTrue(lease.file.exists())
        try { cache.acquire(UUID.randomUUID().toString(), "other.bin", 6); fail("Evicted active output") }
        catch (_: TransferCacheLimit) { }
        lease.complete()
        cache.prune()
        assertTrue(lease.file.exists())
        now += 2001
        cache.prune()
        assertFalse(lease.file.exists())
    }

    @Test fun lateOpenRefreshesGraceAndAgeCleanupLeavesUnrelatedFilesAlone() {
        var now = 100_000L
        val root = temporary.newFolder()
        val unrelated = File(root, "keep.txt").apply { writeText("user data") }
        val cache = TransferFileCache(root, maxBytes = 10, maxAgeMs = 2000,
            sharingGraceMs = 1000, clockMs = { now })
        val id = UUID.randomUUID().toString()
        val result = complete(cache, 6, id)
        now += 900
        assertTrue(cache.retainForSharing(id))
        now += 500
        try { cache.acquire(UUID.randomUUID().toString(), "other.bin", 6); fail("Ignored refreshed sharing grace") }
        catch (_: TransferCacheLimit) { }
        assertTrue(result.exists())
        now += 2001
        cache.prune()
        assertFalse(result.exists())
        assertEquals("user data", unrelated.readText())
    }

    @Test fun unknownLengthOutputCannotGrowPastTheReservedBudget() {
        val cache = TransferFileCache(temporary.newFolder(), maxBytes = 4)
        val lease = cache.acquire(UUID.randomUUID().toString(), "stream.bin")
        lease.output(lease.file.outputStream()).use {
            it.write(byteArrayOf(1, 2, 3))
            try { it.write(byteArrayOf(4, 5)); fail("Unbounded cache write") }
            catch (_: TransferCacheLimit) { }
        }
        assertEquals(3L, lease.file.length())
        assertTrue(lease.abort())
        assertFalse(lease.file.exists())
    }

    @Test fun zeroByteCompletionsCannotBypassTheFileCountBound() {
        var now = 100_000L
        val cache = TransferFileCache(temporary.newFolder(), maxFiles = 2, sharingGraceMs = 1000, clockMs = { now })
        complete(cache, 0); complete(cache, 0)
        try { cache.acquire(UUID.randomUUID().toString(), "third.bin"); fail("Unbounded zero-byte entries") }
        catch (_: TransferCacheLimit) { }
        now += 1001
        assertTrue(complete(cache, 0).isFile)
    }

    @Test fun oversizedAdmissionDoesNotEvictExistingFilesOrNotifyEviction() {
        var now = 100_000L
        var evictions = 0
        val cache = TransferFileCache(temporary.newFolder(), maxBytes = 10, maxAgeMs = 100_000,
            sharingGraceMs = 1000, clockMs = { now }, onEvicted = { evictions++ })
        val existing = complete(cache, 6)
        now += 1001
        try { cache.acquire(UUID.randomUUID().toString(), "too-large.bin", 11); fail("Impossible cache reservation") }
        catch (_: TransferCacheLimit) { }
        assertTrue(existing.isFile)
        assertEquals(6L, existing.length())
        assertEquals(0, evictions)
    }

    @Test fun successfulEvictionNotifiesAfterDeletionAndProtectedFilesDoNotNotify() {
        var now = 100_000L
        var evictions = 0
        var observed: File? = null
        val cache = TransferFileCache(temporary.newFolder(), maxBytes = 10, maxAgeMs = 100_000,
            sharingGraceMs = 1000, clockMs = { now }, onEvicted = {
                assertFalse(requireNotNull(observed).exists())
                evictions++
            })
        observed = complete(cache, 6)
        try { cache.acquire(UUID.randomUUID().toString(), "protected.bin", 6); fail("Sharing grace is protected") }
        catch (_: TransferCacheLimit) { }
        assertEquals(0, evictions)
        now += 1001
        val replacement = complete(cache, 6)
        assertTrue(replacement.isFile)
        assertEquals(1, evictions)
        cache.prune()
        assertEquals(1, evictions)
    }

    private fun complete(cache: TransferFileCache, bytes: Int, id: String = UUID.randomUUID().toString()): File {
        val lease = cache.acquire(id, "result.bin", bytes.toLong())
        lease.output(lease.file.outputStream()).use { it.write(ByteArray(bytes)) }
        lease.complete()
        return lease.file
    }
}
