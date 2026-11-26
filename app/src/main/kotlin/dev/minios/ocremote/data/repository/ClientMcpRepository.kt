package dev.minios.ocremote.data.repository

import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.ClientMcpSocket
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class ClientMcpState(val enabled: Boolean = false, val connected: Boolean = false, val error: Boolean = false,
    val name: String = "", val directory: String? = null)

@Singleton
class ClientMcpRepository @Inject constructor(api: OpenCodeApi, servers: ServerRepository, connections: ServerConnectionStateRepository) : ClientMcpBridge {
    private data class Desired(val name: String, val directory: String?, val revision: String = UUID.randomUUID().toString())
    private data class Target(val desired: Desired, val connection: ServerConnection)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val desired = MutableStateFlow<Map<String, Desired>>(emptyMap())
    private val foreground = MutableStateFlow(false)
    private val owners = mutableSetOf<String>()
    private val _state = MutableStateFlow<Map<String, ClientMcpState>>(emptyMap())
    override val state = _state.asStateFlow()
    private val jobs = mutableMapOf<String, Pair<Target, Job>>()
    private val tokens = mutableMapOf<String, String>()

    init {
        scope.launch {
            combine(desired, foreground, servers.observedServers, connections.connectedServerIds) { requests, active, configs, connected ->
                requests.mapNotNull { (id, request) ->
                    val server = configs.firstOrNull { it.id == id }
                    if (!active || id !in connected || server == null) null
                    else id to Target(request, ServerConnection.from(server.url, server.username, server.password))
                }.toMap()
            }.collect { targets ->
                jobs.keys.toList().filter { targets[it] != jobs[it]?.first }.forEach { id ->
                    tokens.remove(id)
                    jobs.remove(id)?.second?.cancel()
                    _state.update { states -> states[id]?.let { states + (id to it.copy(connected = false)) } ?: states }
                }
                targets.forEach { (id, target) ->
                    if (jobs[id]?.first == target && jobs[id]?.second?.isActive == true) return@forEach
                    val token = UUID.randomUUID().toString()
                    tokens[id] = token
                    val job = scope.launch {
                        var attempt = 0
                        while (isActive && attempt < 3) {
                            var socket: ClientMcpSocket? = null
                            try {
                                socket = api.clientMcpSocket(target.connection, target.desired.name, target.desired.directory)
                                socket.serve(status = { buildJsonObject {
                                    put("application", "OC Remote"); put("version", BuildConfig.VERSION_NAME)
                                    put("versionCode", BuildConfig.VERSION_CODE); put("platform", "android"); put("foreground", foreground.value)
                                    put("applicationId", BuildConfig.APPLICATION_ID)
                                } }, onReady = {
                                    if (tokens[id] == token && desired.value[id] == target.desired) _state.update { it + (id to ClientMcpState(true, true, false, target.desired.name, target.desired.directory)) }
                                })
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { Log.e("ClientMcp", "Client MCP connection failed", java.io.IOException(e.javaClass.simpleName)) }
                            finally {
                                if (tokens[id] == token && desired.value[id] == target.desired) _state.update { states ->
                                    states[id]?.let { states + (id to it.copy(connected = false)) } ?: states
                                }
                                withContext(NonCancellable) {
                                    try { withTimeoutOrNull(2000) { socket?.close() } }
                                    catch (e: Exception) { Log.e("ClientMcp", "Client MCP detach failed", java.io.IOException(e.javaClass.simpleName)) }
                                }
                            }
                            if (tokens[id] == token && desired.value[id] == target.desired) _state.update { states ->
                                states[id]?.let { states + (id to it.copy(error = true)) } ?: states
                            }
                            delay(1000L * ++attempt)
                        }
                    }
                    jobs[id] = target to job
                }
            }
        }
    }
    fun setForeground(owner: String, active: Boolean) {
        if (active) owners.add(owner) else owners.remove(owner)
        foreground.value = owners.isNotEmpty()
    }
    override fun enable(serverId: String, directory: String?) {
        val name = _state.value[serverId]?.name?.takeIf(String::isNotBlank) ?: "oc_remote_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val request = Desired(name, directory)
        _state.update { it + (serverId to ClientMcpState(enabled = true, name = name, directory = directory)) }
        desired.update { it + (serverId to request) }
    }
    override fun disable(serverId: String) {
        desired.update { it - serverId }
        _state.update { states -> states[serverId]?.let { states + (serverId to it.copy(enabled = false, connected = false, error = false)) } ?: states }
    }
}
