package dev.minios.ocremote.files

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.OWNED_STREAM_OWNER_HEADER
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesUiState
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Real ContentResolver + production OkHttp/Ktor + loopback HTTP; no server/account prerequisites. */
@RunWith(AndroidJUnit4::class)
class WorkspaceUploadScopeTest {
    @Test
    fun acceptedUploadSurvivesViewModelStoreClearWithoutDuplicateDispatch() = runBlocking {
        withFixture { fixture ->
            fixture.a.uploadStatus = 204
            val token = UUID.randomUUID().toString()
            val uri = Uri.parse("content://${BlockingUploadSourceProvider.AUTHORITY}/$token")
            val resolver = fixture.context.contentResolver
            ParcelFileDescriptor.open(fixture.source, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                resolver.call(uri, "install", token, Bundle().apply { putParcelable("file", descriptor) })
            }
            try {
                fixture.onMain { fixture.vm.upload(uri, DESTINATION) }
                assertTrue(resolver.call(uri, "awaitOpen", token, null)!!.getBoolean("opened"))
                val id = fixture.transfers.transfers.value.single().id
                fixture.stopViewModel()
                assertTrue("Navigation disposal must not cancel application-owned IO",
                    fixture.transfers.transfers.value.single().active)
                resolver.call(uri, "release", token, null)
                val completed = withTimeout(TIMEOUT_MS) {
                    fixture.transfers.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED }
                }.single()
                assertEquals(id, completed.id)
                assertEquals(PAYLOAD.size.toLong(), completed.file.bytes)
                fixture.a.assertUploads(PAYLOAD)
                assertFalse(fixture.transfers.retry(id))
                fixture.a.assertUploads(PAYLOAD)
                assertEquals(1, resolver.call(uri, "stats", token, null)!!.getInt("opens"))
            } finally {
                resolver.call(uri, "release", token, null)
                resolver.call(uri, "remove", token, null)
            }
        }
    }

    @Test
    fun cancelHeldNetworkReadClosesSocketAndClearsRealPartialDestination() = runBlocking {
        withFixture { fixture ->
            val destination = File(fixture.source.parentFile, "partial.bin").apply { writeBytes(byteArrayOf()) }
            val uri = fixture.fileUri(destination)
            val id = requireNotNull(fixture.transfers.download("lifecycle-fixture",
                requireNotNull(fixture.transfers.captureScope(fixture.serverA.id, fixture.connA, "/project")),
                "held.bin", "/project/held.bin", dev.minios.ocremote.data.api.FileContent("binary", ""), true, uri))
            withTimeout(TIMEOUT_MS) { while (destination.length() == 0L) delay(10) }
            fixture.stopViewModel()
            fixture.transfers.cancel(id)
            val canceled = withTimeout(TIMEOUT_MS) { fixture.transfers.transfers.first { !it.single().active } }.single()
            assertEquals(GlobalTransferStatus.CANCELED, canceled.status)
            assertNull(canceled.failure)
            assertNull(canceled.file.uri)
            assertEquals(0L, destination.length())
            assertTrue("Canceled streaming response must close the real connection",
                fixture.a.downloadClosed.await(5, TimeUnit.SECONDS))
            assertFalse("SAF write retries require a newly selected destination", fixture.transfers.retry(id))
            assertEquals(1, fixture.a.requests.count { it.uri.path == "/api/fs/read/held.bin" })
            assertFalse(fixture.a.requests.single { it.uri.path == "/api/fs/read/held.bin" }
                .headers.containsKey(OWNED_STREAM_OWNER_HEADER.lowercase()))
        }
    }

    @Test
    fun failedUploadRetryIsBlockedForReconfiguredServerAndRetainedForOriginalConnection() = runBlocking {
        withFixture { fixture ->
            val source = fixture.fileUri(fixture.source)
            fixture.onMain { fixture.vm.upload(source, DESTINATION) }
            val failed = fixture.awaitOutcome(TransferPhase.FAILED)
            assertEquals(PAYLOAD.size.toLong(), failed.transferOutcome!!.bytes)
            fixture.a.assertUploads(PAYLOAD)
            fixture.b.assertUploads()

            fixture.connect(fixture.serverA.copy(url = fixture.b.url))
            assertTrue(fixture.serverA.id in fixture.connections.connectedServerIds.value)
            assertFalse(fixture.serverA.id in fixture.connections.connectedServerIdsFor(fixture.connA).value)
            val requestsA = fixture.a.requests.size
            val requestsB = fixture.b.requests.size

            fixture.onMain {
                val before = fixture.vm.uiState.value
                assertEquals(failed.transferOutcome, before.transferOutcome)
                assertNull(fixture.vm.retryFileTransfer())
                // An unguarded retry synchronously clears the failed outcome before starting IO.
                assertSame("Blocked retry must preserve the entire failed outcome", before, fixture.vm.uiState.value)
                // A direct stale-screen upload must not replace the retained retry's source/path either.
                fixture.vm.upload(fixture.fileUri(fixture.decoy), "/project/wrong.bin")
                assertSame("Blocked upload must not replace retry state", before, fixture.vm.uiState.value)
            }
            assertEquals(requestsA, fixture.a.requests.size)
            assertEquals(requestsB, fixture.b.requests.size)

            fixture.a.uploadStatus = 204
            fixture.connect(fixture.serverA)
            fixture.onMain { assertNull(fixture.vm.retryFileTransfer()) }
            val completed = fixture.awaitOutcome(TransferPhase.COMPLETED)
            assertEquals(PAYLOAD.size.toLong(), completed.transferOutcome!!.bytes)
            fixture.a.assertUploads(PAYLOAD, PAYLOAD)
            fixture.b.assertUploads()
            assertTrue("The retained content:// source must still exist", fixture.source.isFile)
        }
    }

    @Test
    fun configurationRoundTripWhileContentResolverOpensSourceRejectsCapturedRevisionAndRetainsRetry() = runBlocking {
        withFixture { fixture ->
            fixture.a.uploadStatus = 204
            val token = UUID.randomUUID().toString()
            val uri = Uri.parse("content://${BlockingUploadSourceProvider.AUTHORITY}/$token")
            val resolver = fixture.context.contentResolver
            ParcelFileDescriptor.open(fixture.source, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                resolver.call(uri, "install", token, Bundle().apply { putParcelable("file", descriptor) })
            }
            try {
                fixture.onMain { fixture.vm.upload(uri, DESTINATION) }
                assertTrue("VM must reach the actual provider's blocked openFile",
                    resolver.call(uri, "awaitOpen", token, null)!!.getBoolean("opened"))
                fixture.a.assertUploads()
                fixture.b.assertUploads()
                val revision = fixture.connections.configurationRevision(fixture.serverA.id)

                fixture.connect(fixture.serverA.copy(url = fixture.b.url))
                // Return to A BEFORE releasing openFile: scope matches again, only revision differs.
                fixture.connect(fixture.serverA)
                assertTrue(fixture.serverA.id in fixture.connections.connectedServerIdsFor(fixture.connA).value)
                assertTrue(fixture.connections.configurationRevision(fixture.serverA.id) > revision)
                resolver.call(uri, "release", token, null)

                val failed = fixture.awaitOutcome(TransferPhase.FAILED)
                assertEquals("Guard rejects before API reads the stream", 0L, failed.transferOutcome!!.bytes)
                val rejectedSource = resolver.call(uri, "stats", token, null)!!
                assertEquals(1, rejectedSource.getInt("opens"))
                assertEquals("A provider error/timeout must not masquerade as a passing scope guard",
                    1, rejectedSource.getInt("delivered"))
                fixture.a.assertUploads()
                fixture.b.assertUploads()

                fixture.onMain { assertNull(fixture.vm.retryFileTransfer()) }
                fixture.awaitOutcome(TransferPhase.COMPLETED)
                val retriedSource = resolver.call(uri, "stats", token, null)!!
                assertEquals("Retry must reopen the retained source", 2, retriedSource.getInt("opens"))
                assertEquals(2, retriedSource.getInt("delivered"))
                fixture.a.assertUploads(PAYLOAD)
                fixture.b.assertUploads()
            } finally {
                // Release even after an assertion fails, before cancelling/joining the VM's IO work.
                resolver.call(uri, "release", token, null)
                try {
                    fixture.stopViewModel()
                } finally {
                    resolver.call(uri, "remove", token, null)
                }
            }
        }
    }

    private suspend fun withFixture(test: suspend (Fixture) -> Unit) {
        val fixture = Fixture()
        try {
            fixture.start()
            test(fixture)
            fixture.a.assertHealthy()
            fixture.b.assertHealthy()
        } finally {
            fixture.close()
        }
    }

    private class Fixture {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        private val folder = File(context.cacheDir, "workspace/upload-scope-${UUID.randomUUID()}").apply {
            check(mkdirs()) { "Cannot create isolated target cache folder" }
        }
        val source = File(folder, "source.bin").apply { writeBytes(PAYLOAD) }
        val decoy = File(folder, "decoy.bin").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val a = UploadHttpEndpoint("A")
        val b = UploadHttpEndpoint("B")
        private val json = NetworkModule.provideJson()
        private val client = NetworkModule.provideHttpClient(json)
        private val dataStore = MemoryPreferences()
        private val settings = SettingsRepository(dataStore, json, context)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val servers = ServerRepository(dataStore, api, json)
        val connections = ServerConnectionStateRepository()
        private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transfers = fixtureFileTransfers(context, api, connections, eventScope)
        private val events = ServerEventStore(eventScope)
        private val viewModels = ViewModelStore()
        lateinit var serverA: ServerConfig
        lateinit var connA: ServerConnection
        lateinit var vm: WorkspaceFilesViewModel

        suspend fun start() {
            serverA = servers.addServer(a.url)
            connA = ServerConnection.from(serverA.url, serverA.username, serverA.password)
            connections.updateConfigurations(listOf(serverA))
            connections.updateConnectedServerIds(setOf(serverA.id))
            onMain {
                vm = WorkspaceFilesViewModel(
                    SavedStateHandle(mapOf("serverId" to serverA.id, "directory" to "/project")),
                    api, settings, connections, events, context, transfers, serverA,
                )
                viewModels.put("files", vm)
            }
            awaitListing(0)
        }

        fun fileUri(file: File): Uri = FileProvider.getUriForFile(
            context, "${BuildConfig.APPLICATION_ID}.fileprovider", file,
        ).also { assertEquals("content", it.scheme) }

        suspend fun connect(server: ServerConfig) {
            val previousListing = a.listings.get()
            onMain {
                val current = requireNotNull(servers.getServer(server.id))
                servers.updateServer(server, expectedRevision = current.localConnectionRevision)
                connections.updateConfigurations(servers.servers.first())
                connections.updateConnectedServerIds(setOf(serverA.id))
            }
            assertEquals(server.url, servers.servers.first().single().url)
            // Let the real Main-dispatcher connectivity collector consume the transition.
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            if (server.url == a.url) awaitListing(previousListing)
        }

        private suspend fun awaitListing(after: Int) {
            withTimeout(TIMEOUT_MS) {
                vm.uiState.first { state ->
                    !state.isLoading && state.capabilities.write &&
                        state.entries.singleOrNull()?.name?.removePrefix("A-")?.toIntOrNull()?.let { it > after } == true
                }
            }
            a.assertHealthy()
        }

        suspend fun awaitOutcome(phase: TransferPhase): WorkspaceFilesUiState = withTimeout(TIMEOUT_MS) {
            vm.uiState.first { it.transfer == null && it.transferOutcome?.phase == phase }.also {
                val outcome = requireNotNull(it.transferOutcome)
                assertEquals(TransferKind.UPLOAD, outcome.kind)
                assertEquals("uploaded.bin", outcome.name)
            }
        }

        suspend fun <T> onMain(action: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { action() }

        suspend fun stopViewModel() {
            if (!::vm.isInitialized) return
            val job = vm.viewModelScope.coroutineContext[Job]!!
            onMain { viewModels.clear() }
            withTimeout(TIMEOUT_MS) { job.join() }
        }

        suspend fun close() {
            try {
                stopViewModel()
            } finally {
                eventScope.cancel()
                withTimeout(TIMEOUT_MS) { eventScope.coroutineContext[Job]!!.join() }
                client.close()
                a.close()
                b.close()
                folder.deleteRecursively()
            }
        }
    }

    private class MemoryPreferences : DataStore<Preferences> {
        private val mutex = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(data.value).also { data.value = it }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val DESTINATION = "/project/uploaded.bin"
        // Multiple stream buffers; includes NUL and every byte value to catch text/base64 substitutions.
        val PAYLOAD = ByteArray(96 * 1024 + 37) { ((it * 31 + 17) and 0xff).toByte() }
    }
}
