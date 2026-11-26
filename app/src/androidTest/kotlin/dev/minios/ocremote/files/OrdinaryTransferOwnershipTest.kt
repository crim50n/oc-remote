package dev.minios.ocremote.files

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OrdinaryTransferOwnershipTest {
    @Test fun ordinarySaveNeverOpensOrDeletesAPreexistingNonemptyDocument() = runBlocking {
        fixture(Bundle().apply { putByteArray("seed", "original user content".toByteArray()) }) { f, uri, token ->
            val id = requireNotNull(f.manager.saveImage("ownership", uri, byteArrayOf(1, 2), "image.bin", "application/octet-stream"))
            val outcome = f.await(id)
            assertEquals(TransferFailure.DESTINATION_REQUIRED, outcome.failure)
            assertEquals("original user content", f.context.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) })
            val stats = f.stats(uri, token)
            assertEquals(0, stats.getInt("writes")); assertEquals(0, stats.getInt("deletes")); assertTrue(stats.getBoolean("exists"))
        }
    }

    @Test fun failedOrNullOpenDoesNotDeleteAnUntouchedDocumentEvenWhenDeleteIsAllowed() = runBlocking {
        for (flag in listOf("denyOpen", "nullOpen")) fixture(Bundle().apply { putBoolean(flag, true) }) { f, uri, token ->
            assertTrue("Fixture must exercise the actual DocumentsContract cleanup branch", DocumentsContract.isDocumentUri(f.context, uri))
            val id = requireNotNull(f.manager.saveImage("ownership", uri, byteArrayOf(1, 2), "image.bin", "application/octet-stream"))
            assertEquals(GlobalTransferStatus.FAILED, f.await(id).status)
            val stats = f.stats(uri, token)
            assertEquals(1, stats.getInt("writes"))
            assertEquals(0, stats.getInt("deletes"))
            assertTrue(stats.getBoolean("exists"))
            assertEquals(0L, stats.getLong("bytes"))
        }
    }

    @Test fun failedCleanupOfAnActuallyOpenedOrdinaryWriteIsVisibleInGlobalState() = runBlocking {
        fixture(Bundle().apply { putBoolean("brokenPipe", true); putBoolean("denyCleanup", true) }) { f, uri, token ->
            assertTrue(DocumentsContract.isDocumentUri(f.context, uri))
            val id = requireNotNull(f.manager.saveImage("ownership", uri, ByteArray(1024), "image.bin", "application/octet-stream"))
            val outcome = f.await(id)
            assertEquals(GlobalTransferStatus.FAILED, outcome.status)
            assertTrue(outcome.cleanupIncomplete)
            val stats = f.stats(uri, token)
            assertEquals(1, stats.getInt("deletes"))
            assertEquals(2, stats.getInt("writes"))
        }
    }

    @Test fun dismissingASuccessfulSafSaveOnlyMaintainsPrivateCacheAndKeepsTheDocument() = runBlocking {
        fixture(Bundle()) { f, uri, token ->
            val payload = byteArrayOf(1, 2, 3)
            val id = requireNotNull(f.manager.saveImage("ownership", uri, payload, "image.bin", "application/octet-stream"))
            assertEquals(GlobalTransferStatus.COMPLETED, f.await(id).status)
            assertNotNull("The completed SAF document must be available in Downloads",
                withTimeoutOrNull(10_000) { f.manager.downloads.first { files -> files.any { it.id == id && it.available } } })
            val expired = f.expiredCacheEntry()
            assertTrue(expired.isFile)
            f.manager.dismiss(id)
            f.awaitMaintenance(expired)
            assertTrue(f.manager.transfers.value.none { it.id == id })
            assertTrue(f.manager.downloads.value.any { it.id == id && it.available })
            assertArrayEquals(payload, f.context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            val stats = f.stats(uri, token)
            assertTrue(stats.getBoolean("exists")); assertEquals(0, stats.getInt("deletes"))
        }
    }

    private suspend fun fixture(options: Bundle, test: suspend (Fixture, Uri, String) -> Unit) {
        val f = Fixture()
        val token = UUID.randomUUID().toString()
        val uri = DocumentsContract.buildDocumentUri(TransferDestinationProvider.AUTHORITY, token)
        options.putString("package", f.context.packageName)
        f.context.contentResolver.call(uri, "create", token, options)
        try { test(f, uri, token) }
        finally { f.close(); f.context.contentResolver.call(uri, "remove", token, null) }
    }

    private class Fixture {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        private val json = NetworkModule.provideJson()
        private val client = NetworkModule.provideHttpClient(json)
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        private val settings = SettingsRepository(preferences, json, context)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val storage = File(context.cacheDir, "workspace/ownership-${UUID.randomUUID()}")
        private val cache = File(storage, "cache")
        val manager = GlobalFileTransferManager(context, api, ServerConnectionStateRepository(), object : TransferForeground {
            override fun start(id: String) = Unit
            override suspend fun awaitReady(id: String) = Unit
            override fun finished(id: String) = Unit
        }, scope,
            // Production delegates cache lifetime to Android. Give this fixture an explicit
            // retention policy so dismissal has an observable private-cache maintenance result.
            completedCache = TransferFileCache(cache, maxAgeMs = DAY_MS),
            localCatalogue = LocalDownloadStore(File(storage, "catalogue")),
        )
        suspend fun await(id: String) = withTimeout(10_000) {
            manager.transfers.first { items -> items.firstOrNull { it.id == id }?.active == false }.first { it.id == id }
        }
        fun stats(uri: Uri, token: String): Bundle = context.contentResolver.call(uri, "stats", token, null)!!
        fun expiredCacheEntry() = File(File(cache, UUID.randomUUID().toString()), "expired.bin").apply {
            check(parentFile!!.isDirectory || parentFile!!.mkdirs())
            writeBytes(byteArrayOf(7))
            check(setLastModified(System.currentTimeMillis() - 2 * DAY_MS))
        }
        suspend fun awaitMaintenance(expired: File) {
            // The scope also owns a permanent transfer collector; wait for the real pruning result.
            val pruned = withTimeoutOrNull(10_000) {
                while (expired.exists()) delay(10)
                true
            }
            assertTrue("Dismissal must prune the expired private cache file", pruned == true)
        }
        suspend fun close() {
            manager.transfers.value.filter { it.active }.forEach { manager.cancel(it.id) }
            withTimeout(10_000) { manager.transfers.first { it.none { item -> item.active } } }
            scope.cancel(); withTimeout(10_000) { scope.coroutineContext[Job]!!.join() }
            client.close(); storage.deleteRecursively()
        }
    }
}

private const val DAY_MS = 86_400_000L
