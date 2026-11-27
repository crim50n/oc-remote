package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.sync.SyncServer
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.screens.home.ServerFormController
import dev.minios.ocremote.ui.screens.home.ServerFormSaveStatus
import dev.minios.ocremote.ui.screens.home.ServerFormValues
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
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
    fun `verified runtime credentials update only the exact canonical profile and retain its rename`() = runBlocking {
        val local = original.copy(url = LocalServerManager.LOCAL_SERVER_URL)
        withFixture(FixtureResponse(), local) { fixture ->
            val server = fixture.server
            val renamed = fixture.repository.updateServer(server.copy(name = "Renamed runtime"), server.localConnectionRevision)
            val duplicate = fixture.repository.addServer(local.url, password = "other")
            assertTrue(runCatching {
                fixture.repository.updateStartedLocalCredentials(duplicate, "opencode", "new")
            }.exceptionOrNull() is StaleServerProfileException)
            val updated = fixture.repository.updateStartedLocalCredentials(server, "opencode", "generated")
            assertEquals(renamed.name, updated.name)
            assertEquals(server.id, updated.id)
            assertNotEquals(server.localConnectionRevision, updated.localConnectionRevision)
            assertEquals(duplicate, fixture.repository.getServer(duplicate.id))
            assertTrue(runCatching {
                fixture.repository.updateStartedLocalCredentials(server, "opencode", "stale")
            }.exceptionOrNull() is StaleServerProfileException)
            assertEquals(updated, fixture.repository.getServer(server.id))
        }
    }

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
                fixture.repository.updateServer(renamed, fixture.server.localConnectionRevision)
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
    fun `rename from an open form preserves a newer health result`() = runBlocking {
        withFixture(FixtureResponse("""{"healthy":true}"""), original.copy(isHealthy = false)) { fixture ->
            fixture.releaseHealth.complete(Unit)
            assertTrue(fixture.repository.checkHealth(fixture.server).getOrThrow().healthy)
            val checked = requireNotNull(fixture.repository.getServer(fixture.server.id))
            val saved = fixture.repository.updateServer(
                fixture.server.copy(name = "Saved after health check"),
                fixture.server.localConnectionRevision,
            )
            assertEquals(checked.copy(name = "Saved after health check"), saved)
        }
    }

    @Test
    fun `failed in flight check marks current connection unhealthy without reverting metadata or last success`() = runBlocking {
        withFixture(FixtureResponse(status = 503)) { fixture ->
            coroutineScope {
                val pending = async { fixture.repository.checkHealth(fixture.server) }
                fixture.healthStarted.await()

                val renamed = fixture.server.copy(name = "Renamed while checking", autoConnect = true)
                fixture.repository.updateServer(renamed, fixture.server.localConnectionRevision)
                fixture.releaseHealth.complete(Unit)

                assertTrue(pending.await().isFailure)
                assertEquals(renamed.copy(isHealthy = false), fixture.repository.getServer(renamed.id))
            }
        }
    }

    @Test
    fun `open edit submits original revision and reports rejection after sync clears password`() = runBlocking {
        withFixture(FixtureResponse("""{"healthy":true}""")) { fixture ->
            coroutineScope {
                val server = fixture.server
                val failures = mutableListOf<Exception>()
                val form = ServerFormController(this, { original, submitted ->
                    val captured = requireNotNull(original)
                    // Model callers that build a new config from form fields rather than copying it.
                    val edited = ServerConfig(
                        id = captured.id, url = submitted.url, username = submitted.username,
                        password = submitted.password, name = submitted.name, autoConnect = submitted.autoConnect,
                    )
                    fixture.repository.updateServer(edited, expectedRevision = captured.localConnectionRevision)
                }, { failures += it })
                form.open(server)
                val remote = SyncServer(server.id, server.url, name = server.name, username = server.username)
                val clearedPreferences = fixture.dataStore.edit {
                    fixture.repository.replaceSyncServersTo(it, listOf(remote), emptyMap(), passwordsAuthoritative = true)
                }
                val cleared = requireNotNull(fixture.repository.getServer(server.id))
                val values = ServerFormValues("Stale rename", server.url, server.username, requireNotNull(server.password), false)
                form.submit(form.state.value.generation, values)
                val rejected = form.state.first { it.saveStatus == ServerFormSaveStatus.ERROR }
                assertTrue(rejected.visible)
                assertFalse(rejected.isSaving)
                assertEquals(server.localConnectionRevision, rejected.editingServer?.localConnectionRevision)
                assertTrue(failures.single() is StaleServerProfileException)
                assertEquals(clearedPreferences, fixture.dataStore.data.first())
                assertEquals(cleared, fixture.repository.getServer(server.id))
                assertNull(cleared.password)

                form.open(cleared)
                form.submit(form.state.value.generation, values.copy(name = "Fresh edit", password = "new-explicit"))
                form.state.first { it.saveStatus == ServerFormSaveStatus.SUCCESS }
                val saved = requireNotNull(fixture.repository.getServer(server.id))
                assertEquals("Fresh edit", saved.name)
                assertEquals("new-explicit", saved.password)
                assertNotEquals(cleared.localConnectionRevision, saved.localConnectionRevision)
            }
        }
    }

    @Test
    fun `in flight health success does not update a readded identical server ID`() = runBlocking {
        withFixture(FixtureResponse("""{"healthy":true}""")) { fixture ->
            coroutineScope {
                val old = fixture.server
                val pending = async { fixture.repository.checkHealth(old) }
                fixture.healthStarted.await()
                fixture.repository.deleteServer(old.id)
                val restored = SyncServer(old.id, old.url, name = old.name, username = old.username)
                fixture.dataStore.edit {
                    fixture.repository.replaceSyncServersTo(it, listOf(restored),
                        mapOf(old.id to requireNotNull(old.password)), passwordsAuthoritative = true)
                }
                val readded = requireNotNull(fixture.repository.getServer(old.id))
                assertNotEquals(old.localConnectionRevision, readded.localConnectionRevision)
                assertFalse(readded.isHealthy)
                assertNull(readded.lastConnected)
                fixture.releaseHealth.complete(Unit)

                assertTrue(pending.await().exceptionOrNull() is StaleServerProfileException)
                assertEquals(readded, fixture.repository.getServer(old.id))
            }
        }
    }

    @Test
    fun `legacy server revision is persisted once without replacing configuration`() = runBlocking {
        withFixture(FixtureResponse("""{"healthy":true}""")) { fixture ->
            val key = stringPreferencesKey("servers")
            fixture.dataStore.edit { preferences ->
                preferences[key] = """[{"id":"legacy","url":"https://legacy.test","password":"fixture-secret","lastConnected":42,"isHealthy":true}]"""
            }

            val migrated = requireNotNull(fixture.repository.getServer("legacy"))
            val revision = requireNotNull(migrated.localConnectionRevision)
            assertEquals(revision, UUID.fromString(revision).toString())
            val persisted = requireNotNull(fixture.dataStore.data.first()[key])
            assertEquals(migrated, Json.decodeFromString<List<ServerConfig>>(persisted).single())
            assertEquals("fixture-secret", migrated.password)
            assertEquals(42L, migrated.lastConnected)
            assertTrue(migrated.isHealthy)
            assertEquals(revision, fixture.reopen().getServer("legacy")?.localConnectionRevision)
        }
    }

    @Test
    fun `sync metadata preserves revision but password removal and readding the same ID rotate it`() = runBlocking {
        withFixture(FixtureResponse("""{"healthy":true}""")) { fixture ->
            val original = fixture.server
            val remote = SyncServer(original.id, original.url, name = "Sync rename", username = original.username)
            val metadata = fixture.dataStore.edit {
                fixture.repository.replaceSyncServersTo(it, listOf(remote), emptyMap(), passwordsAuthoritative = false)
            }
            val renamed = requireNotNull(fixture.reopen().getServer(original.id))
            assertEquals(remote.name, renamed.name)
            assertEquals(original.password, renamed.password)
            assertEquals(original.localConnectionRevision, renamed.localConnectionRevision)
            assertFalse(Json.encodeToString(fixture.repository.syncServersSnapshotFrom(metadata))
                .contains(requireNotNull(original.localConnectionRevision)))

            fixture.dataStore.edit {
                fixture.repository.replaceSyncServersTo(it, listOf(remote), emptyMap(), passwordsAuthoritative = true)
            }
            val cleared = requireNotNull(fixture.reopen().getServer(original.id))
            assertNull(cleared.password)
            assertNotEquals(original.localConnectionRevision, cleared.localConnectionRevision)

            fixture.dataStore.edit {
                fixture.repository.replaceSyncServersTo(it, emptyList(), emptyMap(), passwordsAuthoritative = true)
            }
            assertNull(fixture.reopen().getServer(original.id))
            fixture.dataStore.edit {
                fixture.repository.importSyncServersTo(it, listOf(remote), emptyMap())
            }
            val readded = requireNotNull(fixture.reopen().getServer(original.id))
            assertEquals(cleared.id, readded.id)
            assertEquals(cleared.url, readded.url)
            assertEquals(cleared.username, readded.username)
            assertNull(readded.password)
            assertNotEquals(cleared.localConnectionRevision, readded.localConnectionRevision)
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

                val committed = fixture.repository.updateServer(replacement, fixture.server.localConnectionRevision)
                assertTrue(fixture.repository.checkHealth(committed).getOrThrow().healthy)
                val checkedReplacement = requireNotNull(fixture.repository.getServer(replacement.id))
                assertNotEquals(fixture.server.localConnectionRevision, checkedReplacement.localConnectionRevision)
                assertEquals(
                    replacement.copy(isHealthy = true, lastConnected = checkedReplacement.lastConnected,
                        localConnectionRevision = checkedReplacement.localConnectionRevision),
                    checkedReplacement,
                )
                assertTrue(requireNotNull(checkedReplacement.lastConnected) > 42L)

                fixture.releaseHealth.complete(Unit)
                assertTrue(pending.await().exceptionOrNull() is StaleServerProfileException)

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
        val dataStore: DataStore<Preferences>,
        val reopen: () -> ServerRepository,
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
            dataStore.edit { it[stringPreferencesKey("servers")] = json.encodeToString(listOf(server)) }
            withTimeout(5_000) {
                block(Fixture(repository, server, healthStarted, releaseHealth, dataStore,
                    reopen = { ServerRepository(dataStore, api, json) }))
            }
        } finally {
            releaseHealth.complete(Unit)
            client.close()
            ServerProtocolRegistry.clear()
        }
    }
}
