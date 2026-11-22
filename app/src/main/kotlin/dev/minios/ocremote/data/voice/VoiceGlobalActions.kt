package dev.minios.ocremote.data.voice

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.service.OpenCodeConnectionService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Saved connection identity is opaque: health timestamps and service registration are not identity. */
class VoiceGlobalServerConfiguration internal constructor(private val connection: ServerConnection) {
    internal fun matches(server: ServerConfig) =
        connection == ServerConnection.from(server.url, server.username, server.password)
    override fun equals(other: Any?) = other is VoiceGlobalServerConfiguration && connection == other.connection
    override fun hashCode() = connection.hashCode()
    override fun toString() = "VoiceGlobalServerConfiguration(redacted)"
}

data class VoiceGlobalServer(
    val id: String, val name: String, val connected: Boolean, val connecting: Boolean,
    val configurationEpoch: Long,
    val configuration: VoiceGlobalServerConfiguration? = null,
) {
    internal fun sameConfiguration(other: VoiceGlobalServer): Boolean = id == other.id &&
        if (configuration != null || other.configuration != null)
            configuration != null && configuration == other.configuration
        else configurationEpoch == other.configurationEpoch
}
data class VoiceRuntimeInfo(
    val supported: Boolean, val installed: Boolean, val running: Boolean,
    val busy: Boolean, val channel: String?, val version: String?,
)

/** Unit-testable facade of the existing service, server repository and local-runtime controller. */
interface VoiceGlobalGateway {
    suspend fun server(id: String): VoiceGlobalServer?
    suspend fun health(id: String): Boolean
    suspend fun connect(id: String): Boolean
    suspend fun disconnect(id: String): Boolean
    suspend fun connect(expected: VoiceGlobalServer): Boolean = connect(expected.id)
    suspend fun disconnect(expected: VoiceGlobalServer): Boolean = disconnect(expected.id)
    suspend fun runtime(): VoiceRuntimeInfo
    suspend fun startLocal(): Boolean
    suspend fun stopLocal(): Boolean
}

