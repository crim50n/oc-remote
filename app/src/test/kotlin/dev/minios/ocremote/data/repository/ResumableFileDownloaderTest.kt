package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.di.TransferNetworkModule
import dev.minios.ocremote.domain.model.*
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Actual OkHttp/Ktor byte streams and deliberately dropped sockets; no external server prerequisites. */
class ResumableFileDownloaderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = NetworkModule.provideJson()
    private val bytes = ByteArray(512 * 1024 + 73) { (it * 31 + 7).toByte() }

    @Test fun unreadableSpoolDirectoryIsNotTreatedAsAnEmptyCatalogue() {
        val folder = temporary.newFolder()
        val store = ResumableDownloadStore(object : File(folder.path) {
            override fun listFiles(): Array<File>? = null
        }, json)
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IOException::class.java) { store.load() }
        assertTrue(ResumableDownloadStore(folder, json).load().isEmpty())
    }

    @Test fun droppedSocketRestoresCommittedPrefixAndResumesOnlyTheMissingBytes() = runBlocking {
        fixture { endpoint, store, id, source ->
            dropFirst(endpoint, store, id, source)
            val before = requireNotNull(store.get(id))
            assertEquals(PREFIX.toLong(), before.committed)
            assertTrue(before.resumable)
            assertArrayEquals(bytes.copyOf(PREFIX), store.part(id).readBytes())
            val restored = ResumableDownloadStore(store.part(id).parentFile!!, json)
            restored.load()
            assertEquals(PREFIX.toLong(), restored.get(id)!!.committed)
            ResumableFileDownloader(restored).download(id, source) { _, _ -> }
            assertTrue(restored.get(id)!!.complete)
            assertArrayEquals(bytes, restored.part(id).readBytes())
            assertEquals(listOf(null, "bytes=$PREFIX-"), endpoint.requests.map { it["range"] })
            assertEquals(ETAG, endpoint.requests.last()["if-range"])
            assertTrue(endpoint.requests.all { it["accept-encoding"] == "identity" })
            assertEquals(bytes.size.toLong(), endpoint.bytesSent)
        }
    }

    @Test fun staleIfRange200NeverAppendsAndRequiresExplicitRestartFromZero() = runBlocking {
        fixture { endpoint, store, id, source ->
            dropFirst(endpoint, store, id, source)
            endpoint.mode = "stale"
            expectRestart { ResumableFileDownloader(store).download(id, source) { _, _ -> } }
            assertArrayEquals(bytes.copyOf(PREFIX), store.part(id).readBytes())
            assertTrue(store.get(id)!!.restartRequired)
            endpoint.mode = "valid"
            store.restart(id)
            ResumableFileDownloader(store).download(id, source) { _, _ -> }
            assertNull(endpoint.requests.last()["range"])
            assertArrayEquals(bytes, store.part(id).readBytes())
        }
    }

    @Test fun mismatched206StartTotalValidatorOrLengthCannotContaminateThePrefix() = runBlocking {
        for (mode in listOf("wrong-start", "wrong-total", "wrong-validator", "wrong-length")) {
            fixture { endpoint, store, id, source ->
                dropFirst(endpoint, store, id, source)
                endpoint.mode = mode
                expectRestart { ResumableFileDownloader(store).download(id, source) { _, _ -> } }
                assertArrayEquals(mode, bytes.copyOf(PREFIX), store.part(id).readBytes())
                assertTrue(store.get(id)!!.restartRequired)
            }
        }
    }

    @Test fun missingValidatorRequiresRestartWithoutSendingAnUnsafeRange() = runBlocking {
        fixture(noValidator = true) { endpoint, store, id, source ->
            dropFirst(endpoint, store, id, source)
            assertFalse(store.get(id)!!.resumable)
            expectRestart { ResumableFileDownloader(store).download(id, source) { _, _ -> } }
            assertEquals(1, endpoint.requests.size)
            assertArrayEquals(bytes.copyOf(PREFIX), store.part(id).readBytes())
        }
    }

    @Test fun lastModifiedCanValidateResumeWhenEtagIsAbsent() = runBlocking {
        fixture { endpoint, store, id, source ->
            endpoint.mode = "modified-only"
            dropFirst(endpoint, store, id, source)
            assertNull(store.get(id)!!.etag)
            assertTrue(store.get(id)!!.resumable)
            ResumableFileDownloader(store).download(id, source) { _, _ -> }
            assertEquals(MODIFIED, endpoint.requests.last()["if-range"])
            assertArrayEquals(bytes, store.part(id).readBytes())
        }
    }

    @Test fun unknownLengthCloseDelimitedResponseCannotBeMistakenForACompleteSpool() = runBlocking {
        fixture { endpoint, store, id, source ->
            endpoint.mode = "missing-length"
            withTimeout(5000) { expectRestart { ResumableFileDownloader(store).download(id, source) { _, _ -> } } }
            assertFalse(store.get(id)!!.complete)
            assertEquals(0L, store.part(id).length())
        }
    }

    @Test fun interrupted206CommitsItsValidatedSuffixAndNextResumeStartsAtTheAdvancedOffset() = runBlocking {
        fixture { endpoint, store, id, source ->
            dropFirst(endpoint, store, id, source)
            endpoint.mode = "drop-range"
            coroutineScope {
                val attempt = async {
                    try { ResumableFileDownloader(store).download(id, source) { _, _ -> }; fail("Short 206 accepted") }
                    catch (_: IOException) { }
                }
                withTimeout(5000) { while (store.part(id).length() < PREFIX * 2L) delay(10) }
                endpoint.rangeRelease.countDown()
                withTimeout(5000) { attempt.await() }
            }
            assertEquals(PREFIX * 2L, store.get(id)!!.committed)
            assertTrue(store.get(id)!!.resumable)
            endpoint.mode = "valid"
            ResumableFileDownloader(store).download(id, source) { _, _ -> }
            assertEquals(listOf(null, "bytes=$PREFIX-", "bytes=${PREFIX * 2}-"), endpoint.requests.map { it["range"] })
            assertArrayEquals(bytes, store.part(id).readBytes())
            assertEquals(bytes.size.toLong(), endpoint.bytesSent)
        }
    }

    @Test fun exactSize416WithoutValidatorsNeedsAnIndependentValidatedOneByteProbe() = runBlocking {
        fixture { endpoint, store, id, source ->
            seedCompletePrefix(store, id)
            ResumableFileDownloader(store).download(id, source) { _, _ -> }
            assertTrue(store.get(id)!!.complete)
            assertEquals(listOf("bytes=${bytes.size}-", "bytes=0-0"), endpoint.requests.map { it["range"] })
            assertTrue(endpoint.requests.all { it["if-range"] == ETAG })
            assertArrayEquals(bytes, store.part(id).readBytes())
        }
    }

    @Test fun wrong416SizeAndStale416ProbeRequireRestart() = runBlocking {
        for (mode in listOf("wrong-416-size", "stale-probe")) fixture { endpoint, store, id, source ->
            seedCompletePrefix(store, id)
            endpoint.mode = mode
            expectRestart { ResumableFileDownloader(store).download(id, source) { _, _ -> } }
            assertFalse(store.get(id)!!.complete)
            assertArrayEquals(bytes, store.part(id).readBytes())
        }
    }

    @Test fun processRestoreTruncatesUncommittedTailAndStoresNoRawCredentials() {
        val root = temporary.newFolder()
        val store = ResumableDownloadStore(root, json)
        val conn = ServerConnection.from("https://resume.example", "fixture", "private-password")
        val id = UUID.randomUUID().toString()
        store.create(descriptor(id, conn, store).copy(total = bytes.size.toLong(), etag = ETAG, rangeSupported = true))
        store.append(id, bytes, PREFIX); store.checkpoint(id)
        store.append(id, bytes.copyOfRange(PREFIX, PREFIX + 123), 123)
        val restored = ResumableDownloadStore(root, json)
        val record = restored.load().single()
        assertEquals(PREFIX.toLong(), restored.part(id).length())
        assertEquals(PREFIX.toLong(), record.committed)
        assertArrayEquals(bytes.copyOf(PREFIX), restored.part(id).readBytes())
        assertTrue(restored.matches(record, conn))
        assertFalse(restored.matches(record, ServerConnection.from(conn.baseUrl, "fixture", "changed-password")))
        assertFalse(restored.matches(record, ServerConnection.from("https://other.example", "fixture", "private-password")))
        val text = File(root, "$id.json").readText()
        assertFalse(text.contains("private-password")); assertFalse(text.contains(requireNotNull(conn.authHeader)))
        assertEquals("/project", record.directory)
        assertEquals("file.bin", record.path)
        assertEquals("content://fixture/fresh", record.destination)
    }

    @Test fun sameProcessResumeAlsoTruncatesBytesBeyondTheLastSuccessfulCheckpoint() = runBlocking {
        fixture { endpoint, store, id, source ->
            store.save(store.get(id)!!.copy(total = bytes.size.toLong(), etag = ETAG, rangeSupported = true))
            store.append(id, bytes, PREFIX); store.checkpoint(id)
            store.append(id, bytes.copyOfRange(PREFIX, PREFIX + 123), 123)
            ResumableFileDownloader(store).download(id, source) { _, _ -> }
            assertEquals("bytes=$PREFIX-", endpoint.requests.single()["range"])
            assertArrayEquals(bytes, store.part(id).readBytes())
            assertTrue(store.get(id)!!.complete)
        }
    }

    @Test fun aMissingCommittedPrefixRequiresRestartBeforeAnyNetworkRequest() = runBlocking {
        fixture { endpoint, store, id, source ->
            store.save(store.get(id)!!.copy(total = bytes.size.toLong(), etag = ETAG, rangeSupported = true))
            store.append(id, bytes, PREFIX); store.checkpoint(id)
            java.io.RandomAccessFile(store.part(id), "rw").use { it.setLength(PREFIX - 1L) }
            expectRestart { ResumableFileDownloader(store).download(id, source) { _, _ -> } }
            assertTrue(store.get(id)!!.restartRequired)
            assertTrue(endpoint.requests.isEmpty())
            store.restart(id)
            assertEquals(0L, store.part(id).length())
            assertFalse(store.get(id)!!.restartRequired)
        }
    }

    @Test fun capacityAndCancelOnlyRemoveOwnedTransferFiles() {
        val root = temporary.newFolder()
        val unrelated = File(root, "unrelated.txt").apply { writeText("keep") }
        val store = ResumableDownloadStore(root, json, maxRecords = 1, maxFileBytes = 32, maxPoolBytes = 32, freeReserveBytes = 0)
        val conn = ServerConnection.from("https://fixture.example")
        val id = UUID.randomUUID().toString()
        store.create(descriptor(id, conn, store))
        store.append(id, byteArrayOf(1, 2), 2); store.checkpoint(id)
        try { store.create(descriptor(UUID.randomUUID().toString(), conn, store)); fail("Evicted paused data") }
        catch (_: TransferStorageLimit) { }
        try { store.append(id, ByteArray(33), 33); fail("Exceeded pool") }
        catch (_: TransferStorageLimit) { }
        store.delete(id)
        assertFalse(store.part(id).exists()); assertFalse(File(root, "$id.json").exists())
        assertEquals("keep", unrelated.readText())
    }

    @Test fun totalPartialStorageIsBoundedAndCancelReleasesCapacityWithoutEviction() {
        val store = ResumableDownloadStore(temporary.newFolder(), json, maxRecords = 2,
            maxFileBytes = 64, maxPoolBytes = 4, freeReserveBytes = 0)
        val conn = ServerConnection.from("https://fixture.example")
        val a = UUID.randomUUID().toString(); val b = UUID.randomUUID().toString()
        store.create(descriptor(a, conn, store)); store.create(descriptor(b, conn, store))
        store.append(a, byteArrayOf(1, 2, 3), 3); store.checkpoint(a)
        try { store.append(b, byteArrayOf(4, 5), 2); fail("Exceeded total partial storage") }
        catch (_: TransferStorageLimit) { }
        assertArrayEquals(byteArrayOf(1, 2, 3), store.part(a).readBytes())
        store.delete(a)
        store.append(b, byteArrayOf(4, 5), 2); store.checkpoint(b)
        assertArrayEquals(byteArrayOf(4, 5), store.part(b).readBytes())
    }

    @Test fun pausedQueueRetainsPrefixButCancelDeletesItAndRestoreNeverStartsNetwork() = runBlocking {
        fixture { endpoint, store, id, source ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var starts = 0
            val gate = object : TransferForeground {
                override fun start(id: String) { starts++ }
                override suspend fun awaitReady(id: String) = Unit
                override fun finished(id: String) = Unit
            }
            lateinit var queue: GlobalTransferQueue<String>
            queue = GlobalTransferQueue(scope, gate, execute = { key: String, progress ->
                ResumableFileDownloader(store) { queue.refresh(key) }.download(key, source, progress); TransferResult()
            }, renew = { key, _ -> key }, onError = {}, recovery = { key ->
                store.get(key)?.let { TransferRecovery(true, it.committed, it.total, it.resumable,
                    it.rangeSupported && it.validator != null && !it.complete) }
                    ?: TransferRecovery()
            }, settled = { key, stop ->
                if (stop == TransferStop.CANCEL) store.delete(key)
                else if (stop == TransferStop.PAUSE) store.get(key)?.let { store.save(it.copy(stage = SpoolStage.PAUSED)) }
            })
            try {
                queue.restore(id, "route", FileTransfer("file.bin", TransferKind.DOWNLOAD), id, paused = true)
                assertEquals(0, starts); assertTrue(endpoint.requests.isEmpty())
                assertTrue(queue.relaunch(id, id, resetBytes = false))
                assertFalse(queue.relaunch(id, id, resetBytes = false))
                withTimeout(5000) { while (store.part(id).length() < PREFIX) delay(10) }
                assertTrue(queue.pause(id))
                val paused = withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.PAUSED } }.single()
                assertEquals(PREFIX.toLong(), paused.file.bytes)
                assertTrue(paused.canResume)
                assertTrue(store.part(id).isFile)
                queue.cancel(id)
                withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.CANCELED } }
                assertFalse(store.part(id).exists()); assertNull(store.get(id))
                assertEquals(1, starts)
            } finally { endpoint.release.countDown(); scope.cancel() }
        }
    }

    private fun seedCompletePrefix(store: ResumableDownloadStore, id: String) {
        store.save(store.get(id)!!.copy(total = bytes.size.toLong(), etag = ETAG, rangeSupported = true))
        store.append(id, bytes, bytes.size); store.checkpoint(id)
    }

    private suspend fun dropFirst(endpoint: Endpoint, store: ResumableDownloadStore, id: String, source: RawRangeSource) = coroutineScope {
        val job = async {
            try { ResumableFileDownloader(store).download(id, source) { _, _ -> }; fail("Dropped socket was accepted") }
            catch (_: IOException) { }
        }
        withTimeout(5000) { while (store.part(id).length() < PREFIX) delay(10) }
        endpoint.release.countDown()
        withTimeout(5000) { job.await() }
    }

    private suspend fun expectRestart(action: suspend () -> Unit) {
        try { action(); fail("Unsafe resume was accepted") } catch (_: TransferRestartRequired) { }
    }

    private fun descriptor(id: String, conn: ServerConnection, store: ResumableDownloadStore) = DownloadDescriptor(
        id = id, ownerId = "route", serverId = "saved-server", exactUrl = conn.baseUrl,
        configurationFingerprint = store.fingerprint(conn), savedServer = true, directory = "/project",
        workspaceId = null, path = "file.bin", name = "file.bin", destination = "content://fixture/fresh", mime = "application/octet-stream")

    private suspend fun fixture(noValidator: Boolean = false,
        test: suspend (Endpoint, ResumableDownloadStore, String, RawRangeSource) -> Unit) {
        Endpoint(bytes, noValidator).use { endpoint ->
            val client = TransferNetworkModule.provideTransferHttpClient()
            try {
                val conn = ServerConnection.from(endpoint.url)
                val api = V2RawFileRanges(client, json)
                val source = object : RawRangeSource {
                    override suspend fun read(offset: Long?, validator: String?, end: Long?,
                        consume: suspend (RawFileResponse, ByteReadChannel) -> Unit) =
                        api.read(conn, "file.bin", "/project", offset, validator, end, consume)
                }
                val store = ResumableDownloadStore(temporary.newFolder(), json)
                val id = UUID.randomUUID().toString()
                store.create(descriptor(id, conn, store))
                withTimeout(10_000) { test(endpoint, store, id, source) }
            } finally { endpoint.release.countDown(); client.close() }
        }
    }

    private class Endpoint(val bytes: ByteArray, val noValidator: Boolean) : Closeable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}"
        val release = CountDownLatch(1)
        val rangeRelease = CountDownLatch(1)
        val requests = CopyOnWriteArrayList<Map<String, String>>()
        @Volatile var mode = "valid"
        @Volatile var bytesSent = 0L
        @Volatile private var closed = false
        private val failure = AtomicReference<Throwable?>()
        private val workers = Executors.newCachedThreadPool()
        init { workers.execute {
            while (!closed) try {
                val socket = server.accept()
                workers.execute { socket.use { try { serve(it) }
                    catch (_: IOException) { /* client rejects/cancels */ }
                    catch (e: Throwable) { if (!closed) failure.compareAndSet(null, e) }
                } }
            } catch (e: IOException) { if (!closed) throw e }
        } }

        private fun serve(socket: Socket) {
            socket.soTimeout = 10_000
            val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
            check(input.readLine() == "GET /api/fs/read/file.bin HTTP/1.1")
            val headers = buildMap {
                while (true) {
                    val line = input.readLine() ?: error("Missing headers")
                    if (line.isEmpty()) break
                    put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                }
            }
            requests += headers
            check(OWNED_STREAM_OWNER_HEADER.lowercase() !in headers) { "Local stream ownership marker reached the wire" }
            check(headers["x-opencode-directory"] == "/project")
            val start = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toInt()
            val probe = headers["range"] == "bytes=0-0"
            val status = when {
                start != null && start >= bytes.size -> 416
                start == null || mode == "stale" || (probe && mode == "stale-probe") -> 200
                else -> 206
            }
            val begin = if (status == 206) requireNotNull(start) else 0
            val payload = if (probe && status == 206) bytes.copyOfRange(0, 1) else bytes.copyOfRange(begin, bytes.size)
            val output = socket.getOutputStream()
            val response = buildString {
                append("HTTP/1.1 $status Fixture\r\nConnection: close\r\nAccept-Ranges: bytes\r\n")
                if (status != 416 && !noValidator) {
                    if (mode == "modified-only") append("Last-Modified: $MODIFIED\r\n")
                    else append("ETag: ${if (mode == "wrong-validator" || mode == "stale") "W/\"changed\"" else ETAG}\r\n")
                }
                if (status == 416) {
                    append("Content-Range: bytes */${bytes.size + if (mode == "wrong-416-size") 1 else 0}\r\nContent-Length: 0\r\n")
                } else {
                    append("Content-Type: application/octet-stream\r\n")
                    if (mode != "missing-length") append("Content-Length: ${payload.size + if (mode == "wrong-length") 1 else 0}\r\n")
                    if (status == 206) append("Content-Range: bytes ${begin + if (mode == "wrong-start") 1 else 0}-${if (probe) 0 else bytes.lastIndex}/${bytes.size + if (mode == "wrong-total") 1 else 0}\r\n")
                }
                append("\r\n")
            }
            output.write(response.toByteArray(Charsets.US_ASCII)); output.flush()
            if (status == 416) return
            if (mode == "drop-range" && start != null && !probe) {
                output.write(payload, 0, PREFIX); bytesSent += PREFIX; output.flush()
                check(rangeRelease.await(10, TimeUnit.SECONDS)); return
            }
            if (start == null && requests.size == 1) {
                output.write(bytes, 0, PREFIX); bytesSent += PREFIX; output.flush()
                check(release.await(10, TimeUnit.SECONDS))
            } else { output.write(payload); bytesSent += payload.size; output.flush() }
        }
        override fun close() {
            closed = true; release.countDown(); rangeRelease.countDown(); server.close(); workers.shutdownNow()
            check(workers.awaitTermination(5, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Raw range fixture failed", it) }
        }
    }
    private companion object {
        const val PREFIX = 128 * 1024
        const val ETAG = "W/\"80049-123456789\""
        const val MODIFIED = "Fri, 13 Nov 2026 12:00:00 GMT"
    }
}
