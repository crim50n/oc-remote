package dev.minios.ocremote.data.voice

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real saved-server/HTTP health path; only the Android service dispatch is replaced by a fixture. */
class VoiceGlobalGatewayTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Fixture(
        val servers: ServerRepository,
        val connections: ServerConnectionStateRepository,
        val gateway: OpenCodeVoiceGlobalGateway,
        val app: VoiceAppTools,
        val server: ServerConfig,
        val engine: FixtureEngine,
    ) {
        var beforeHealth: suspend () -> Unit = {}
        var onServiceStart: () -> Unit = {}
        val commands = mutableListOf<Pair<String, String>>()
        val serviceStarts: Int get() = commands.size
    }

    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        ServerProtocolRegistry.clear()
        lateinit var fixture: Fixture
        val context = object : ContextWrapper(null) {
            override fun getCacheDir() = temporary.root
            override fun getFilesDir() = temporary.root
        }
        val commands = object : ServerConnectionCommands {
            override fun connect(serverId: String, onAdmissionFinished: (() -> Unit)?) {
                assertNull(onAdmissionFinished)
                fixture.commands += "connect" to serverId
                fixture.onServiceStart()
            }
            override fun disconnect(serverId: String, onProcessed: (() -> Unit)?) {
                assertNull(onProcessed)
                fixture.commands += "disconnect" to serverId
                fixture.onServiceStart()
            }
        }
        val store = object : DataStore<Preferences> {
            private val mutex = Mutex()
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                mutex.withLock { transform(data.value).also { data.value = it } }
        }
        val json = Json { ignoreUnknownKeys = true }
        var healthReads = 0
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse(status = 404)
                "/global/health" -> {
                    // The first health response negotiates V1; subsequent reads are the actual health check.
                    if (++healthReads > 1) fixture.beforeHealth()
                    FixtureResponse("""{"healthy":true}""")
                }
                else -> error("Unexpected HTTP operation: " + request.method + " " + request.url.encodedPath)
            }
        }
        val client = fixtureClient(engine, json)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settings = SettingsRepository(store, json, context)
            val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
            val servers = ServerRepository(store, api, json)
            val server = servers.addServer("https://voice-connect.invalid", username = "fixture-user",
                password = "fixture-password", name = "Saved server")
                .copy(isHealthy = false, lastConnected = 42L)
            servers.updateServer(server, server.localConnectionRevision)
            val connections = ServerConnectionStateRepository().apply {
                updateConfigurations(servers.servers.first())
            }
            val gateway = OpenCodeVoiceGlobalGateway(context, servers, connections,
                LocalServerManager(context, json), settings, commands)
            val events = ServerEventStore(scope)
            val reads = VoiceAppReadTools(api, servers, events, connections)
            val app = VoiceAppTools(servers, events, settings, VoiceAppLocationHub(),
                VoiceAppNavigation(), reads)
            fixture = Fixture(servers, connections, gateway, app, server, engine)
            withTimeout(5_000) { block(fixture) }
        } finally {
            scope.cancel()
            client.close()
            ServerProtocolRegistry.clear()
        }
    }

    @Test fun successfulHealthMetadataUpdateDoesNotRejectSavedDisconnectedServer() = runBlocking {
        fixture { f ->
            assertTrue(f.connections.connectedServerIds.value.isEmpty())
            assertTrue(f.connections.connectingServerIds.value.isEmpty())
            assertTrue(f.gateway.health(f.server.id))
            val updated = requireNotNull(f.servers.getServer(f.server.id))
            assertTrue(updated.isHealthy)
            assertTrue(requireNotNull(updated.lastConnected) > 42L)
            assertNotEquals(f.server, updated)
            assertEquals(ServerConnection.from(f.server.url, f.server.username, f.server.password),
                ServerConnection.from(updated.url, updated.username, updated.password))
            assertFalse(requireNotNull(f.gateway.server(f.server.id)).connected)
        }
    }

    @Test fun applicationToolsDisconnectAndReconnectSavedServerWithoutAnOriginalCodingTarget() = runBlocking {
        fixture { f ->
            val actions = VoiceGlobalActions(f.gateway) { true }
            val args = buildJsonObject { put("server_id", f.server.id) }
            var request = 0
            suspend fun perform(name: String) = withContext(VoiceRouteContext("gateway-request-" + ++request)) {
                Json.parseToJsonElement(f.app.execute(name, args, defaultServerId = null, global = actions,
                    grant = VoiceAssistantGrant(VoiceAssistantScope.APPLICATION))).jsonObject
            }

            f.onServiceStart = { f.connections.updateConnectedServerIds(setOf(f.server.id)) }
            assertEquals("connected", perform("connect_server")["state"]?.jsonPrimitive?.content)
            f.onServiceStart = { f.connections.updateConnectedServerIds(emptySet()) }
            assertEquals("disconnected", perform("disconnect_server")["state"]?.jsonPrimitive?.content)
            f.onServiceStart = { f.connections.updateConnectedServerIds(setOf(f.server.id)) }
            assertEquals("connected", perform("connect_server")["state"]?.jsonPrimitive?.content)
            assertEquals(listOf("connect" to f.server.id, "disconnect" to f.server.id, "connect" to f.server.id),
                f.commands)
            assertTrue(f.engine.requests.all { it.url.encodedPath in setOf("/api/info", "/global/health") })
        }
    }

    @Test fun healthCannotAuthorizeChangedEndpointOrCredentials() = runBlocking {
        for (change in listOf<(ServerConfig) -> ServerConfig>(
            { it.copy(url = "https://voice-replacement.invalid") },
            { it.copy(username = "replacement-user") },
            { it.copy(password = "replacement-password") },
        )) fixture { f ->
            val replacement = change(f.server)
            f.beforeHealth = { f.servers.updateServer(replacement, f.server.localConnectionRevision) }
            assertFalse(f.gateway.health(f.server.id))
            val saved = requireNotNull(f.servers.getServer(f.server.id))
            assertNotEquals(f.server.localConnectionRevision, saved.localConnectionRevision)
            assertEquals(replacement.copy(lastConnected = null, localConnectionRevision = saved.localConnectionRevision), saved)
            assertTrue(f.connections.connectedServerIds.value.isEmpty())
        }
    }

    @Test fun harmlessRenameDuringHealthPreservesConnectionIdentity() = runBlocking {
        fixture { f ->
            f.beforeHealth = {
                f.servers.updateServer(f.server.copy(name = "Renamed server", autoConnect = true), f.server.localConnectionRevision)
            }
            assertTrue(f.gateway.health(f.server.id))
            val saved = requireNotNull(f.servers.getServer(f.server.id))
            assertEquals("Renamed server", saved.name)
            assertTrue(saved.autoConnect)
            assertTrue(saved.isHealthy)
        }
    }

    @Test fun newSavedProfileStartsBeforeTheStoppedServiceHasRegisteredItsConfiguration() = runBlocking {
        fixture { f ->
            val added = f.servers.addServer("https://voice-new-profile.invalid", username = "",
                name = "New saved server")
            val before = requireNotNull(f.gateway.server(added.id))
            assertFalse(before.connected)
            assertFalse(before.connecting)
            val saved = f.servers.servers.first()
            f.onServiceStart = {
                f.connections.updateConfigurations(saved)
                f.connections.updateConnectedServerIds(setOf(added.id))
            }
            val actions = VoiceGlobalActions(f.gateway) { true }
            val result = Json.parseToJsonElement(actions.execute("connect_server",
                buildJsonObject { put("server_id", added.id) })).jsonObject
            assertEquals("connected", result["state"]?.jsonPrimitive?.content)
            assertEquals(1, f.serviceStarts)
            val after = requireNotNull(f.gateway.server(added.id))
            assertNotEquals(before.configurationEpoch, after.configurationEpoch)
            assertTrue(before.sameConfiguration(after))
        }
    }

    @Test fun anotherProfileAtTheSameUrlDoesNotBlockConnect() = runBlocking {
        fixture { f ->
            val selected = f.servers.addServer(f.server.url, username = "selected-user", password = "selected-password")
            f.connections.updateConfigurations(f.servers.servers.first())
            val target = requireNotNull(f.gateway.server(selected.id))
            assertFalse(target.connected)
            assertFalse(target.connecting)

            f.connections.updateConnectingServerIds(setOf(f.server.id))
            assertTrue(f.gateway.connect(target))
            f.connections.updateConnectingServerIds(emptySet())
            f.connections.updateConnectedServerIds(setOf(f.server.id))
            assertTrue(f.gateway.connect(target))
            assertTrue(f.gateway.disconnect(target))

            assertEquals(listOf("connect" to selected.id, "connect" to selected.id, "disconnect" to selected.id),
                f.commands)
            assertEquals(setOf(f.server.id), f.connections.connectedServerIds.value)
        }
    }

    @Test fun changedSavedProfileDoesNotInheritOldEndpointStatusOrRequireItsCachedConfiguration() = runBlocking {
        fixture { f ->
            f.connections.updateConnectedServerIds(setOf(f.server.id))
            f.connections.updateConnectingServerIds(setOf(f.server.id))
            val replacement = f.server.copy(url = "https://voice-changed-profile.invalid",
                username = "changed-user", password = "changed-password")
            f.servers.updateServer(replacement, f.server.localConnectionRevision)
            val before = requireNotNull(f.gateway.server(f.server.id))
            assertFalse(before.connected)
            assertFalse(before.connecting)
            val saved = f.servers.servers.first()
            f.onServiceStart = {
                f.connections.updateConfigurations(saved)
                f.connections.updateConnectingServerIds(emptySet())
                f.connections.updateConnectedServerIds(setOf(f.server.id))
            }
            val actions = VoiceGlobalActions(f.gateway) { true }
            val result = Json.parseToJsonElement(actions.execute("connect_server",
                buildJsonObject { put("server_id", f.server.id) })).jsonObject
            assertEquals("connected", result["state"]?.jsonPrimitive?.content)
            assertEquals(1, f.serviceStarts)
            assertTrue(before.sameConfiguration(requireNotNull(f.gateway.server(f.server.id))))
        }
    }

    @Test fun capturedSavedIdentityCannotDispatchAfterEndpointOrCredentialsAreReplaced() = runBlocking {
        fixture { f ->
            val expected = requireNotNull(f.gateway.server(f.server.id))
            f.servers.updateServer(f.server.copy(password = "replacement-password"), f.server.localConnectionRevision)
            assertFalse(f.gateway.connect(expected))
            assertFalse(f.gateway.disconnect(expected))
            assertEquals(0, f.serviceStarts)
        }
    }

    @Test fun retiredVoiceAdmissionCannotDispatchEitherCommand() = runBlocking {
        fixture { f ->
            val expected = requireNotNull(f.gateway.server(f.server.id))
            withContext(VoiceAdmissionContext { false }) {
                val connect = runCatching { f.gateway.connect(expected) }.exceptionOrNull()
                val disconnect = runCatching { f.gateway.disconnect(expected) }.exceptionOrNull()
                assertEquals(VoiceDelegationFailure.Reason.NEW_INPUT_BEFORE_ADMISSION,
                    (connect as? VoiceDelegationFailure)?.reason)
                assertEquals(VoiceDelegationFailure.Reason.NEW_INPUT_BEFORE_ADMISSION,
                    (disconnect as? VoiceDelegationFailure)?.reason)
            }
            assertEquals(0, f.serviceStarts)
        }
    }

    @Test fun savedConfigurationBindingNeverPrintsAddressOrCredentials() = runBlocking {
        fixture { f ->
            val state = requireNotNull(f.gateway.server(f.server.id))
            val printed = state.toString()
            for (secret in listOf(f.server.url, f.server.username, requireNotNull(f.server.password))) {
                assertFalse(printed, printed.contains(secret))
                assertFalse(requireNotNull(state.configuration).toString().contains(secret))
            }
            assertTrue(printed.contains("redacted"))
        }
    }
}