@Singleton
class OpenCodeVoiceGlobalGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val servers: ServerRepository,
    private val connections: ServerConnectionStateRepository,
    private val local: LocalServerManager,
    private val settings: SettingsRepository,
) : VoiceGlobalGateway {
    private suspend fun config(id: String) = servers.servers.first().singleOrNull { it.id == id }
    override suspend fun server(id: String): VoiceGlobalServer? {
        val cfg = config(id) ?: return null
        val conn = ServerConnection.from(cfg.url, cfg.username, cfg.password)
        val revision = connections.connectionSnapshot(id, conn)
        // A stopped service may remember an older profile. Saved profiles still exist and may start,
        // but the old endpoint's connected/connecting flags must never describe the new profile.
        return VoiceGlobalServer(id, (cfg.name?.takeIf(String::isNotBlank) ?: cfg.host).take(120),
            revision.matchesConfiguration && revision.connected,
            revision.matchesConfiguration && id in connections.connectingServerIds.value,
            revision.configurationRevision, VoiceGlobalServerConfiguration(conn))
    }
    override suspend fun health(id: String): Boolean {
        val cfg = config(id) ?: return false
        val identity = VoiceGlobalServerConfiguration(ServerConnection.from(cfg.url, cfg.username, cfg.password))
        // checkHealth updates isHealthy/lastConnected itself; compare connection identity, not that metadata.
        return servers.checkHealth(cfg).getOrNull()?.healthy == true &&
            config(id)?.let(identity::matches) == true
    }
    override suspend fun connect(id: String) = connectSaved(id, null)
    override suspend fun connect(expected: VoiceGlobalServer) = connectSaved(expected.id, expected)
    private suspend fun connectSaved(id: String, expected: VoiceGlobalServer?): Boolean {
        val cfg = config(id) ?: return false
        if (expected != null && expected.configuration?.matches(cfg) != true) return false
        val identity = VoiceGlobalServerConfiguration(ServerConnection.from(cfg.url, cfg.username, cfg.password))
        val all = servers.servers.first()
        if (all.any {
            it.id != id && normalizeServerUrl(it.url) == normalizeServerUrl(cfg.url) &&
                connections.connectionSnapshot(it.id, ServerConnection.from(it.url, it.username, it.password))
                    .matchesConfiguration &&
                (it.id in connections.connectedServerIds.value || it.id in connections.connectingServerIds.value)
        }) return false
        if (config(id)?.let(identity::matches) != true) return false
        voiceRequireCurrentAdmission()
        // Same intent as HomeViewModel.connectToServer. The native service revalidates the saved
        // identity after its own configuration load; its stale cache is not a start precondition here.
        val intent = Intent(context, OpenCodeConnectionService::class.java).apply {
            putExtra("server_id", cfg.id)
            putExtra("server_name", cfg.name)
            putExtra("server_url", cfg.url)
            putExtra("server_username", cfg.username)
            putExtra("server_password", cfg.password)
        }
        ContextCompat.startForegroundService(context, intent)
        return true // Intent dispatched; not evidence of a successful connection.
    }
    override suspend fun disconnect(id: String) = disconnectSaved(id, null)
    override suspend fun disconnect(expected: VoiceGlobalServer) = disconnectSaved(expected.id, expected)
    private suspend fun disconnectSaved(id: String, expected: VoiceGlobalServer?): Boolean {
        val cfg = config(id) ?: return false
        if (expected != null && expected.configuration?.matches(cfg) != true) return false
        voiceRequireCurrentAdmission()
        val intent = Intent(context, OpenCodeConnectionService::class.java).apply {
            action = OpenCodeConnectionService.ACTION_DISCONNECT
            putExtra("server_id", id)
        }
        ContextCompat.startForegroundService(context, intent)
        return true // The connection service owns asynchronous disconnection, including pending starts.
    }
    override suspend fun runtime(): VoiceRuntimeInfo {
        if (!DistributionPolicy.LOCAL_RUNTIME) return VoiceRuntimeInfo(false,false,false,false,null,null)
        val snapshot = local.inspectRuntimeSnapshot().getOrNull()
            ?: return VoiceRuntimeInfo(true,false,false,true,null,null)
        return VoiceRuntimeInfo(
            supported = true,
            installed = snapshot.installation.version != null,
            running = snapshot.ownedProcess != null || snapshot.runningState == "running",
            busy = snapshot.installation.lifecycleBusy ||
                snapshot.runningState == "unknown",
            channel = snapshot.installation.channel?.argument,
            version = snapshot.installation.version,
        )
    }
    override suspend fun startLocal(): Boolean {
        if (!DistributionPolicy.LOCAL_RUNTIME) return false
        val cfg = settings.localRuntimeLaunchConfiguration.first()
        val before = local.inspectRuntimeSnapshot().getOrNull() ?: return false
        if (before.installation.lifecycleBusy || before.runningState != "stopped" ||
            before.installation.version == null || before.installation.channel != cfg.channel)
            return false
        if (before.installation.source == "legacy" && !before.installation.controllerReady) {
            return local.startExistingRuntime(context, cfg,
                before.installation.version) { true }.isSuccess
        }
        val attempt = UUID.randomUUID().toString()
        return local.startServer(context, attempt,
            proxyUrl = cfg.proxyUrl.takeIf { cfg.proxyEnabled && it.isNotBlank() },
            noProxyList = cfg.noProxy,
            hostName = if (cfg.allowLan) "0.0.0.0" else LocalServerManager.DEFAULT_LOCAL_HOST,
            serverUsername = cfg.username.trim().takeIf(String::isNotBlank),
            serverPassword = cfg.password.trim().takeIf(String::isNotBlank),
            runInBackground = cfg.background, channel = cfg.channel,
        ).isSuccess
    }
    override suspend fun stopLocal(): Boolean {
        if (!DistributionPolicy.LOCAL_RUNTIME) return false
        val before = local.inspectRuntimeSnapshot().getOrNull() ?: return false
        val cfg = settings.localRuntimeLaunchConfiguration.first()
        if (before.installation.lifecycleBusy || before.installation.channel != cfg.channel)
            return false
        val owner = before.ownedProcess
        return when {
            owner != null -> local.stopServer(context, owner.attemptId).isSuccess
            before.installation.source == "legacy" && before.runningState == "running" ->
                local.stopLegacyServer(cfg) { true }.isSuccess
            else -> false
        }
    }
}

