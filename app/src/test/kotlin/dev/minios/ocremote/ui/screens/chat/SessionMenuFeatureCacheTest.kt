package dev.minios.ocremote.ui.screens.chat

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.FeatureAvailability
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionMenuFeatureCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://menu-cache.example", null)

    private fun api(client: io.ktor.client.HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    @Test fun retiredConfigABAProbeCannotReplaceFreshAvailabilityInTheSharedDialogCache() = runBlocking {
        ServerProtocolRegistry.clear()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var epoch = 0L
        var reads = 0
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/config" -> {
                    assertEquals("/repo", request.headers["x-opencode-directory"])
                    val enabled = ++reads > 1
                    if (!enabled) {
                        entered.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                    }
                    FixtureResponse("""[{"info":{"experimental":{"schedules":$enabled}}}]""")
                }
                else -> error("Unexpected read: ${request.url.encodedPath}")
            }
        }
        try {
            fixtureClient(engine, json).use { client ->
                val api = api(client)
                val old = async { api.featureAvailability(conn, ApiFeature.SCHEDULES, "/repo", force = true, current = { epoch == 0L }) }
                withTimeout(5000) { entered.await() }
                epoch = 2 // Same endpoint/directory again, different configuration epoch.
                assertEquals(FeatureAvailability.AVAILABLE, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/repo", force = true))
                release.complete(Unit)
                try {
                    withTimeout(5000) { old.await() }
                    fail("Retired probe should be rejected before caching")
                } catch (_: CancellationException) {
                    assertTrue(old.isCancelled)
                }
                // Feature dialogs use this unforced path. An old DISABLED result must not poison it.
                assertEquals(FeatureAvailability.AVAILABLE, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/repo"))
                assertEquals(2, reads)
            }
        } finally { release.complete(Unit); ServerProtocolRegistry.clear() }
    }
}
