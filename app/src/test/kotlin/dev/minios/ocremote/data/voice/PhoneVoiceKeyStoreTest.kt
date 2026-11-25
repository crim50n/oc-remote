package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.coroutines.CoroutineContext

/** Real JVM AES-GCM/file fixtures; NOT Android Keystore, backup/restore or device tests. */
class PhoneVoiceKeyStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Keys : PhoneVoiceEncryptionKey {
        var key: SecretKey? = null
        var creates = 0
        var createRequests = 0
        var readRequests = 0
        var deletes = 0
        var fail = false
        var afterDelete: () -> Unit = {}
        override fun get(create: Boolean): SecretKey? {
            if (fail) error("sk_PHONE_SECRET should never escape")
            if (create) createRequests++ else readRequests++
            if (key == null && create) {
                creates++
                key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
            return key
        }
        override fun hasEntry(): Boolean = key != null

        override fun delete() {
            key = null
            deletes++
            afterDelete()
        }
    }

    /** Two independently stepped queues make the IO -> caller return boundary deterministic. */
    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()
        val size get() = tasks.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.addLast(block) }
        fun runNext() {
            check(tasks.isNotEmpty()) { "Expected a scheduled fixture continuation" }
            tasks.removeFirst().run()
        }
        fun runAll() {
            var remaining = 100
            while (tasks.isNotEmpty()) {
                check(remaining-- > 0) { "Fixture continuations did not settle" }
                runNext()
            }
        }
    }

    private class ReturnBoundary : AutoCloseable {
        val caller = QueuedDispatcher()
        val io = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + caller)
        fun finishIo() {
            caller.runNext() // Caller enters withContext and dispatches IO.
            io.runNext() // IO finishes; the caller's return is still queued.
            assertEquals(1, caller.size)
        }
        override fun close() {
            scope.cancel()
            io.runAll()
            caller.runAll()
        }
    }

    private fun assertClosed(key: PhoneVoiceKey) {
        try { key.authorization(); fail("Undelivered key must be closed") }
        catch (error: PhoneVoiceKeyFailure) { assertEquals(PhoneVoiceKeyFailure.Reason.CLOSED, error.reason) }
    }

    private fun root() = temporary.newFolder("no_backup")

    @Test fun audioConfigurationTracksSeparateWriterWithoutLoadingKeyMaterial(): Unit = runBlocking {
        withTimeout(5000) {
            val directory = root()
            val audioKeys = Keys()
            val audioWriter = PhoneVoiceKeyStore(directory, audioKeys)
            val audioObserver = PhoneVoiceKeyStore(directory, audioKeys)
            val values = Channel<Boolean>()
            val observation = launch { audioObserver.savedAudioKeyConfigured.collect { values.send(it) } }
            try {
                assertFalse(values.receive())
                val reasoning = PhoneVoiceKeyStore(directory, Keys(), namespace = "voice-reasoning-credentials")
                PhoneVoiceKey.fromUserInput("REASONING_ONLY".toCharArray()).use { reasoning.save(it) }
                assertFalse(audioObserver.savedAudioKeyConfigured.first())

                PhoneVoiceKey.fromUserInput("AUDIO_ONLY".toCharArray()).use { audioWriter.save(it) }
                assertTrue(values.receive())
                assertTrue(PhoneVoiceKeyStore(directory, audioKeys).savedAudioKeyConfigured.first())
                audioWriter.delete()
                assertFalse(values.receive())
                assertEquals(0, audioKeys.readRequests)
            } finally {
                observation.cancelAndJoin()
            }
        }
    }

    @Test fun reasoningAndAudioCiphertextAndRevocationAreIndependent(): Unit = runBlocking {
        val directory = root()
        val audioKeys = Keys()
        val reasoningKeys = Keys()
        val audio = PhoneVoiceKeyStore(directory, audioKeys)
        val reasoning = PhoneVoiceKeyStore(directory, reasoningKeys, namespace = "voice-reasoning-credentials")
        PhoneVoiceKey.fromUserInput("AUDIO_ONLY".toCharArray()).use { audio.save(it) }
        assertSame(PhoneVoiceKeyRead.Missing, reasoning.read())
        PhoneVoiceKey.fromUserInput("REASONING_ONLY".toCharArray()).use { reasoning.save(it) }
        reasoning.delete()
        assertSame(PhoneVoiceKeyRead.Missing, reasoning.read())
        val retained = audio.read() as PhoneVoiceKeyRead.Available
        retained.key.use { assertEquals("Bearer AUDIO_ONLY", it.authorization()) }
        assertEquals(0, audioKeys.deletes)
        assertEquals(1, reasoningKeys.deletes)
        assertFalse(File(directory, "voice-credentials/openai-key.bin").readText().contains("AUDIO_ONLY"))
    }
    private fun saved(root: File) = File(root, "voice-credentials/openai-key.bin")
    private fun pending(root: File) = File(root, "voice-credentials/openai-key.pending")

    @Test fun readingMissingDoesNotCreateFilesOrKeyAndManualEntryIsNotSavedImplicitly() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        assertSame(PhoneVoiceKeyRead.Missing, store.read())
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use {
            assertTrue(root.listFiles()!!.isEmpty())
            assertSame(PhoneVoiceKeyRead.Missing, store.read())
        }
        assertEquals(0, keys.creates)
    }

    @Test fun explicitSaveEncryptsOnlyUnderNoBackupAndRestoresUsingSameEncryptionKey() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { store.save(it) }
        assertEquals(listOf("voice-credentials/openai-key.bin"),
            root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.toList())
        assertFalse(saved(root).readBytes().toString(Charsets.ISO_8859_1).contains("PHONE_SECRET"))
        assertFalse(pending(root).exists())
        val restored = PhoneVoiceKeyStore(root, keys).read() as PhoneVoiceKeyRead.Available
        assertEquals("PhoneVoiceKeyRead.Available(redacted)", restored.toString())
        restored.key.use { assertEquals("Bearer sk_PHONE_SECRET", it.authorization()) }
        assertEquals(1, keys.creates)
    }

    @Test fun replaceUsesFreshIvAndDeleteRemovesBothCiphertextAndDedicatedKey() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_FIRST_SECRET".toCharArray()).use { store.save(it) }
        val first = saved(root).readBytes()
        PhoneVoiceKey.fromUserInput("sk_SECOND_SECRET".toCharArray()).use { key ->
            store.save(key)
            val second = saved(root).readBytes()
            store.save(key)
            assertFalse(second.contentEquals(saved(root).readBytes()))
        }
        assertFalse(first.contentEquals(saved(root).readBytes()))
        (store.read() as PhoneVoiceKeyRead.Available).key.use {
            assertEquals("Bearer sk_SECOND_SECRET", it.authorization())
        }
        pending(root).writeBytes(first)
        store.delete()
        store.delete() // Idempotent.
        assertFalse(saved(root).exists())
        assertFalse(pending(root).exists())
        assertNull(keys.key)
        assertSame(PhoneVoiceKeyRead.Missing, store.read())
    }

    @Test fun corruptCiphertextIsRetainedAndExplicitReplaceOrDeleteRecovers() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { store.save(it) }
        val bytes = saved(root).readBytes().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        saved(root).writeBytes(bytes)
        assertSame(PhoneVoiceKeyRead.Corrupt, store.read())
        assertArrayEquals(bytes, saved(root).readBytes())
        PhoneVoiceKey.fromUserInput("sk_REPLACED".toCharArray()).use { store.save(it) }
        (store.read() as PhoneVoiceKeyRead.Available).key.use { assertEquals("Bearer sk_REPLACED", it.authorization()) }
        saved(root).writeText("not-ciphertext")
        assertSame(PhoneVoiceKeyRead.Corrupt, store.read())
        store.delete()
        assertSame(PhoneVoiceKeyRead.Missing, store.read())
    }

    @Test fun missingOrWrongKeystoreKeyFailsClosedWithoutCreatingOrImportingAKey() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { store.save(it) }
        val original = keys.key
        keys.key = null
        assertSame(PhoneVoiceKeyRead.Corrupt, store.read())
        assertNull(keys.key)
        assertEquals(1, keys.creates)
        keys.get(create = true)
        assertSame(PhoneVoiceKeyRead.Corrupt, store.read())
        keys.key = original
        (store.read() as PhoneVoiceKeyRead.Available).key.close()
    }

    @Test fun truncatedOversizeAndUnsupportedVersionFilesAreRejected() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { store.save(it) }
        val original = saved(root).readBytes()
        for (bytes in listOf(original.copyOf(15), ByteArray(20_000),
            original.copyOf().also { it[4] = 2 })) {
            saved(root).writeBytes(bytes)
            assertSame(PhoneVoiceKeyRead.Corrupt, store.read())
        }
    }

    @Test fun interruptedUnacknowledgedSaveIsNeverRecoveredFromStaging() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { store.save(it) }
        Files.move(saved(root).toPath(), pending(root).toPath())
        assertSame(PhoneVoiceKeyRead.Missing, store.read())
        assertTrue(pending(root).exists())
        store.delete()
        assertFalse(pending(root).exists())
    }

    @Test fun failedReplacePreservesPreviousCiphertextAndDoesNotExposeKeystoreError() = runBlocking {
        val root = root()
        val keys = Keys()
        val store = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { store.save(it) }
        val original = saved(root).readBytes()
        keys.fail = true
        PhoneVoiceKey.fromUserInput("sk_REPLACED".toCharArray()).use { key ->
            try { store.save(key); fail() }
            catch (error: PhoneVoiceKeyFailure) {
                assertEquals(PhoneVoiceKeyFailure.Reason.STORAGE, error.reason)
                assertNull(error.cause)
                assertFalse(error.stackTraceToString().contains("PHONE_SECRET"))
            }
        }
        assertArrayEquals(original, saved(root).readBytes())
        assertFalse(pending(root).exists())
        keys.fail = false
        (store.read() as PhoneVoiceKeyRead.Available).key.use { assertEquals("Bearer sk_PHONE_SECRET", it.authorization()) }
    }

    @Test fun cancellationAtDispatcherReturnClosesProducedKeyWithoutDeliveringIt() = runBlocking {
        val root = root()
        val keys = Keys()
        val originalStore = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { originalStore.save(it) }
        var produced: PhoneVoiceKey? = null
        var delivered = false
        ReturnBoundary().use { boundary ->
            val store = PhoneVoiceKeyStore(root, keys, ioDispatcher = boundary.io,
                hooks = object : PhoneVoiceKeyStoreHooks {
                    override fun readProduced(key: PhoneVoiceKey) { produced = key }
                })
            val read = boundary.scope.async { store.read().also { delivered = true } }
            boundary.finishIo()
            assertEquals("Bearer sk_PHONE_SECRET", requireNotNull(produced).authorization())
            assertFalse(delivered)
            read.cancel() // Cancel only after Available has been produced and IO has completed.
            boundary.caller.runAll()
            assertTrue(read.isCancelled)
            assertFalse(delivered)
            assertClosed(requireNotNull(produced))
        }
        // Cancelling a local read neither deletes the stored credential nor closes future readers.
        (originalStore.read() as PhoneVoiceKeyRead.Available).key.use {
            assertEquals("Bearer sk_PHONE_SECRET", it.authorization())
        }
    }

    @Test fun successfulDispatcherReturnTransfersOpenKeyToCallerUntilCallerClosesIt() = runBlocking {
        val root = root()
        val keys = Keys()
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { PhoneVoiceKeyStore(root, keys).save(it) }
        var produced: PhoneVoiceKey? = null
        ReturnBoundary().use { boundary ->
            val store = PhoneVoiceKeyStore(root, keys, ioDispatcher = boundary.io,
                hooks = object : PhoneVoiceKeyStoreHooks {
                    override fun readProduced(key: PhoneVoiceKey) { produced = key }
                })
            val read = boundary.scope.async { store.read() }
            boundary.finishIo()
            boundary.caller.runAll()
            val available = read.await() as PhoneVoiceKeyRead.Available
            assertSame(produced, available.key)
            available.key.use { assertEquals("Bearer sk_PHONE_SECRET", it.authorization()) }
            assertClosed(available.key)
        }
    }

    @Test fun exceptionalReadExitAlsoClosesAnyProducedButUndeliveredKey() = runBlocking {
        val root = root()
        val keys = Keys()
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { PhoneVoiceKeyStore(root, keys).save(it) }
        var produced: PhoneVoiceKey? = null
        val store = PhoneVoiceKeyStore(root, keys, hooks = object : PhoneVoiceKeyStoreHooks {
            override fun readProduced(key: PhoneVoiceKey) {
                produced = key
                error("Fixture failure after key production")
            }
        })
        assertSame(PhoneVoiceKeyRead.Corrupt, store.read())
        assertClosed(requireNotNull(produced))
    }

    @Test fun cancellationBeforeSaveCommitPreservesPreviousCiphertextAndCleansStaging() = runBlocking {
        val root = root()
        val keys = Keys()
        val originalStore = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_ORIGINAL".toCharArray()).use { originalStore.save(it) }
        val original = saved(root).readBytes()
        ReturnBoundary().use { boundary ->
            lateinit var save: Deferred<Unit>
            val store = PhoneVoiceKeyStore(root, keys, ioDispatcher = boundary.io,
                hooks = object : PhoneVoiceKeyStoreHooks {
                    override fun beforeSaveCommit() {
                        assertTrue(pending(root).exists())
                        assertArrayEquals(original, saved(root).readBytes())
                        save.cancel()
                    }
                })
            PhoneVoiceKey.fromUserInput("sk_REPLACED".toCharArray()).use { key ->
                save = boundary.scope.async { store.save(key) }
                boundary.finishIo()
                boundary.caller.runAll()
                assertTrue(save.isCancelled)
            }
        }
        assertArrayEquals(original, saved(root).readBytes())
        assertFalse(pending(root).exists())
        (originalStore.read() as PhoneVoiceKeyRead.Available).key.use {
            assertEquals("Bearer sk_ORIGINAL", it.authorization())
        }
    }

    @Test fun cancellationAfterSaveCommitDoesNotRollBackInstalledReplacement() = runBlocking {
        val root = root()
        val keys = Keys()
        val originalStore = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_ORIGINAL".toCharArray()).use { originalStore.save(it) }
        ReturnBoundary().use { boundary ->
            val store = PhoneVoiceKeyStore(root, keys, ioDispatcher = boundary.io)
            PhoneVoiceKey.fromUserInput("sk_REPLACED".toCharArray()).use { key ->
                val save = boundary.scope.async { store.save(key) }
                boundary.finishIo() // Atomic move has completed, but Save has not returned to caller.
                assertFalse(pending(root).exists())
                save.cancel()
                boundary.caller.runAll()
                assertTrue(save.isCancelled)
            }
        }
        (originalStore.read() as PhoneVoiceKeyRead.Available).key.use {
            assertEquals("Bearer sk_REPLACED", it.authorization())
        }
    }

    @Test fun cancellationBeforeDeleteCommitLeavesAliasAndCiphertextUnchanged() = runBlocking {
        val root = root()
        val keys = Keys()
        PhoneVoiceKey.fromUserInput("sk_ORIGINAL".toCharArray()).use { PhoneVoiceKeyStore(root, keys).save(it) }
        val original = saved(root).readBytes()
        val alias = keys.key
        pending(root).writeBytes(original)
        ReturnBoundary().use { boundary ->
            lateinit var delete: Deferred<Unit>
            val store = PhoneVoiceKeyStore(root, keys, ioDispatcher = boundary.io,
                hooks = object : PhoneVoiceKeyStoreHooks {
                    override fun beforeDeleteCommit() { delete.cancel() }
                })
            delete = boundary.scope.async { store.delete() }
            boundary.finishIo()
            boundary.caller.runAll()
            assertTrue(delete.isCancelled)
        }
        assertEquals(0, keys.deletes)
        assertSame(alias, keys.key)
        assertArrayEquals(original, saved(root).readBytes())
        assertArrayEquals(original, pending(root).readBytes())
    }

    @Test fun cancellationDuringAliasRevocationStillFinishesCommittedDeleteCleanup() = runBlocking {
        val root = root()
        val keys = Keys()
        val originalStore = PhoneVoiceKeyStore(root, keys)
        PhoneVoiceKey.fromUserInput("sk_ORIGINAL".toCharArray()).use { originalStore.save(it) }
        pending(root).writeBytes(saved(root).readBytes())
        ReturnBoundary().use { boundary ->
            lateinit var delete: Deferred<Unit>
            keys.afterDelete = { delete.cancel() }
            val store = PhoneVoiceKeyStore(root, keys, ioDispatcher = boundary.io)
            delete = boundary.scope.async { store.delete() }
            boundary.finishIo()
            boundary.caller.runAll()
            assertTrue(delete.isCancelled)
        }
        keys.afterDelete = {}
        assertEquals(1, keys.deletes)
        assertNull(keys.key)
        assertFalse(saved(root).exists())
        assertFalse(pending(root).exists())
        assertSame(PhoneVoiceKeyRead.Missing, originalStore.read())
        // The committed operation is settled: its cancellation cannot later remove a new save.
        PhoneVoiceKey.fromUserInput("sk_LATER".toCharArray()).use { originalStore.save(it) }
        (originalStore.read() as PhoneVoiceKeyRead.Available).key.use {
            assertEquals("Bearer sk_LATER", it.authorization())
        }
    }

    @Test fun cancelledSaveQueuedBehindHeldLockCannotResurrectACompetingDelete() = runBlocking {
        val root = root()
        val keys = Keys()
        val lock = Any()
        val readyToAcquire = CountDownLatch(1)
        val immediate = PhoneVoiceKeyStore(root, keys, ioDispatcher = Dispatchers.Unconfined, storeLock = lock)
        val queuedStore = PhoneVoiceKeyStore(root, keys, storeLock = lock,
            hooks = object : PhoneVoiceKeyStoreHooks {
                override fun beforeLock(operation: PhoneVoiceKeyStoreOperation) {
                    if (operation == PhoneVoiceKeyStoreOperation.SAVE) readyToAcquire.countDown()
                }
            })
        PhoneVoiceKey.fromUserInput("sk_ORIGINAL".toCharArray()).use { immediate.save(it) }
        PhoneVoiceKey.fromUserInput("sk_CANCELLED".toCharArray()).use { key ->
            lateinit var queued: Deferred<Unit>
            synchronized(lock) {
                queued = async(Dispatchers.Default) { queuedStore.save(key) }
                assertTrue("Save must enter its IO block while the lock is held",
                    readyToAcquire.await(5, TimeUnit.SECONDS))
                queued.cancel()
                // Reentrant on this owning thread: Delete wins before the cancelled Save can enter.
                runBlocking { immediate.delete() }
            }
            withTimeout(5000) { queued.join() }
            assertTrue(queued.isCancelled)
        }
        assertEquals(1, keys.createRequests) // No alias access or preparation by the cancelled queued Save.
        assertEquals(1, keys.deletes)
        assertNull(keys.key)
        assertFalse(saved(root).exists())
        assertFalse(pending(root).exists())
        assertSame(PhoneVoiceKeyRead.Missing, immediate.read())
    }

    @Test fun cancelledDeleteQueuedBehindHeldLockCannotRemoveACompetingReplacement() = runBlocking {
        val root = root()
        val keys = Keys()
        val lock = Any()
        val readyToAcquire = CountDownLatch(1)
        val immediate = PhoneVoiceKeyStore(root, keys, ioDispatcher = Dispatchers.Unconfined, storeLock = lock)
        val queuedStore = PhoneVoiceKeyStore(root, keys, storeLock = lock,
            hooks = object : PhoneVoiceKeyStoreHooks {
                override fun beforeLock(operation: PhoneVoiceKeyStoreOperation) {
                    if (operation == PhoneVoiceKeyStoreOperation.DELETE) readyToAcquire.countDown()
                }
            })
        PhoneVoiceKey.fromUserInput("sk_ORIGINAL".toCharArray()).use { immediate.save(it) }
        PhoneVoiceKey.fromUserInput("sk_LATER".toCharArray()).use { replacement ->
            lateinit var queued: Deferred<Unit>
            synchronized(lock) {
                queued = async(Dispatchers.Default) { queuedStore.delete() }
                assertTrue("Delete must enter its IO block while the lock is held",
                    readyToAcquire.await(5, TimeUnit.SECONDS))
                queued.cancel()
                // Replacement commits before the cancelled Delete can enter the monitor.
                runBlocking { immediate.save(replacement) }
            }
            withTimeout(5000) { queued.join() }
            assertTrue(queued.isCancelled)
        }
        assertEquals(0, keys.deletes)
        assertNotNull(keys.key)
        assertFalse(pending(root).exists())
        (immediate.read() as PhoneVoiceKeyRead.Available).key.use {
            assertEquals("Bearer sk_LATER", it.authorization())
        }
    }

    @Test fun symlinkBoundaryNeverReadsOrOverwritesOutsideNoBackupDirectory() = runBlocking {
        val root = root()
        val outside = temporary.newFolder("outside")
        val sentinel = File(outside, "openai-key.bin").apply { writeText("OUTSIDE_SENTINEL") }
        Files.createSymbolicLink(File(root, "voice-credentials").toPath(), outside.toPath())
        val store = PhoneVoiceKeyStore(root, Keys())
        assertSame(PhoneVoiceKeyRead.Corrupt, store.read())
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use {
            try { store.save(it); fail() } catch (_: PhoneVoiceKeyFailure) { }
        }
        try { store.delete(); fail() } catch (_: PhoneVoiceKeyFailure) { }
        assertEquals("OUTSIDE_SENTINEL", sentinel.readText())
    }
}
