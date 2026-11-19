package dev.minios.ocremote.voice

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.data.voice.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only synthetic app state: never touches a real connection, process or account. */
@RunWith(AndroidJUnit4::class)
class VoiceGlobalActionsContractTest {
    private class Fixture : VoiceGlobalGateway {
        var state = VoiceGlobalServer("server", "Configured server", true, false, 9)
        var actions = 0
        override suspend fun server(id: String) = state.takeIf { id == "server" }
        override suspend fun health(id: String) = true
        override suspend fun connect(id: String): Boolean { actions++; state = state.copy(connected = true); return true }
        override suspend fun disconnect(id: String): Boolean { actions++; state = state.copy(connected = false); return true }
        override suspend fun runtime() = VoiceRuntimeInfo(false, false, false, false, null, null)
        override suspend fun startLocal() = error("Never run local runtime on a fake")
        override suspend fun stopLocal() = error("Never run local runtime on a fake")
    }

    @Test fun appControlRequiresNativeConfirmationBeforeSendingServiceAction() = runBlocking {
        val fixture = Fixture()
        val denied = VoiceGlobalActions(fixture, { _, _, _ -> false }, { true })
        val args = buildJsonObject { put("server_id", "server") }
        val no = Json.parseToJsonElement(denied.execute("disconnect_server", args)).jsonObject
        assertEquals("user_confirmation_missing_or_denied", no["reason"]!!.jsonPrimitive.content)
        assertEquals(0, fixture.actions)
        val accepted = VoiceGlobalActions(fixture, { _, _, _ -> true }, { true })
        val yes = Json.parseToJsonElement(accepted.execute("disconnect_server", args)).jsonObject
        assertEquals("disconnected", yes["state"]!!.jsonPrimitive.content)
        assertEquals(1, fixture.actions)
        val restored = Json.parseToJsonElement(accepted.execute("connect_server", args)).jsonObject
        assertEquals("connected", restored["state"]!!.jsonPrimitive.content)
        assertEquals(2, fixture.actions)
    }

    @Test fun serverModelRouteCanDenyGlobalOperationWithoutServiceActions() = runBlocking {
        val fixture = Fixture()
        val actions = VoiceGlobalActions(fixture, { _, _, _ -> false }, { false })
        val response = Json.parseToJsonElement(actions.execute("connect_server",
            buildJsonObject { put("server_id", "server") })).jsonObject
        assertEquals("call_closed", response["reason"]!!.jsonPrimitive.content)
        assertEquals(0, fixture.actions)
    }
}
