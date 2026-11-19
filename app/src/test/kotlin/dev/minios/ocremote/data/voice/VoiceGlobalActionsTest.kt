package dev.minios.ocremote.data.voice

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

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
        override suspend fun server(id: String) = servers[id]
        override suspend fun health(id: String) = health
        override suspend fun connect(id: String): Boolean {
            connectCalls++
            if (connectWorks) servers[id] = servers.getValue(id).copy(connected = true)
            return connectWorks
        }
        override suspend fun disconnect(id: String): Boolean {
            disconnectCalls++
            if (disconnectWorks) servers[id] = servers.getValue(id).copy(connected = false)
            return disconnectWorks
        }
        override suspend fun runtime() = runtime
        override suspend fun startLocal(): Boolean {
            startCalls++
            runtime = runtime.copy(running = true)
            return true
        }
        override suspend fun stopLocal(): Boolean {
            stopCalls++
            runtime = runtime.copy(running = false)
            return true
        }
    }
    private fun json(result: String) = Json.parseToJsonElement(result).jsonObject
    private fun reason(result: String) = json(result)["reason"]!!.jsonPrimitive.content
    private fun args(id: String) = buildJsonObject { put("server_id", id) }
    private fun empty() = buildJsonObject { }
    private fun actions(fake: Fake, approved: Boolean = true) =
        VoiceGlobalActions(fake, { _,_,_ -> approved }, { fake.live })

    @Test fun nativeConnectionIsObservedAndCannotBeResubmitted() = runBlocking {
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
        assertEquals("server_action_already_attempted",
            reason(a.execute("disconnect_server", args("server-a"))))
    }
    @Test fun healthFailureAndUnknownServerCannotStartService() = runBlocking {
        val backend = Fake().apply { health = false }
        val a = actions(backend)
        assertEquals("unknown_server", reason(a.execute("connect_server", args("unknown"))))
        assertEquals("server_unhealthy", reason(a.execute("connect_server", args("server-a"))))
        assertEquals(0, backend.connectCalls)
    }
    @Test fun nativeDisconnectRequiresExplicitUserConfirmation() = runBlocking {
        val backend = Fake().apply { servers["server-a"] = servers.getValue("server-a").copy(connected = true) }
        val denied = actions(backend, approved = false)
        assertEquals("user_confirmation_missing_or_denied",
            reason(denied.execute("disconnect_server", args("server-a"))))
        assertEquals(0, backend.disconnectCalls)
        assertEquals("disconnected",
            json(actions(backend).execute("disconnect_server", args("server-a")))
                ["state"]!!.jsonPrimitive.content)
        assertEquals(1, backend.disconnectCalls)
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
    @Test fun stoppedOrUnavailableRuntimeNeverStartsWithoutApproval() = runBlocking {
        val backend = Fake()
        val a = actions(backend, approved = false)
        assertEquals("user_confirmation_missing_or_denied",
            reason(a.execute("start_local_server", empty())))
        assertEquals(0, backend.startCalls)
        backend.runtime = backend.runtime.copy(supported = false)
        assertEquals("unavailable_in_play", reason(a.execute("start_local_server", empty())))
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
}
