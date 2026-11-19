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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class VoiceGlobalServer(
    val id: String, val name: String, val connected: Boolean, val connecting: Boolean,
    val configurationEpoch: Long,
)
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
        if (!revision.matchesConfiguration) return null
        return VoiceGlobalServer(id, (cfg.name?.takeIf(String::isNotBlank) ?: cfg.host).take(120),
            id in connections.connectedServerIds.value,
            id in connections.connectingServerIds.value, revision.configurationRevision)
    }
    override suspend fun health(id: String): Boolean {
        val cfg = config(id) ?: return false
        return servers.checkHealth(cfg).getOrNull()?.healthy == true &&
            config(id) == cfg
    }
    override suspend fun connect(id: String): Boolean {
        val cfg = config(id) ?: return false
        val snap = connections.connectionSnapshot(id,
            ServerConnection.from(cfg.url, cfg.username, cfg.password))
        if (!snap.matchesConfiguration) return false
        val all = servers.servers.first()
        if (all.any { it.id != id && it.url.trimEnd('/') == cfg.url.trimEnd('/') &&
            (it.id in connections.connectedServerIds.value || it.id in connections.connectingServerIds.value) })
            return false
        // Same intent as HomeViewModel.connectToServer, never invent an HTTP endpoint.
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
    override suspend fun disconnect(id: String): Boolean {
        if (config(id) == null) return false
        ContextCompat.startForegroundService(context,
            Intent(context, OpenCodeConnectionService::class.java)
                .setAction(OpenCodeConnectionService.ACTION_DISCONNECT)
                .putExtra("server_id", id))
        return true // The connection service owns asynchronous disconnection.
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

/** A phone-owned model gets app-global operations; OpenCode-backed reasoning never does. */
@Singleton
class VoiceGlobalActionsFactory @Inject constructor(
    private val gateway: OpenCodeVoiceGlobalGateway,
    private val approval: VoiceUserApproval,
) {
    internal fun open(current: () -> Boolean) = VoiceGlobalActions(
        gateway, { id, action, summary ->
            approval.request(id, "global", "global_" + action, action, summary, current)
        }, current)
}

internal class VoiceGlobalActions(
    private val gateway: VoiceGlobalGateway,
    private val approval: suspend (String, String, String) -> Boolean,
    private val current: () -> Boolean,
) {
    private val mutex = Mutex()
    private data class Attempt(val action: String, val confirmed: Boolean)
    private val serverAttempts = mutableMapOf<String, Attempt>()
    private var localAttempt: Attempt? = null
    @Volatile private var closed = false
    fun close() { closed = true }
    suspend fun execute(name: String, args: JsonObject): String {
        VoiceAssistantProtocol.validate(name, args)
        if (closed || !current()) return failure("call_closed")
        return mutex.withLock {
            if (closed || !current()) return@withLock failure("call_closed")
            try {
                withTimeoutOrNull(60_000L) {
                    if (name == "local_runtime_status") runtime()
                    else if (name in setOf("connect_server","disconnect_server","reconnect_server"))
                        serverAction(name, args.getValue("server_id").jsonPrimitive.content)
                    else if (name in setOf("start_local_server","stop_local_server","restart_local_server"))
                        localAction(name)
                    else failure("unsupported_tool")
                } ?: failure("operation_timeout")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure("operation_unconfirmed") }
        }
    }

    private suspend fun serverAction(action: String, serverId: String): String {
        val key = "server:" + serverId
        val previous = serverAttempts[key]
        if (previous != null && (!previous.confirmed || previous.action == action))
            return failure("server_action_already_attempted")
        val before = gateway.server(serverId) ?: return failure("unknown_server")
        if (before.connecting) return failure("server_connecting")
        if (action == "connect_server" && before.connected) return result(serverId, "already_connected")
        if (action == "disconnect_server" && !before.connected) return result(serverId, "already_disconnected")
        if (action != "connect_server" && !approval(serverId, action,
            "Disconnect the OC Remote client from " + before.name + " (does not stop OpenCode tasks)?"))
            return failure("user_confirmation_missing_or_denied")
        if (action == "connect_server" && !gateway.health(serverId))
            return failure("server_unhealthy")
        if (!current() || closed || gateway.server(serverId) != before)
            return failure("server_scope_changed")
        serverAttempts[key] = Attempt(action, false)
        if (action == "reconnect_server" || action == "disconnect_server") {
            if (!gateway.disconnect(serverId)) return failure("operation_unconfirmed")
        }
        if (action == "reconnect_server") {
            val away = observeServer(serverId, false) ?: return failure("disconnect_unconfirmed")
            if (away.configurationEpoch != before.configurationEpoch) return failure("server_scope_changed")
        }
        if (action == "connect_server" || action == "reconnect_server") {
            if (!gateway.connect(serverId)) return failure("operation_unconfirmed")
        }
        val desired = action != "disconnect_server"
        return if (observeServer(serverId, desired) != null) {
            serverAttempts[key] = Attempt(action, true)
            result(serverId, if (desired) "connected" else "disconnected")
        } else failure("operation_unconfirmed")
    }
    private suspend fun observeServer(id: String, connected: Boolean): VoiceGlobalServer? =
        withTimeoutOrNull(8_000) {
            repeat(32) {
                val state = gateway.server(id)
                if (state != null && state.connected == connected && !state.connecting &&
                    !closed && current()) return@withTimeoutOrNull state
                delay(250)
            }
            null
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
    private suspend fun localAction(name: String): String {
        val state = gateway.runtime()
        if (!state.supported) return failure("unavailable_in_play")
        if (!state.installed || state.busy) return failure("runtime_not_ready")
        if (name == "start_local_server" && state.running) return result("local", "already_running")
        if (name == "stop_local_server" && !state.running) return result("local", "already_stopped")
        if (name == "restart_local_server" && !state.running) return failure("runtime_not_running")
        val previous = localAttempt
        if (previous != null && (!previous.confirmed || previous.action == name))
            return failure("runtime_action_already_attempted")
        if (!approval("local", name,
            "This controls the actual installed OpenCode server. Stopping may interrupt active sessions."))
            return failure("user_confirmation_missing_or_denied")
        if (gateway.runtime() != state || !current() || closed)
            return failure("runtime_scope_changed")
        localAttempt = Attempt(name, false)
        if (name != "start_local_server") {
            if (!gateway.stopLocal()) return failure("stop_unconfirmed")
            val stopped = gateway.runtime()
            if (stopped.running || stopped.busy || !stopped.installed)
                return failure("stop_unconfirmed")
        }
        if (name != "stop_local_server") {
            if (!gateway.startLocal()) return failure("start_unconfirmed")
            val started = gateway.runtime()
            if (!started.running || started.busy) return failure("start_unconfirmed")
        }
        localAttempt = Attempt(name, true)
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