/** App-global operations use the same native service and runtime controller as direct UI actions. */
@Singleton
class VoiceGlobalActionsFactory @Inject constructor(
    private val gateway: OpenCodeVoiceGlobalGateway,
) {
    internal fun open(current: () -> Boolean) = VoiceGlobalActions(gateway, current)
}

internal class VoiceGlobalActions(
    private val gateway: VoiceGlobalGateway,
    private val current: () -> Boolean,
) {
    private val mutex = Mutex()
    private data class ServerAttempt(val action: String, val confirmed: Boolean,
        val request: String?, val server: VoiceGlobalServer)
    private data class RuntimeAttempt(val action: String, val confirmed: Boolean,
        val request: String?, val runtime: VoiceRuntimeInfo)
    private data class RequestAction(val target: String, val action: String, val request: String)
    private val attemptedRequests = mutableSetOf<RequestAction>()
    private val serverAttempts = mutableMapOf<String, ServerAttempt>()
    private var localAttempt: RuntimeAttempt? = null
    @Volatile private var closed = false
    fun close() { closed = true }
    suspend fun execute(name: String, args: JsonObject): String {
        VoiceAssistantProtocol.validate(name, args)
        if (closed || !current()) return failure("call_closed")
        val request = currentCoroutineContext()[VoiceRouteContext]?.request
        val admission = voiceAdmissionCurrent()
        return mutex.withLock {
            if (closed || !current()) return@withLock failure("call_closed")
            try {
                withTimeoutOrNull(60_000L) {
                    if (name == "local_runtime_status") runtime()
                    else if (name in setOf("connect_server","disconnect_server","reconnect_server"))
                        serverAction(name, args.getValue("server_id").jsonPrimitive.content, request, admission)
                    else if (name in setOf("start_local_server","stop_local_server","restart_local_server"))
                        localAction(name, request, admission)
                    else failure("unsupported_tool")
                } ?: failure("operation_timeout")
            } catch (e: CancellationException) { throw e }
            catch (e: VoiceDelegationFailure) { failure(e.reason.name.lowercase()) }
            catch (_: Exception) { failure("operation_unconfirmed") }
        }
    }

    private suspend fun serverAction(action: String, serverId: String, request: String?,
        admission: () -> Boolean): String {
        val key = "server:" + serverId
        val before = gateway.server(serverId) ?: return failure("unknown_server")
        val previous = serverAttempts[key]
        val cancellingStart = previous?.takeIf {
            !it.confirmed && action == "disconnect_server" &&
                it.action in setOf("connect_server", "reconnect_server") &&
                freshRequest(request, it.request)
        }
        if (cancellingStart != null && !cancellingStart.server.sameConfiguration(before))
            return failure("server_scope_changed")
        if (action == "connect_server" && before.connected && !before.connecting)
            return result(serverId, "already_connected")
        val alreadyDisconnected = !before.connected && !before.connecting
        if (action == "disconnect_server" && alreadyDisconnected && previous?.confirmed != false)
            return result(serverId, "already_disconnected")
        // Disconnect/reconnect must be able to cancel a native pending connection.
        if (action == "connect_server" && before.connecting) return failure("server_connecting")
        if ((previous?.confirmed == false && cancellingStart == null) || wasAttempted(key, action, request))
            return failure("server_action_already_attempted")
        if (!admission()) return failure("new_input_before_admission")
        if (action == "connect_server" && !gateway.health(serverId))
            return failure("server_unhealthy")
        val checked = gateway.server(serverId)
        if (!current() || closed || checked == null || !before.sameConfiguration(checked) ||
            checked.connected != before.connected || checked.connecting != before.connecting)
            return failure("server_scope_changed")
        if (!admission()) return failure("new_input_before_admission")
        serverAttempts[key] = ServerAttempt(action, false, request, before)
        recordAttempt(key, action, request)
        if (action == "reconnect_server" || action == "disconnect_server") {
            if (!gateway.disconnect(before)) return failure("operation_unconfirmed")
            // A start not yet visible in native state can still have a queued service Intent.
            // Dispatch cancellation once, but an already-idle snapshot cannot acknowledge it.
            if (cancellingStart != null && alreadyDisconnected) return failure("operation_unconfirmed")
        }
        if (action == "reconnect_server") {
            val away = observeServer(before, false) ?: return failure("disconnect_unconfirmed")
            if (!before.sameConfiguration(away)) return failure("server_scope_changed")
            if (!admission()) return failure("new_input_before_admission")
        }
        if (action == "connect_server" || action == "reconnect_server") {
            if (!gateway.connect(before)) return failure("operation_unconfirmed")
        }
        val desired = action != "disconnect_server"
        val observed = observeServer(before, desired) ?: return failure("operation_unconfirmed")
        if (!before.sameConfiguration(observed)) return failure("server_scope_changed")
        serverAttempts[key] = ServerAttempt(action, true, request, before)
        return result(serverId, if (desired) "connected" else "disconnected")
    }

    /** The outer operation deadline bounds observation; a dispatched Intent is never success. */
    private suspend fun observeServer(expected: VoiceGlobalServer, connected: Boolean): VoiceGlobalServer? {
        while (!closed && current()) {
            val state = gateway.server(expected.id) ?: return null
            if (!expected.sameConfiguration(state) || state.connected == connected && !state.connecting) return state
            delay(250)
        }
        return null
    }
    private fun freshRequest(request: String?, previous: String?) =
        !request.isNullOrBlank() && !previous.isNullOrBlank() && request != previous
    private fun wasAttempted(target: String, action: String, request: String?) =
        request != null && RequestAction(target, action, request) in attemptedRequests
    private fun recordAttempt(target: String, action: String, request: String?) {
        if (request != null) attemptedRequests += RequestAction(target, action, request)
    }

    private suspend fun runtime(): String {
        val state = gateway.runtime()
        return buildJsonObject {
            put("status", if (!state.supported) "unsupported"
                else if (state.busy && !state.installed) "unavailable" else "ok")
            put("supported", state.supported)
            put("installed", state.installed)
            put("running", state.running)
            put("busy", state.busy)
            put("channel", state.channel?.let(::JsonPrimitive) ?: JsonNull)
            put("version", state.version?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()
    }
    private suspend fun localAction(name: String, request: String?, admission: () -> Boolean): String {
        val state = gateway.runtime()
        if (!state.supported) return failure("unavailable_in_play")
        if (!state.installed || state.busy) return failure("runtime_not_ready")
        if (name == "start_local_server" && state.running) return result("local", "already_running")
        if (name == "stop_local_server" && !state.running) return result("local", "already_stopped")
        if (name == "restart_local_server" && !state.running) return failure("runtime_not_running")
        val previous = localAttempt
        val cancellingStart = previous?.takeIf {
            !it.confirmed && name == "stop_local_server" &&
                it.action in setOf("start_local_server", "restart_local_server") &&
                freshRequest(request, it.request)
        }
        if (cancellingStart != null && (cancellingStart.runtime.channel != state.channel ||
            cancellingStart.runtime.version != state.version))
            return failure("runtime_scope_changed")
        if ((previous?.confirmed == false && cancellingStart == null) || wasAttempted("local", name, request))
            return failure("runtime_action_already_attempted")
        if (gateway.runtime() != state || !current() || closed)
            return failure("runtime_scope_changed")
        if (!admission()) return failure("new_input_before_admission")
        localAttempt = RuntimeAttempt(name, false, request, state)
        recordAttempt("local", name, request)
        if (name != "start_local_server") {
            if (!gateway.stopLocal()) return failure("stop_unconfirmed")
            val stopped = gateway.runtime()
            if (stopped.running || stopped.busy || !stopped.installed)
                return failure("stop_unconfirmed")
        }
        if (name != "stop_local_server") {
            if (!admission()) return failure("new_input_before_admission")
            if (!gateway.startLocal()) return failure("start_unconfirmed")
            val started = gateway.runtime()
            if (!started.running || started.busy) return failure("start_unconfirmed")
        }
        localAttempt = RuntimeAttempt(name, true, request, state)
        return result("local", if (name == "stop_local_server") "stopped" else "running")
    }
    private fun result(id: String, status: String) = buildJsonObject {
        put("status", "ok"); put("id", id); put("state", status)
    }.toString()
    private fun failure(reason: String) = buildJsonObject {
        put("status","failed");put("reason",reason)
        put("instruction","Do not retry uncertain operations automatically.")
    }.toString()
}
