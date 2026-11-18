package dev.minios.ocremote.ui.screens.server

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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpOAuthRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun terminalFailuresAllowAnotherAttemptAndKeepServerMessage() = runBlocking {
        for (failure in listOf("expired", "failed")) {
            ServerProtocolRegistry.clear()
            val json = Json { ignoreUnknownKeys = true }
            val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
            val store = object : DataStore<Preferences> {
                override val data = MutableStateFlow(emptyPreferences())
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                    transform(data.value).also { data.value = it }
            }
            var attempts = 0
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.2.4"}""")
                    "/api/mcp" -> FixtureResponse("""{"data":[{"name":"server","integrationID":"integration","status":{"status":"connected"}}]}""")
                    "/api/integration/integration" -> FixtureResponse("""{"data":{"id":"integration","methods":[{"id":"login","type":"oauth","label":"Login"}]}}""")
                    "/api/integration/integration/connect/oauth" -> {
                        attempts++
                        FixtureResponse("""{"data":{"attemptID":"$attempts","url":"https://example.com","mode":"auto"}}""")
                    }
                    "/api/integration/integration/connect/oauth/1" -> FixtureResponse("""{"data":{"status":"$failure","message":"reason from server"}}""")
                    "/api/integration/integration/connect/oauth/2" -> FixtureResponse("""{"data":{"status":"complete"}}""")
                    else -> error("Unexpected request: ${request.url}")
                }
            }
            try {
                fixtureClient(engine, json).use { client ->
                    val api = OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
                    val completed = Channel<Unit>(Channel.UNLIMITED)
                    val controller = McpOAuthController(this, api, ServerConnection("https://recovery.example", null),
                        { true }, { completed.trySend(Unit) })
                    controller.open("server", "/project")
                    val ready = withTimeout(5_000) { controller.state.first { !it.busy && it.methods.isNotEmpty() } }
                    controller.setActive(true)
                    controller.select(ready.methods.single())
                    withTimeout(5_000) { completed.receive() }
                    val failed = controller.state.value
                    assertEquals(failure, failed.status)
                    assertTrue(failed.error)
                    assertEquals("reason from server", failed.message)
                    assertNull(failed.challenge)
                    assertNull(failed.selected)
                    assertEquals(ready.methods, failed.methods)

                    controller.select(failed.methods.single())
                    withTimeout(5_000) { completed.receive() }
                    val success = controller.state.value
                    assertEquals(2, attempts)
                    assertEquals("complete", success.status)
                    assertFalse(success.error)
                    assertNull(success.message)
                    assertEquals("2", success.challenge?.attemptId)
                    controller.close()
                }
            } finally {
                ServerProtocolRegistry.clear()
            }
        }
    }
}
