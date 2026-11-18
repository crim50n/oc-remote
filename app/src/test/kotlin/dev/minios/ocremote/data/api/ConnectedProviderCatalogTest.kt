package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConnectedProviderCatalogTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private fun api(client: io.ktor.client.HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    @Test fun warmedLegacyInstanceStillDiscoversNewCredentialThroughScopedCatalog() = runBlocking {
        val conn = ServerConnection("https://legacy-connected-catalog.example", null)
        var connectedXai = false
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/config/providers" -> FixtureResponse("""{"providers":[{"id":"openai","name":"OpenAI","models":{"chat":{"id":"chat","name":"Chat"}}}],"default":{"openai":"chat"}}""")
                "/provider" -> {
                    assertEquals("/session-project", request.url.parameters["directory"])
                    assertEquals("wrk_remote", request.url.parameters["workspace"])
                    assertEquals("/session-project", request.headers["x-opencode-directory"])
                    val connected = if (connectedXai) "\"openai\",\"xai\"" else "\"openai\""
                    FixtureResponse("""{"all":[
                        {"id":"openai","name":"OpenAI","models":{"chat":{"id":"chat","name":"Chat"}}},
                        {"id":"xai","name":"xAI","models":{"grok":{"id":"grok","name":"Grok"}}},
                        {"id":"unconnected","name":"Unconnected","models":{"other":{"id":"other","name":"Other"}}}
                        ],"connected":[$connected],"default":{"openai":"chat","xai":"grok","unconnected":"other"}}""")
                }
                else -> error("Unexpected request ${request.method} ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            assertEquals(listOf("openai"), api.getProviders(conn, "/session-project", "wrk_remote").providers.map { it.id })
            connectedXai = true
            val refreshed = api.getProviders(conn, "/session-project", "wrk_remote")
            assertEquals(listOf("openai", "xai"), refreshed.providers.map { it.id })
            assertEquals(setOf("grok"), refreshed.providers.single { it.id == "xai" }.models.keys)
            assertEquals(mapOf("openai" to "chat", "xai" to "grok"), refreshed.default)
            assertFalse(engine.requests.any { it.url.encodedPath == "/config/providers" || it.method != io.ktor.http.HttpMethod.Get })
        }
    }

    @Test fun v2KeepsReleasedProviderModelRoutesAndLocationScope() = runBlocking {
        val conn = ServerConnection("https://v2-connected-catalog.example", null)
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/provider" -> {
                    assertEquals("/session-project", request.headers["x-opencode-directory"])
                    FixtureResponse("""{"data":[{"id":"xai","name":"xAI","activation":"enabled"}]}""")
                }
                "/api/model" -> FixtureResponse("""{"data":[{"id":"grok","providerID":"xai","name":"Grok","enabled":true}]}""")
                "/api/model/default" -> FixtureResponse("""{"data":{"id":"grok","providerID":"xai"}}""")
                else -> error("Unexpected legacy route on V2")
            }
        }
        fixtureClient(engine, json).use { client ->
            assertEquals(listOf("xai"), api(client).getProviders(conn, "/session-project").providers.map { it.id })
        }
    }
}
