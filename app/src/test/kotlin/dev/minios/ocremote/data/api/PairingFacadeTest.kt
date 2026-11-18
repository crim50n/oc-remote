package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PairingFacadeTest {
    private val context = ContextWrapper(null)
    private val store = object : DataStore<Preferences> {
        override val data = flowOf(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = error("No persistence during pairing")
    }

    @Test fun `public facade uses HTTPS link origin despite unused invalid server field`(): Unit = runBlocking {
        val shared = fixtureClient(FixtureEngine { error("Shared authenticated transport must not redeem pairing") }, Json)
        val requests = mutableListOf<String>()
        val clients = object : PairingClientFactory() {
            override fun create() = HttpClient(FixtureEngine { request ->
                requests += request.url.toString()
                assertNull(request.headers["Authorization"])
                FixtureResponse("""{"token":"fixture_token"}""")
            }) { followRedirects = false }
        }
        try {
            val api = OpenCodeApi(shared, Json, SettingsRepository(store, Json, context), MessageImageCache(context), clients)
            for (unused in listOf("http://", "not a URL", "http://remote.invalid")) {
                val credentials = api.redeemPairingLink("https://pair.example/auth/connect/code", unused)
                assertEquals("https://pair.example", credentials.url)
                assertEquals("fixture_token", credentials.password)
            }
            assertEquals(List(3) { "https://pair.example/auth/connect/code" }, requests)
        } finally { shared.close() }
    }

    @Test fun `code-only invalid target is typed and rejected before client creation`(): Unit = runBlocking {
        val shared = fixtureClient(FixtureEngine { error("No network expected") }, Json)
        val clients = object : PairingClientFactory() {
            override fun create(): HttpClient = error("Invalid input must fail before engine creation")
        }
        try {
            val api = OpenCodeApi(shared, Json, SettingsRepository(store, Json, context), MessageImageCache(context), clients)
            val targets = listOf("http://", "invalid origin") + if (BuildConfig.IS_PLAY) listOf("http://remote.invalid") else emptyList()
            for (target in targets) {
                val error = runCatching { api.redeemPairingLink("code", target) }.exceptionOrNull()
                assertTrue(error is PairingException)
                assertEquals(PairingFailure.INVALID_INPUT, (error as PairingException).reason)
                assertNull(error.cause)
            }
        } finally { shared.close() }
    }
}
