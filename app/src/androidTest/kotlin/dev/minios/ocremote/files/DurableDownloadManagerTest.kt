package dev.minios.ocremote.files

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.di.TransferNetworkModule
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.TransferFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** New store/manager instances model process restoration. Real SAF-like URIs and real streamed HTTP.
 * The foreground gate is explicit fixture code; FileTransferServiceLifecycleTest covers the OS service. */
@RunWith(AndroidJUnit4::class)
class DurableDownloadManagerTest {
    @Test fun restoreIsPausedAndExplicitResumePreservesPrefixWithoutDuplicateRequests() = runBlocking {
        fixture { f ->
            val first = f.manager()
            val id = f.start(first)
            f.awaitPrefix(id)
            assertTrue(first.pause(id))
            val paused = withTimeout(TIMEOUT) { first.transfers.first { it.single().status == GlobalTransferStatus.PAUSED } }.single()
            assertTrue(paused.canResume)
            assertEquals(ResumeHttpEndpoint.PREFIX.toLong(), paused.durableBytes)
            assertEquals("The SAF target must remain untouched during network download", 0L, f.initial.length())
            f.dispose(first)

            val requestsBeforeRestore = f.endpoint.allPaths.size
            val restored = f.manager()
            withTimeout(TIMEOUT) { restored.isRestoring.first { !it } }
            val item = restored.transfers.value.single()
            assertEquals(id, item.id)
            assertEquals(GlobalTransferStatus.PAUSED, item.status)
            assertEquals(requestsBeforeRestore, f.endpoint.allPaths.size)
            assertTrue(item.requiresDestination) // This fixture URI is temporary, not a persisted SAF grant.
            assertFalse(restored.resume(id))
            val destination = f.output("restored.bin")
            assertTrue(restored.resume(id, f.uri(destination)))
            assertFalse(restored.resume(id, f.uri(destination)))
            val done = withTimeout(TIMEOUT) { restored.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED } }.single()
            assertArrayEquals(f.endpoint.payload, destination.readBytes())
            assertEquals(f.endpoint.payload.size.toLong(), done.file.bytes)
            assertEquals(listOf(null, "bytes=${ResumeHttpEndpoint.PREFIX}-"), f.endpoint.ranges.toList())
            assertFalse(File(f.spoolRoot, "$id.part").exists())
            assertFalse(File(f.spoolRoot, "$id.json").exists())
        }
    }

    @Test fun reconfiguredSavedServerCannotReceiveRestoredResumeTraffic() = runBlocking {
        fixture { f ->
            val original = f.manager()
            val id = f.start(original)
            f.awaitPrefix(id); assertTrue(original.pause(id))
            withTimeout(TIMEOUT) { original.transfers.first { it.single().status == GlobalTransferStatus.PAUSED } }
            f.dispose(original)
            ResumeHttpEndpoint().use { other ->
                f.configure(f.server.copy(url = other.url, password = "changed-fixture-secret"))
                val restored = f.manager()
                withTimeout(TIMEOUT) { restored.isRestoring.first { !it } }
                val before = f.endpoint.allPaths.size
                assertTrue(restored.resume(id, f.uri(f.output("blocked.bin"))))
                val rejected = withTimeout(TIMEOUT) { restored.transfers.first {
                    it.single().failure == TransferFailure.CONNECTION_CHANGED && !it.single().active
                } }.single()
                assertTrue(rejected.canResume)
                assertEquals(before, f.endpoint.allPaths.size)
                assertTrue(other.allPaths.isEmpty())
                assertEquals(ResumeHttpEndpoint.PREFIX.toLong(), File(f.spoolRoot, "$id.part").length())
                val descriptor = File(f.spoolRoot, "$id.json").readText()
                assertFalse(descriptor.contains("changed-fixture-secret"))
            }
        }
    }

    @Test fun failedFinalCopyKeepsCompleteSpoolAndSavesLocallyWithoutASecondGet() = runBlocking {
        fixture { f ->
            f.endpoint.dropFirst = false
            f.initial.writeText("user-owned document; never overwrite")
            val manager = f.manager()
            val id = f.start(manager)
            val failed = withTimeout(TIMEOUT) { manager.transfers.first {
                it.single().failure == TransferFailure.DESTINATION_REQUIRED && !it.single().active
            } }.single()
            assertTrue(failed.localComplete); assertTrue(failed.canResume); assertTrue(failed.requiresDestination)
            assertEquals("user-owned document; never overwrite", f.initial.readText())
            assertEquals(1, f.endpoint.ranges.size)
            // Even loss of the original server/configuration cannot require a network re-download.
            f.configure(f.server.copy(url = "http://127.0.0.1:1", password = "new-secret"))
            val replacement = f.output("fresh.bin")
            assertTrue(manager.resume(id, f.uri(replacement)))
            withTimeout(TIMEOUT) { manager.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED } }
            assertArrayEquals(f.endpoint.payload, replacement.readBytes())
            assertEquals(1, f.endpoint.ranges.size)
            assertEquals("user-owned document; never overwrite", f.initial.readText())
        }
    }

    @Test fun cancelPausedTransferDeletesDurableStateAndDoesNotResurrectOnRestore() = runBlocking {
        fixture { f ->
            val manager = f.manager()
            val id = f.start(manager)
            f.awaitPrefix(id); assertTrue(manager.pause(id))
            withTimeout(TIMEOUT) { manager.transfers.first { it.single().status == GlobalTransferStatus.PAUSED } }
            assertTrue(File(f.spoolRoot, "$id.json").exists())
            manager.cancel(id)
            val canceled = withTimeout(TIMEOUT) { manager.transfers.first { it.single().status == GlobalTransferStatus.CANCELED } }.single()
            assertFalse(canceled.canResume)
            assertFalse(File(f.spoolRoot, "$id.part").exists())
            assertFalse(File(f.spoolRoot, "$id.json").exists())
            f.dispose(manager)
            val restored = f.manager()
            withTimeout(TIMEOUT) { restored.isRestoring.first { !it } }
            assertTrue(restored.transfers.value.isEmpty())
            assertEquals(1, f.endpoint.ranges.size)
        }
    }

    @Test fun deliveredCheckpointRestoresAsCompletedAndOnlyPerformsPrivateCleanup() = runBlocking {
        fixture { f ->
            val output = f.output("already-delivered.bin").apply { writeBytes(f.endpoint.payload) }
            val id = f.deliveredCheckpoint(output)
            val manager = f.manager()
            withTimeout(TIMEOUT) { manager.isRestoring.first { !it } }
            val restored = manager.transfers.value.single()
            assertEquals(id, restored.id)
            assertEquals(GlobalTransferStatus.COMPLETED, restored.status)
            assertEquals(f.uri(output).toString(), restored.file.uri)
            val local = withTimeout(TIMEOUT) {
                manager.downloads.first { files -> files.any { it.id == id && it.available } }
            }.single { it.id == id }
            assertEquals(f.endpoint.payload.size.toLong(), local.sizeBytes)
            assertNull("Restoring already-delivered bytes must not invent a completion time", local.completedAtMillis)
            assertFalse(restored.canResume)
            assertFalse(manager.resume(id))
            assertTrue(f.endpoint.allPaths.isEmpty())
            assertEquals(0, f.admissions.get())
            assertFalse(File(f.spoolRoot, "$id.part").exists())
            assertFalse(File(f.spoolRoot, "$id.json").exists())
            manager.dismiss(id)
            assertArrayEquals(f.endpoint.payload, output.readBytes())
        }
    }

    @Test fun removeDeliveredDownloadKeepsCatalogueUntilSpoolCleanupSucceeds() = runBlocking {
        fixture { f ->
            val output = f.output("retained.bin").apply { writeBytes(f.endpoint.payload) }
            val id = f.deliveredCheckpoint(output)
            val failSpoolSync = AtomicBoolean(true)
            val store = ResumableDownloadStore(f.spoolRoot, f.json, syncParent = {
                if (failSpoolSync.get()) throw IOException("Fixture cannot commit spool deletion")
            })
            val manager = f.manager(store = store)
            withTimeout(TIMEOUT) { manager.isRestoring.first { !it } }
            val local = withTimeout(TIMEOUT) { manager.downloads.first { it.any { file -> file.id == id && file.available } } }
                .single { it.id == id }
            assertTrue(manager.transfers.value.single().cleanupIncomplete)

            assertFalse(manager.removeFromList(local))
            assertEquals(id, manager.downloads.value.single().id)
            assertEquals(id, manager.transfers.value.single().id)
            assertEquals(id, f.catalogue.load().single().id)
            assertArrayEquals(f.endpoint.payload, output.readBytes())

            failSpoolSync.set(false)
            assertTrue(manager.removeFromList(local))
            assertTrue(manager.transfers.value.isEmpty())
            assertTrue(f.catalogue.load().isEmpty())
            f.dispose(manager)
            val restored = f.manager()
            withTimeout(TIMEOUT) {
                restored.isRestoring.first { !it }
                restored.localFilesReady.first { it }
            }
            assertTrue(restored.downloads.value.isEmpty())
            assertTrue(restored.transfers.value.isEmpty())
            assertArrayEquals(f.endpoint.payload, output.readBytes())
            assertTrue(f.endpoint.allPaths.isEmpty())
            assertEquals(0, f.admissions.get())
        }
    }

    @Test fun unsavedScopeCannotRestoreCredentialsUntilAnExactMatchingConfigurationIsSaved() = runBlocking {
        fixture { f ->
            val id = f.unsavedCheckpoint()
            f.forgetSavedConfiguration()
            val manager = f.manager()
            withTimeout(TIMEOUT) { manager.isRestoring.first { !it } }
            assertTrue(f.endpoint.allPaths.isEmpty())
            assertTrue(manager.resume(id, f.uri(f.output("unavailable.bin"))))
            withTimeout(TIMEOUT) { manager.transfers.first {
                it.single().failure == TransferFailure.CONNECTION_CHANGED && !it.single().active
            } }
            assertTrue(f.endpoint.allPaths.isEmpty())
            f.saveMatchingWithoutSseConnection()
            val destination = f.output("matched.bin")
            assertTrue(manager.resume(id, f.uri(destination)))
            withTimeout(TIMEOUT) { manager.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED } }
            assertArrayEquals(f.endpoint.payload, destination.readBytes())
            assertEquals(listOf("bytes=${ResumeHttpEndpoint.PREFIX}-"), f.endpoint.ranges.toList())
        }
    }

    @Test fun queuedRetiredConnectionCannotProbeAnExpiredProtocolCache() = runBlocking {
        fixture { f ->
            f.server = f.server.copy(password = "retired-fixture-secret")
            f.configure(f.server)
            val manager = f.manager()
            val token = UUID.randomUUID().toString()
            val held = Uri.parse("content://${HeldTransferDocumentProvider.AUTHORITY}/$token")
            f.context.contentResolver.call(held, "create", token, Bundle())
            try {
                requireNotNull(manager.saveImage("queue-blocker", held, byteArrayOf(1), "blocker.bin", "application/octet-stream"))
                assertTrue(f.context.contentResolver.call(held, "awaitOpen", token, null)!!.getBoolean("opened"))
                val id = f.start(manager)
                ServerProtocolRegistry.clear() // An expired/absent cache would require an authenticated /api/info probe.
                ResumeHttpEndpoint().use { other ->
                    f.configure(f.server.copy(url = other.url, password = "replacement-fixture-secret"))
                    f.context.contentResolver.call(held, "release", token, null)
                    val rejected = withTimeout(TIMEOUT) { manager.transfers.first { items ->
                        items.firstOrNull { it.id == id }?.let { !it.active && it.failure == TransferFailure.CONNECTION_CHANGED } == true
                    } }.first { it.id == id }
                    assertEquals(GlobalTransferStatus.FAILED, rejected.status)
                    assertTrue("No discovery/auth request may reach the retired endpoint", f.endpoint.allPaths.isEmpty())
                    assertTrue(other.allPaths.isEmpty())
                }
            } finally {
                f.context.contentResolver.call(held, "release", token, null)
                withTimeout(TIMEOUT) { manager.transfers.first { it.none { item -> item.active } } }
                f.context.contentResolver.call(held, "remove", token, null)
            }
        }
    }

    @Test fun durableCompletionsEnforceCacheByteBudgetEvenAfterSpoolsAreDeleted() = runBlocking {
        fixture { f ->
            f.endpoint.dropFirst = false
            val now = AtomicLong(System.currentTimeMillis())
            val limit = f.endpoint.payload.size * 2L
            val cache = TransferFileCache(f.cacheRoot, maxBytes = limit, maxAgeMs = 100_000,
                sharingGraceMs = 1000, clockMs = now::get)
            val manager = f.manager(cache)
            repeat(6) {
                now.addAndGet(1001)
                val id = f.start(manager, cached = true)
                val completed = withTimeout(TIMEOUT) { manager.transfers.first { items ->
                    items.firstOrNull { it.id == id }?.status == GlobalTransferStatus.COMPLETED
                } }.first { it.id == id }
                assertArrayEquals(f.endpoint.payload, f.context.contentResolver.openInputStream(Uri.parse(completed.file.uri))!!.use { it.readBytes() })
                assertFalse(File(f.spoolRoot, "$id.part").exists())
                assertTrue(f.cacheRoot.walkTopDown().filter { file -> file.isFile }.sumOf { file -> file.length() } <= limit)
                manager.dismiss(id) // Dismissal may prune, but must preserve the newly delivered sharing grace.
                assertTrue(manager.retainForSharing(Uri.parse(completed.file.uri)))
            }
            assertEquals(6, f.endpoint.ranges.size)
        }
    }

    @Test fun failedDurableDestinationOpenDoesNotAuthorizeLaterDeletionWhenRetargeted() = runBlocking {
        fixture { f ->
            f.endpoint.dropFirst = false
            val token = UUID.randomUUID().toString()
            val uri = DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
            f.context.contentResolver.call(uri, "create", token, Bundle().apply {
                putString("package", f.context.packageName); putBoolean("denyOpen", true)
            })
            try {
                assertTrue(DocumentsContract.isDocumentUri(f.context, uri))
                val manager = f.manager()
                val id = f.start(manager, destination = uri)
                withTimeout(TIMEOUT) { manager.transfers.first { items ->
                    items.firstOrNull { it.id == id }?.let { !it.active && it.localComplete } == true
                } }
                val fresh = f.output("after-failed-open.bin")
                assertTrue(manager.resume(id, f.uri(fresh)))
                withTimeout(TIMEOUT) { manager.transfers.first { items ->
                    items.firstOrNull { it.id == id }?.status == GlobalTransferStatus.COMPLETED
                } }
                val stats = f.context.contentResolver.call(uri, "stats", token, null)!!
                assertEquals(1, stats.getInt("writes")); assertEquals(0, stats.getInt("deletes"))
                assertTrue(stats.getBoolean("exists"))
                assertArrayEquals(f.endpoint.payload, fresh.readBytes())
            } finally { f.context.contentResolver.call(uri, "remove", token, null) }
        }
    }

    @Test fun recentCachePressureIsRejectedAfterHeadersBeforeSpoolingAnyBody() = runBlocking {
        fixture { f ->
            f.endpoint.dropFirst = false
            val size = f.endpoint.payload.size.toLong()
            val cache = TransferFileCache(f.cacheRoot, maxBytes = size * 2)
            val retained = List(2) {
                val lease = cache.acquire(UUID.randomUUID().toString(), "recent.bin", size)
                lease.output(lease.file.outputStream()).use { it.write(f.endpoint.payload) }
                lease.complete()
                lease.file
            }
            val manager = f.manager(cache)
            val id = f.start(manager, cached = true)
            val limited = withTimeout(TIMEOUT) { manager.transfers.first { items ->
                items.firstOrNull { it.id == id }?.let { !it.active && it.failure == TransferFailure.CACHE_LIMIT } == true
            } }.first { it.id == id }
            assertEquals(0L, limited.file.bytes)
            assertEquals(size, requireNotNull(limited.file.total))
            assertEquals(0L, File(f.spoolRoot, "$id.part").length())
            assertFalse(limited.localComplete)
            assertFalse(limited.canResume)
            assertTrue(limited.requiresDestination)
            retained.forEach { assertArrayEquals(f.endpoint.payload, it.readBytes()) }
            val saved = f.output("early-limit-destination.bin")
            assertTrue(manager.restart(id, f.uri(saved)))
            withTimeout(TIMEOUT) { manager.transfers.first { items ->
                items.firstOrNull { it.id == id }?.status == GlobalTransferStatus.COMPLETED
            } }
            assertArrayEquals(f.endpoint.payload, saved.readBytes())
            assertEquals(listOf(null, null), f.endpoint.ranges.toList())
            retained.forEach { assertTrue(it.isFile) }
        }
    }

    @Test fun knownResumeTotalReservesBeforeRangeRequestAndPreservesTheCommittedPrefix() = runBlocking {
        fixture { f ->
            val id = f.cachedCheckpoint(complete = false)
            val manager = f.manager(TransferFileCache(f.cacheRoot, maxBytes = f.endpoint.payload.size / 2L))
            withTimeout(TIMEOUT) { manager.isRestoring.first { !it } }
            assertTrue(manager.resume(id))
            val limited = withTimeout(TIMEOUT) { manager.transfers.first { items ->
                items.firstOrNull { it.id == id }?.let { !it.active && it.failure == TransferFailure.CACHE_LIMIT } == true
            } }.first { it.id == id }
            assertTrue(f.endpoint.ranges.isEmpty())
            assertEquals(ResumeHttpEndpoint.PREFIX.toLong(), limited.durableBytes)
            assertFalse(limited.localComplete)
            assertTrue(limited.canResume)
            assertTrue(limited.requiresDestination)
            assertArrayEquals(f.endpoint.payload.copyOfRange(0, ResumeHttpEndpoint.PREFIX),
                File(f.spoolRoot, "$id.part").readBytes())
            val saved = f.output("prefix-preserved.bin")
            assertTrue(manager.resume(id, f.uri(saved)))
            withTimeout(TIMEOUT) { manager.transfers.first { items ->
                items.firstOrNull { it.id == id }?.status == GlobalTransferStatus.COMPLETED
            } }
            assertArrayEquals(f.endpoint.payload, saved.readBytes())
            assertEquals(listOf("bytes=" + ResumeHttpEndpoint.PREFIX + "-"), f.endpoint.ranges.toList())
        }
    }

    @Test fun earlyCacheReservationIsReleasedAfterPauseCancelOrInterruptedBody() = runBlocking {
        for (stop in listOf("pause", "cancel", "interrupt")) fixture { f ->
            val size = f.endpoint.payload.size.toLong()
            val cache = TransferFileCache(f.cacheRoot, maxBytes = size)
            val manager = f.manager(cache)
            val id = f.start(manager, cached = true)
            f.awaitPrefix(id)
            try { cache.acquire(UUID.randomUUID().toString(), "blocked.bin", 1); fail("Full reservation must stay pinned") }
            catch (_: TransferCacheLimit) { }
            when (stop) {
                "pause" -> assertTrue(manager.pause(id))
                "cancel" -> manager.cancel(id)
                else -> f.endpoint.release.countDown()
            }
            val expected = when (stop) {
                "pause" -> GlobalTransferStatus.PAUSED
                "cancel" -> GlobalTransferStatus.CANCELED
                else -> GlobalTransferStatus.INTERRUPTED
            }
            val retired = withTimeout(TIMEOUT) { manager.transfers.first { items ->
                items.firstOrNull { it.id == id }?.status == expected
            } }.first { it.id == id }
            if (stop == "interrupt") assertEquals(TransferFailure.IO, retired.failure)
            if (stop == "cancel") assertFalse(File(f.spoolRoot, "$id.part").exists())
            else assertEquals(ResumeHttpEndpoint.PREFIX.toLong(), File(f.spoolRoot, "$id.part").length())
            val probe = cache.acquire(UUID.randomUUID().toString(), "after-retirement.bin", size)
            assertTrue(probe.abort())
        }
    }

    @Test fun cacheQuotaFailureOffersFreshDestinationAndUsesCompletedSpoolWithoutNetwork() = runBlocking {
        fixture { f ->
            // A complete spool from an earlier process must still be salvageable when cache is full.
            val id = f.cachedCheckpoint(complete = true)
            val manager = f.manager(TransferFileCache(f.cacheRoot, maxBytes = f.endpoint.payload.size / 2L))
            withTimeout(TIMEOUT) { manager.isRestoring.first { !it } }
            assertTrue(manager.resume(id))
            val limited = withTimeout(TIMEOUT) { manager.transfers.first { items ->
                items.firstOrNull { it.id == id }?.let { !it.active && it.failure == TransferFailure.CACHE_LIMIT } == true
            } }.first { it.id == id }
            assertTrue(limited.localComplete); assertTrue(limited.canResume); assertTrue(limited.requiresDestination)
            assertFalse(manager.resume(id))
            assertArrayEquals(f.endpoint.payload, File(f.spoolRoot, "$id.part").readBytes())
            val saved = f.output("outside-cache-budget.bin")
            assertTrue(manager.resume(id, f.uri(saved)))
            withTimeout(TIMEOUT) { manager.transfers.first { items ->
                items.firstOrNull { it.id == id }?.status == GlobalTransferStatus.COMPLETED
            } }
            assertArrayEquals(f.endpoint.payload, saved.readBytes())
            assertTrue("A completed spool must never trigger protocol discovery or another download", f.endpoint.allPaths.isEmpty())
        }
    }

    private suspend fun fixture(test: suspend (Fixture) -> Unit) {
        val fixture = Fixture()
        try { fixture.start(); test(fixture); fixture.endpoint.assertHealthy() }
        finally { fixture.close() }
    }

    private class Fixture {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = ResumeHttpEndpoint()
        val json = NetworkModule.provideJson()
        private val normal = NetworkModule.provideHttpClient(json)
        private val raw = TransferNetworkModule.provideTransferHttpClient()
        private val preferences = MemoryPreferences()
        private val settings = SettingsRepository(preferences, json, context)
        private val api = OpenCodeApi(normal, json, settings, MessageImageCache(context))
        private val servers = ServerRepository(preferences, api, json)
        private val connections = ServerConnectionStateRepository()
        private val root = File(context.cacheDir, "workspace/durable-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val spoolRoot = File(context.noBackupFilesDir, "durable-fixture-${UUID.randomUUID()}")
        private val catalogueRoot = File(context.noBackupFilesDir, "durable-catalogue-${UUID.randomUUID()}")
        val catalogue = LocalDownloadStore(catalogueRoot)
        val cacheRoot = File(root, "completed-cache")
        val initial = output("original.bin")
        lateinit var server: ServerConfig
        private val managers = linkedMapOf<GlobalFileTransferManager, CoroutineScope>()
        val admissions = AtomicInteger()
        suspend fun start() { server = servers.addServer(endpoint.url); configure(server) }
        suspend fun configure(value: ServerConfig) {
            val current = requireNotNull(servers.getServer(value.id))
            servers.updateServer(value, expectedRevision = current.localConnectionRevision)
            connections.updateConfigurations(servers.servers.first())
            connections.updateConnectedServerIds(setOf(server.id))
        }
        fun manager(
            cache: TransferFileCache = TransferFileCache(cacheRoot),
            store: ResumableDownloadStore = ResumableDownloadStore(spoolRoot, json),
        ): GlobalFileTransferManager {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val foreground = object : TransferForeground {
                override fun start(id: String) { admissions.incrementAndGet() }
                override suspend fun awaitReady(id: String) = Unit
                override fun finished(id: String) = Unit
            }
            return GlobalFileTransferManager(context, api, connections, foreground, scope,
                store, servers, V2RawFileRanges(raw, json), cache, localCatalogue = catalogue).also { managers[it] = scope }
        }
        suspend fun start(manager: GlobalFileTransferManager, cached: Boolean = false,
            destination: Uri? = if (cached) null else uri(initial)): String {
            withTimeout(TIMEOUT) { manager.isRestoring.first { !it } }
            return requireNotNull(manager.download("lifecycle-fixture",
                requireNotNull(manager.captureScope(server.id, ServerConnection.from(server.url, server.username, server.password), "/project")),
                "asset.bin", "asset.bin", FileContent("binary", ""), true, destination))
        }
        suspend fun awaitPrefix(id: String) {
            withTimeout(TIMEOUT) { while (File(spoolRoot, "$id.part").length() < ResumeHttpEndpoint.PREFIX) delay(10) }
        }
        fun output(name: String) = File(root, name).apply { writeBytes(byteArrayOf()) }
        fun cachedCheckpoint(complete: Boolean): String {
            val store = ResumableDownloadStore(spoolRoot, json)
            val conn = ServerConnection.from(server.url, server.username, server.password)
            val id = UUID.randomUUID().toString()
            store.create(DownloadDescriptor(id = id, ownerId = "fixture", serverId = server.id,
                exactUrl = conn.baseUrl, configurationFingerprint = store.fingerprint(conn), savedServer = true,
                directory = "/project", workspaceId = null, path = "asset.bin", name = "asset.bin",
                destination = null, mime = "application/octet-stream", total = endpoint.payload.size.toLong(),
                etag = ResumeHttpEndpoint.ETAG, rangeSupported = true, stage = SpoolStage.PAUSED))
            store.append(id, endpoint.payload, if (complete) endpoint.payload.size else ResumeHttpEndpoint.PREFIX)
            store.checkpoint(id, complete = complete)
            return id
        }
        fun deliveredCheckpoint(destination: File): String {
            val store = ResumableDownloadStore(spoolRoot, json)
            val conn = ServerConnection.from(server.url, server.username, server.password)
            val id = UUID.randomUUID().toString()
            store.create(DownloadDescriptor(id = id, ownerId = "fixture", serverId = server.id,
                exactUrl = conn.baseUrl, configurationFingerprint = store.fingerprint(conn), savedServer = true,
                directory = "/project", workspaceId = null, path = "asset.bin", name = "asset.bin",
                destination = uri(destination).toString(), mime = "application/octet-stream", total = endpoint.payload.size.toLong()))
            store.append(id, endpoint.payload, endpoint.payload.size)
            val complete = store.checkpoint(id, complete = true)
            store.save(complete.copy(deliveredUri = uri(destination).toString(), destinationTouched = true))
            return id
        }
        fun unsavedCheckpoint(): String {
            val store = ResumableDownloadStore(spoolRoot, json)
            val conn = ServerConnection.from(server.url, server.username, server.password)
            val id = UUID.randomUUID().toString()
            store.create(DownloadDescriptor(id = id, ownerId = "fixture", serverId = "unsaved-route",
                exactUrl = conn.baseUrl, configurationFingerprint = store.fingerprint(conn), savedServer = false,
                directory = "/project", workspaceId = null, path = "asset.bin", name = "asset.bin",
                destination = uri(initial).toString(), mime = "application/octet-stream", total = endpoint.payload.size.toLong(),
                etag = ResumeHttpEndpoint.ETAG, rangeSupported = true, stage = SpoolStage.PAUSED))
            store.append(id, endpoint.payload, ResumeHttpEndpoint.PREFIX); store.checkpoint(id)
            return id
        }
        suspend fun forgetSavedConfiguration() {
            servers.deleteServer(server.id)
            connections.updateConfigurations(emptyList())
            connections.updateConnectedServerIds(emptySet())
        }
        suspend fun saveMatchingWithoutSseConnection() {
            servers.addServer(endpoint.url)
            // Keep the connection store empty: explicit Resume must use the verified saved config,
            // not require an unrelated SSE service to reconnect first.
        }
        fun uri(file: File): Uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
        suspend fun dispose(manager: GlobalFileTransferManager) {
            val scope = managers.remove(manager) ?: return
            scope.cancel(); withTimeout(TIMEOUT) { scope.coroutineContext[Job]!!.join() }
            endpoint.release.countDown()
        }
        suspend fun close() {
            endpoint.release.countDown()
            managers.keys.toList().forEach { manager ->
                manager.transfers.value.filter { it.active }.forEach { manager.cancel(it.id) }
                dispose(manager)
            }
            normal.close(); raw.close(); endpoint.close()
            root.deleteRecursively(); spoolRoot.deleteRecursively(); catalogueRoot.deleteRecursively()
        }
    }
    private class MemoryPreferences : DataStore<Preferences> {
        private val mutex = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(data.value).also { data.value = it }
        }
    }
    private companion object { const val TIMEOUT = 10_000L }
}
