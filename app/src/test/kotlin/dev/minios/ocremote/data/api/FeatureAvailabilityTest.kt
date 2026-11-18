package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.FeatureAvailability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FeatureAvailabilityTest {
    @Test fun resource404DoesNotDisableTheFeature() {
        for (kind in listOf("ScheduleNotFoundError", "IntegrationNotFoundError", "IntegrationAttemptNotFoundError", "IntegrationMethodNotFoundError")) {
            assertEquals(FeatureAvailability.RESOURCE_NOT_FOUND, apiFailureAvailability(OpenCodeHttpException(404, kind = kind)))
        }
        assertEquals(FeatureAvailability.UNSUPPORTED, apiFailureAvailability(OpenCodeHttpException(404)))
    }
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://availability.example", null)
    private fun api(client: io.ktor.client.HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
        val dataStore = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(dataStore, json, context), MessageImageCache(context))
    }

    @Test fun experimentalFlagsRespectDocumentPrecedenceWithoutGuessingOldServerDefaults(): Unit = runBlocking {
        var version = "2.0.30"
        var documents = "[]"
        fixtureClient(FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"$version"}""") else FixtureResponse(documents)
        }, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertEquals(FeatureAvailability.UNKNOWN, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/p"))
            version = "2.2.4"
            assertEquals(FeatureAvailability.DISABLED, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/p"))
            documents = """[{"info":{"experimental":{"schedules":true}}},{"info":{"experimental":{"schedules":false}}}]"""
            assertEquals(FeatureAvailability.DISABLED, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/p"))
            documents = """[{"info":{"experimental":{"schedules":false}}},{"info":{"experimental":{"schedules":true}}}]"""
            assertEquals(FeatureAvailability.AVAILABLE, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/p"))
        }
    }

    @Test fun configurationChangeCannotBeUndoneByAnOlderInFlightObservation(): Unit = runBlocking {
        ServerProtocolRegistry.clear()
        var enabled = false
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var first = true
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.4"}""")
            else {
                val body = """[{"info":{"experimental":{"schedules":$enabled}}}]"""
                if (first) { first = false; started.complete(Unit); release.await() }
                FixtureResponse(body)
            }
        }
        try {
            fixtureClient(engine, json).use { client ->
                val api = api(client)
                val stale = async { api.featureAvailability(conn, ApiFeature.SCHEDULES, "/p") }
                started.await()
                enabled = true
                api.notifyServerCatalogChanged(conn)
                release.complete(Unit)
                assertEquals(FeatureAvailability.DISABLED, stale.await())
                assertEquals(FeatureAvailability.AVAILABLE, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/p"))
                enabled = false
                assertEquals(FeatureAvailability.AVAILABLE, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/p"))
                assertEquals(FeatureAvailability.DISABLED, api.featureAvailability(conn, ApiFeature.SCHEDULES, "/different-location"))
            }
        } finally { ServerProtocolRegistry.clear() }
    }

    @Test fun errorsKeepAuthenticationPolicyMissingResourcesAndOutagesDistinct() {
        assertEquals(FeatureAvailability.AUTHENTICATION_REQUIRED, apiFailureAvailability(ServerAuthenticationException(401)))
        assertEquals(FeatureAvailability.RESTRICTED, apiFailureAvailability(OpenCodeHttpException(403)))
        assertEquals(FeatureAvailability.RESTRICTED, apiFailureAvailability(OpenCodeHttpException(400, "integration_policy")))
        assertEquals(FeatureAvailability.RESOURCE_NOT_FOUND, apiFailureAvailability(OpenCodeHttpException(404, "SessionNotFoundError")))
        assertEquals(FeatureAvailability.UNSUPPORTED, apiFailureAvailability(OpenCodeHttpException(404)))
        assertEquals(FeatureAvailability.SERVICE_UNAVAILABLE, apiFailureAvailability(OpenCodeHttpException(503)))
        assertEquals(FeatureAvailability.NETWORK_UNAVAILABLE, apiFailureAvailability(java.net.UnknownHostException()))
        assertNull(apiFailureAvailability(java.io.IOException("Malformed JSON")))
        assertNull(apiFailureAvailability(IllegalArgumentException("Invalid form answer")))
    }
}
