package dev.minios.ocremote.data.repository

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
import dev.minios.ocremote.domain.model.ServerConfig
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ServerRepositoryHealthRaceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val original = ServerConfig(
        id = "server",
        url = "https://health-a.example",
        username = "old-user",
        password = "old-password",
        name = "Original name",
        lastConnected = 42L,
        isHealthy = true,
    )

    @Test
    fun `delayed unhealthy response cannot undo newer endpoint or credentials and health`() = runBlocking {
        for (replacement in replacements()) {
            checkReplacementSurvives(replacement, FixtureResponse("""{"healthy":false}"""))
        }
    }

    @Test
    fun `delayed health failure cannot undo newer endpoint or credentials and health`() = runBlocking {
        for (replacement in replacements()) {
            checkReplacementSurvives(replacement, FixtureResponse(status = 503))
        }
    }

    @Test
    fun `successful in flight check updates health without reverting rename or autoconnect`() = runBlocking {
        withFixture(FixtureResponse("""{"healthy":true}"""), original.copy(isHealthy = false)) { fixture ->
            coroutineScope {
                val pending = async { fixture.repository.checkHealth(fixture.server) }
                fixture.healthStarted.await()

                val renamed = fixture.server.copy(name = "Renamed while checking", autoConnect = true)
                fixture.repository.updateServer(renamed)
                fixture.releaseHealth.complete(Unit)

                assertTrue(pending.await().getOrThrow().healthy)
                val saved = requireNotNull(fixture.repository.getServer(renamed.id))
                assertTrue(saved.isHealthy)
                assertNotNull(saved.lastConnected)
                assertTrue(requireNotNull(saved.lastConnected) > 42L)
                assertEquals(renamed.copy(isHealthy = true, lastConnected = saved.lastConnected), saved)
            }
        }
    }

    @Test
    fun `failed in flight check marks current connection unhealthy without reverting metadata or last success`() = runBlocking {
        withFixture(FixtureResponse(status = 503)) { fixture ->
            coroutineScope {
                val pending = async { fixture.repository.checkHealth(fixture.server) }
                fixture.healthStarted.await()

                val renamed = fixture.server.copy(name = "Renamed while checking", autoConnect = true)
                fixture.repository.updateServer(renamed)
                fixture.releaseHealth.complete(Unit)

                assertTrue(pending.await().isFailure)
                assertEquals(renamed.copy(isHealthy = false), fixture.repository.getServer(renamed.id))
            }
        }
    }

    // Exercise each part of connection identity independently, including credentials at the same URL.
    private fun replacements(): List<ServerConfig> = listOf(
        original.copy(url = "https://health-b.example"),
        original.copy(username = "new-user"),
        original.copy(password = "new-password"),
    ).map { it.copy(name = "Replacement name", autoConnect = true, isHealthy = false) }

    private suspend fun checkReplacementSurvives(configuration: ServerConfig, oldResponse: FixtureResponse) {
        withFixture(oldResponse) { fixture ->
            val replacement = configuration.copy(id = fixture.server.id)
            coroutineScope {
                val pending = async { fixture.repository.checkHealth(fixture.server) }
                fixture.healthStarted.await()

                fixture.repository.updateServer(replacement)
                assertTrue(fixture.repository.checkHealth(replacement).getOrThrow().healthy)
                val checkedReplacement = requireNotNull(fixture.repository.getServer(replacement.id))
                assertEquals(
                    replacement.copy(isHealthy = true, lastConnected = checkedReplacement.lastConnected),
                    checkedReplacement,
                )
                assertTrue(requireNotNull(checkedReplacement.lastConnected) > 42L)

                fixture.releaseHealth.complete(Unit)
                val oldResult = pending.await()
                if (oldResponse.status == 200) assertFalse(oldResult.getOrThrow().healthy)
                else assertTrue(oldResult.isFailure)

                assertEquals(
                    "Late health result must not overwrite the newly checked configuration",
                    checkedReplacement,
                    fixture.repository.getServer(replacement.id),
                )
            }
        }
    }

    private data class Fixture(
        val repository: ServerRepository,
        val server: ServerConfig,
        val healthStarted: CompletableDeferred<Unit>,
        val releaseHealth: CompletableDeferred<Unit>,
    )

    private suspend fun withFixture(
        oldResponse: FixtureResponse,
        initial: ServerConfig = original,
        block: suspend (Fixture) -> Unit,
    ) {
        ServerProtocolRegistry.clear()
        val json = Json { ignoreUnknownKeys = true }
        val context = object : ContextWrapper(null) {
            override fun getCacheDir(): File = temporaryFolder.root
        }
        val dataStore = object : DataStore<Preferences> {
            private val mutex = Mutex()
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                mutex.withLock { transform(data.value).also { data.value = it } }
        }
        val healthStarted = CompletableDeferred<Unit>()
        val releaseHealth = CompletableDeferred<Unit>()
        val connection = ServerConnection.from(initial.url, initial.username, initial.password)
        val oldHealthRequests = AtomicInteger()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse(status = 404)
                "/global/health" -> {
                    // V1 negotiation makes the first health request. Gate the real health read,
                    // after protocol discovery, so a failure here exercises checkHealth's catch path.
                    val oldConnection = request.url.toString() == "${connection.baseUrl}/global/health" &&
                        request.headers[HttpHeaders.Authorization] == connection.authHeader
                    if (oldConnection && oldHealthRequests.incrementAndGet() == 2) {
                        healthStarted.complete(Unit)
                        releaseHealth.await()
                        oldResponse
                    } else FixtureResponse("""{"healthy":true}""")
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }
        val client = fixtureClient(engine, json)
        try {
            val settings = SettingsRepository(dataStore, json, context)
            val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
            val repository = ServerRepository(dataStore, api, json)
            val server = repository.addServer(initial.url, initial.username, initial.password, initial.name)
                .copy(lastConnected = initial.lastConnected, isHealthy = initial.isHealthy)
            repository.updateServer(server)
            withTimeout(5_000) {
                block(Fixture(repository, server, healthStarted, releaseHealth))
            }
        } finally {
            releaseHealth.complete(Unit)
            client.close()
            ServerProtocolRegistry.clear()
        }
    }
}
