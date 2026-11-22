package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceGlobalActionsTest {
    private class Fake : VoiceGlobalGateway {
        val servers = mutableMapOf("server-a" to VoiceGlobalServer(
            "server-a","Configured A",false,false,4))
        var connectCalls = 0
        var disconnectCalls = 0
        var startCalls = 0
        var stopCalls = 0
        var live = true
        var health = true
        var connectWorks = true
        var runtime = VoiceRuntimeInfo(true,true,false,false,"v2","2.2.7")
        var disconnectWorks = true
        var startWorks = true
        var stopWorks = true
        var onHealth: suspend () -> Unit = {}
        var onConnect: ((String) -> Unit)? = null
        var onDisconnect: ((String) -> Unit)? = null
        override suspend fun server(id: String) = servers[id]
        override suspend fun health(id: String): Boolean { onHealth(); return health }
        override suspend fun connect(id: String): Boolean {
            connectCalls++
            if (connectWorks) onConnect?.invoke(id)
                ?: run { servers[id] = servers.getValue(id).copy(connected = true, connecting = false) }
            return connectWorks
        }
        override suspend fun disconnect(id: String): Boolean {
            disconnectCalls++
            if (disconnectWorks) onDisconnect?.invoke(id)
                ?: run { servers[id] = servers.getValue(id).copy(connected = false, connecting = false) }
            return disconnectWorks
        }
        override suspend fun runtime() = runtime
        override suspend fun startLocal(): Boolean {
            startCalls++
            if (startWorks) runtime = runtime.copy(running = true)
            return startWorks
        }
        override suspend fun stopLocal(): Boolean {
            stopCalls++
            if (stopWorks) runtime = runtime.copy(running = false)
            return stopWorks
        }
    }
    private fun json(result: String) = Json.parseToJsonElement(result).jsonObject
    private fun reason(result: String) = json(result)["reason"]!!.jsonPrimitive.content
    private fun args(id: String) = buildJsonObject { put("server_id", id) }
    private fun empty() = buildJsonObject { }
    private fun actions(fake: Fake) = VoiceGlobalActions(fake) { fake.live }

    @Test fun nativeConnectionIsObservedAndAlreadyDesiredStateDoesNotRedispatch() = runBlocking {
        val backend = Fake()
        val a = actions(backend)
        val result = json(a.execute("connect_server", args("server-a")))
        assertEquals("ok", result["status"]!!.jsonPrimitive.content)
        assertEquals("connected", result["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.connectCalls)
        assertEquals("disconnected",
            json(a.execute("disconnect_server", args("server-a")))
                ["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.disconnectCalls)
        assertEquals("already_disconnected",
            json(a.execute("disconnect_server", args("server-a")))["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.disconnectCalls)
    }
    @Test fun healthFailureAndUnknownServerCannotStartService() = runBlocking {
        val backend = Fake().apply { health = false }
        val a = actions(backend)
        assertEquals("unknown_server", reason(a.execute("connect_server", args("unknown"))))
        assertEquals("server_unhealthy", reason(a.execute("connect_server", args("server-a"))))
        assertEquals(0, backend.connectCalls)
    }
    @Test fun nativeDisconnectAndReconnectRunDirectlyThroughService() = runBlocking {
        val backend = Fake().apply { servers["server-a"] = servers.getValue("server-a").copy(connected = true) }
        val actions = actions(backend)
        assertEquals("disconnected",
            json(actions.execute("disconnect_server", args("server-a")))["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.disconnectCalls)
        assertEquals("connected",
            json(actions.execute("reconnect_server", args("server-a")))["state"]!!.jsonPrimitive.content)
        assertEquals(2, backend.disconnectCalls)
        assertEquals(1, backend.connectCalls)
    }
    @Test fun disconnectFailureNeverStartsReconnectOrRetries() = runBlocking {
        val backend = Fake().apply {
            servers["server-a"] = servers.getValue("server-a").copy(connected = true)
            disconnectWorks = false
        }
        val a = actions(backend)
        assertEquals("operation_unconfirmed", reason(a.execute("reconnect_server", args("server-a"))))
        assertEquals(1, backend.disconnectCalls)
        assertEquals(0, backend.connectCalls)
        assertEquals("server_action_already_attempted", reason(a.execute("reconnect_server", args("server-a"))))
    }
    @Test fun restartUsesOneConfirmedStopThenStartAndNeverDoubles() = runBlocking {
        val backend = Fake().apply { runtime = runtime.copy(running = true) }
        val a = actions(backend)
        val result = json(a.execute("restart_local_server", empty()))
        assertEquals("ok", result["status"]!!.jsonPrimitive.content)
        assertEquals(1, backend.startCalls)
        assertEquals(1, backend.stopCalls)
        assertEquals("stopped",
            json(a.execute("stop_local_server", empty()))["state"]!!.jsonPrimitive.content)
        assertEquals(2, backend.stopCalls)
        val again = json(a.execute("stop_local_server", empty()))
        assertEquals("already_stopped", again["state"]!!.jsonPrimitive.content)
        assertEquals(2, backend.stopCalls)
    }
    @Test fun installedRuntimeStartsDirectlyAndUnavailableRuntimeCannotStart() = runBlocking {
        val backend = Fake()
        val a = actions(backend)
        assertEquals("running", json(a.execute("start_local_server", empty()))["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.startCalls)
        backend.runtime = backend.runtime.copy(supported = false)
        assertEquals("unavailable_in_play", reason(a.execute("start_local_server", empty())))
        assertEquals(1, backend.startCalls)
    }
    @Test fun closedCallCannotControlServerOrRuntime() = runBlocking {
        val backend = Fake().apply { live = false }
        val a = actions(backend)
        assertEquals("call_closed", reason(a.execute("connect_server", args("server-a"))))
        assertEquals("call_closed", reason(a.execute("stop_local_server", empty())))
        assertEquals(0, backend.startCalls + backend.stopCalls + backend.connectCalls)
    }
    @Test fun toolSchemasRejectForgedOperationsAndCredentials() {
        for (name in listOf("connect_server","disconnect_server","reconnect_server")) {
            VoiceAssistantProtocol.validate(name,args("server-a"))
            assertThrows(IllegalArgumentException::class.java) {
                VoiceAssistantProtocol.validate(name, buildJsonObject {
                    put("server_id","server-a"); put("password","secret")
                })
            }
        }
        for (name in listOf("local_runtime_status","start_local_server","stop_local_server","restart_local_server")) {
            VoiceAssistantProtocol.validate(name,empty())
            assertThrows(IllegalArgumentException::class.java) {
                VoiceAssistantProtocol.validate(name,args("server-a"))
            }
        }
    }

    @Test fun disconnectWhileConnectingCancelsTheNativePendingStart() = runBlocking {
        val backend = Fake().apply {
            servers["server-a"] = servers.getValue("server-a").copy(connecting = true)
        }
        val result = json(actions(backend).execute("disconnect_server", args("server-a")))
        assertEquals("disconnected", result["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.disconnectCalls)
        assertEquals(0, backend.connectCalls)
        assertFalse(backend.servers.getValue("server-a").connecting)
    }

    @Test fun reconnectWhileConnectingStopsThenStartsOneNativeConnection() = runBlocking {
        val backend = Fake().apply {
            servers["server-a"] = servers.getValue("server-a").copy(connecting = true)
        }
        val result = json(actions(backend).execute("reconnect_server", args("server-a")))
        assertEquals("connected", result["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.disconnectCalls)
        assertEquals(1, backend.connectCalls)
    }

    @Test fun freshExplicitConnectAfterManualDisconnectIsAllowedButSameRequestReplayIsNot() = runBlocking {
        val backend = Fake()
        val actions = actions(backend)
        suspend fun connect(request: String) = withContext(VoiceRouteContext(request)) {
            json(actions.execute("connect_server", args("server-a")))
        }
        assertEquals("connected", connect("request-1")["state"]!!.jsonPrimitive.content)
        backend.servers["server-a"] = backend.servers.getValue("server-a").copy(connected = false)
        assertEquals("server_action_already_attempted", connect("request-1")["reason"]!!.jsonPrimitive.content)
        assertEquals(1, backend.connectCalls)
        assertEquals("connected", connect("request-2")["state"]!!.jsonPrimitive.content)
        assertEquals(2, backend.connectCalls)
    }

    @Test fun freshExplicitRestartRunsAgainButSameRequestCannotRepeatIt() = runBlocking {
        val backend = Fake().apply { runtime = runtime.copy(running = true) }
        val actions = actions(backend)
        suspend fun restart(request: String) = withContext(VoiceRouteContext(request)) {
            json(actions.execute("restart_local_server", empty()))
        }
        assertEquals("running", restart("request-1")["state"]!!.jsonPrimitive.content)
        assertEquals("runtime_action_already_attempted", restart("request-1")["reason"]!!.jsonPrimitive.content)
        assertEquals(1, backend.stopCalls)
        assertEquals(1, backend.startCalls)
        assertEquals("running", restart("request-2")["state"]!!.jsonPrimitive.content)
        assertEquals(2, backend.stopCalls)
        assertEquals(2, backend.startCalls)
    }

    @Test fun freshStartAfterExternalStopIsAllowedButSameRequestCannotStartTwice() = runBlocking {
        val backend = Fake()
        val actions = actions(backend)
        suspend fun start(request: String) = withContext(VoiceRouteContext(request)) {
            json(actions.execute("start_local_server", empty()))
        }
        assertEquals("running", start("request-1")["state"]!!.jsonPrimitive.content)
        backend.runtime = backend.runtime.copy(running = false)
        assertEquals("runtime_action_already_attempted", start("request-1")["reason"]!!.jsonPrimitive.content)
        assertEquals(1, backend.startCalls)
        assertEquals("running", start("request-2")["state"]!!.jsonPrimitive.content)
        assertEquals(2, backend.startCalls)
    }

    @Test fun unconfirmedLocalStartRemainsQuarantinedForLaterRequests() = runBlocking {
        val backend = Fake().apply { startWorks = false }
        val actions = actions(backend)
        val first = withContext(VoiceRouteContext("request-1")) {
            actions.execute("start_local_server", empty())
        }
        assertEquals("start_unconfirmed", reason(first))
        backend.startWorks = true
        val next = withContext(VoiceRouteContext("request-2")) {
            actions.execute("start_local_server", empty())
        }
        assertEquals("runtime_action_already_attempted", reason(next))
        assertEquals(1, backend.startCalls)
    }

    @Test fun connectionWaitsForNativeStatePastEightSecondsInsteadOfTrustingDispatch() = runTest {
        val backend = Fake().apply {
            onConnect = { id -> servers[id] = servers.getValue(id).copy(connecting = true) }
        }
        val actions = actions(backend)
        val pending = async { actions.execute("connect_server", args("server-a")) }
        runCurrent()
        assertEquals(1, backend.connectCalls)
        assertFalse(pending.isCompleted)
        advanceTimeBy(9_000)
        runCurrent()
        assertFalse(pending.isCompleted)
        backend.servers["server-a"] = backend.servers.getValue("server-a").copy(connected = true, connecting = false)
        advanceUntilIdle()
        assertEquals("connected", json(pending.await())["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.connectCalls)
    }

    @Test fun unconfirmedConnectionDeadlineNeverClaimsSuccessOrDispatchesAnAutomaticRetry() = runTest {
        val backend = Fake().apply {
            onConnect = { id -> servers[id] = servers.getValue(id).copy(connecting = true) }
        }
        val actions = actions(backend)
        val first = withContext(VoiceRouteContext("request-1")) {
            actions.execute("connect_server", args("server-a"))
        }
        assertEquals("operation_timeout", reason(first))
        assertEquals(1, backend.connectCalls)
        backend.servers["server-a"] = backend.servers.getValue("server-a").copy(connecting = false)
        val retry = withContext(VoiceRouteContext("request-2")) {
            actions.execute("connect_server", args("server-a"))
        }
        assertEquals("server_action_already_attempted", reason(retry))
        assertEquals(1, backend.connectCalls)
    }

    @Test fun finalNativeConnectionCannotConfirmAChangedSavedConfiguration() = runBlocking {
        val old = VoiceGlobalServerConfiguration(ServerConnection.from("https://voice-original.invalid", "", ""))
        val replacement = VoiceGlobalServerConfiguration(ServerConnection.from("https://voice-replaced.invalid", "", ""))
        val backend = Fake().apply {
            servers["server-a"] = servers.getValue("server-a").copy(configuration = old)
            onConnect = { id ->
                // Even a matching cached service epoch cannot turn a different saved profile into success.
                servers[id] = servers.getValue(id).copy(connected = true, configuration = replacement)
            }
        }
        assertEquals("server_scope_changed",
            reason(actions(backend).execute("connect_server", args("server-a"))))
        assertEquals(1, backend.connectCalls)
    }

    @Test fun changedConfigurationBetweenDisconnectAndReconnectCannotStartTheReplacement() = runBlocking {
        val backend = Fake().apply {
            servers["server-a"] = servers.getValue("server-a").copy(connected = true)
            onDisconnect = { id ->
                servers[id] = servers.getValue(id).copy(connected = false, configurationEpoch = 5)
            }
        }
        assertEquals("server_scope_changed",
            reason(actions(backend).execute("reconnect_server", args("server-a"))))
        assertEquals(1, backend.disconnectCalls)
        assertEquals(0, backend.connectCalls)
    }

    @Test fun freshDisconnectCancelsTimedOutStartButCannotReplayOrRetryIt() = runTest {
        val binding = VoiceGlobalServerConfiguration(ServerConnection.from("https://voice-original.invalid", "", ""))
        val backend = Fake().apply {
            servers["server-a"] = servers.getValue("server-a").copy(configuration = binding)
            onConnect = { id -> servers[id] = servers.getValue(id).copy(connecting = true) }
        }
        val actions = actions(backend)
        suspend fun command(request: String, name: String) = withContext(VoiceRouteContext(request)) {
            actions.execute(name, args("server-a"))
        }
        assertEquals("operation_timeout", reason(command("start-1", "connect_server")))
        assertEquals("server_action_already_attempted",
            reason(actions.execute("disconnect_server", args("server-a"))))
        assertEquals("server_action_already_attempted", reason(command("start-1", "disconnect_server")))
        assertEquals("server_action_already_attempted", reason(command("retry-2", "reconnect_server")))
        val stale = withContext(VoiceRouteContext("cancel-2") + VoiceAdmissionContext { false }) {
            actions.execute("disconnect_server", args("server-a"))
        }
        assertEquals("new_input_before_admission", reason(stale))
        assertEquals(0, backend.disconnectCalls)
        backend.servers["server-a"] = backend.servers.getValue("server-a").copy(
            name = "Renamed", configurationEpoch = 5)
        assertEquals("disconnected", json(command("cancel-2", "disconnect_server"))["state"]!!.jsonPrimitive.content)
        backend.servers["server-a"] = backend.servers.getValue("server-a").copy(connecting = true)
        assertEquals("server_action_already_attempted", reason(command("cancel-2", "disconnect_server")))
        assertEquals(1, backend.connectCalls)
        assertEquals(1, backend.disconnectCalls)
    }

    @Test fun cancellationCannotFollowAnUnconfirmedStartToChangedCredentials() = runBlocking {
        val old = VoiceGlobalServerConfiguration(ServerConnection.from("https://voice-original.invalid", "user", "old"))
        val replacement = VoiceGlobalServerConfiguration(ServerConnection.from("https://voice-original.invalid", "user", "new"))
        val backend = Fake().apply {
            connectWorks = false
            servers["server-a"] = servers.getValue("server-a").copy(configuration = old)
        }
        val actions = actions(backend)
        val start = withContext(VoiceRouteContext("start-1")) {
            actions.execute("connect_server", args("server-a"))
        }
        assertEquals("operation_unconfirmed", reason(start))
        backend.servers["server-a"] = backend.servers.getValue("server-a").copy(
            connecting = true, configuration = replacement)
        val cancel = withContext(VoiceRouteContext("cancel-2")) {
            actions.execute("disconnect_server", args("server-a"))
        }
        assertEquals("server_scope_changed", reason(cancel))
        assertEquals(1, backend.connectCalls)
        assertEquals(0, backend.disconnectCalls)
    }

    @Test fun cancellationOfAnUnobservedStartStaysUnconfirmedAndCannotUnlockRetries() = runTest {
        val backend = Fake().apply { onConnect = { } }
        val actions = actions(backend)
        suspend fun command(request: String, name: String) = withContext(VoiceRouteContext(request)) {
            actions.execute(name, args("server-a"))
        }
        assertEquals("operation_timeout", reason(command("start-1", "connect_server")))
        assertEquals("operation_unconfirmed", reason(command("cancel-2", "disconnect_server")))
        assertEquals("server_action_already_attempted", reason(command("cancel-2", "disconnect_server")))
        assertEquals("server_action_already_attempted", reason(command("retry-3", "connect_server")))
        assertEquals("server_action_already_attempted", reason(command("retry-4", "reconnect_server")))
        assertEquals(1, backend.connectCalls)
        assertEquals(1, backend.disconnectCalls)
    }

    @Test fun freshStopCanCancelALateUnconfirmedLocalStartWithoutAllowingReplays() = runBlocking {
        val backend = Fake().apply { startWorks = false }
        val actions = actions(backend)
        suspend fun command(request: String, name: String) = withContext(VoiceRouteContext(request)) {
            actions.execute(name, empty())
        }
        assertEquals("start_unconfirmed", reason(command("start-1", "start_local_server")))
        backend.runtime = backend.runtime.copy(running = true)
        assertEquals("runtime_action_already_attempted", reason(command("start-1", "stop_local_server")))
        assertEquals("runtime_action_already_attempted", reason(command("retry-2", "restart_local_server")))
        assertEquals("stopped", json(command("cancel-2", "stop_local_server"))["state"]!!.jsonPrimitive.content)
        assertEquals("runtime_action_already_attempted", reason(command("start-1", "start_local_server")))
        backend.runtime = backend.runtime.copy(running = true)
        assertEquals("runtime_action_already_attempted", reason(command("cancel-2", "stop_local_server")))
        assertEquals(1, backend.startCalls)
        assertEquals(1, backend.stopCalls)
    }

    @Test fun lateLocalStartCancellationCannotStopADifferentRuntimeInstallation() = runBlocking {
        val backend = Fake().apply { startWorks = false }
        val actions = actions(backend)
        val start = withContext(VoiceRouteContext("start-1")) {
            actions.execute("start_local_server", empty())
        }
        assertEquals("start_unconfirmed", reason(start))
        backend.runtime = backend.runtime.copy(running = true, version = "2.2.8")
        val cancel = withContext(VoiceRouteContext("cancel-2")) {
            actions.execute("stop_local_server", empty())
        }
        assertEquals("runtime_scope_changed", reason(cancel))
        assertEquals(1, backend.startCalls)
        assertEquals(0, backend.stopCalls)
    }

    @Test fun newInputDuringHealthCannotAdmitAConnectionButANewRequestCan() = runBlocking {
        val backend = Fake()
        val actions = actions(backend)
        var admitted = true
        backend.onHealth = { admitted = false }
        val result = withContext(VoiceRouteContext("request-1") + VoiceAdmissionContext { admitted }) {
            actions.execute("connect_server", args("server-a"))
        }
        assertEquals("new_input_before_admission", reason(result))
        assertEquals(0, backend.connectCalls)
        admitted = true
        backend.onHealth = {}
        val next = withContext(VoiceRouteContext("request-2") + VoiceAdmissionContext { admitted }) {
            actions.execute("connect_server", args("server-a"))
        }
        assertEquals("connected", json(next)["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.connectCalls)
    }
}
