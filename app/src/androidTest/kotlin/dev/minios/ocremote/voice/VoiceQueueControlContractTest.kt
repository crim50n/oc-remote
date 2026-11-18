package dev.minios.ocremote.voice

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.V2InboxItem
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.data.voice.VoiceAppReadTools
import dev.minios.ocremote.data.voice.VoiceInboxGateway
import dev.minios.ocremote.data.voice.VoiceQueueCallLease
import dev.minios.ocremote.data.voice.VoiceViewedSession
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Device-level regression: queue control does not own a call or switch the viewed session. */
@RunWith(AndroidJUnit4::class)
class VoiceQueueControlContractTest {
    private class Inbox : VoiceInboxGateway {
        val items = mutableListOf(
            V2InboxItem("msg_alpha", "ses_a", "user",
                buildJsonObject { put("text", "Queued A") }, "queue", TimeInfo(10)))
        var writes = 0

        override suspend fun supportsQueue(connection: ServerConnection) = true
        override suspend fun list(connection: ServerConnection, sessionId: String) = items.toList()
        override suspend fun steer(connection: ServerConnection, sessionId: String, messageId: String) {
            writes++
            items.replaceAll { if (it.id == messageId) it.copy(delivery = "steer") else it }
        }
        override suspend fun cancel(connection: ServerConnection, sessionId: String, messageId: String) {
            writes++
            items.removeAll { it.id == messageId }
        }
    }

    private val conn = ServerConnection("https://fixture.invalid", "Bearer FIXTURE")
    private fun lease(inbox: Inbox, live: () -> Boolean, viewed: () -> VoiceViewedSession?) =
        VoiceQueueCallLease(inbox, { id ->
            if (id == "ses_a") VoiceAppReadTools.Scope("server_a",
                Session("ses_a", time = Session.Time(1, 2), directory = "/project",
                    serverId = "server_a"), conn, ServerConnectionSnapshot(true, true, 1, 1))
            else null
        }, { true }, viewed, "server_a", "ses_a", live)

    private fun arguments(message: String? = null) = buildJsonObject {
        put("session_id", JsonNull)
        if (message != null) put("message_id", message)
    }

    @Test fun alreadyQueuedEntryCanSteerExactlyOnceWithoutChangingView() = runBlocking {
        val inbox = Inbox()
        val visible = VoiceViewedSession("server_a", "ses_a", "/project")
        val queue = lease(inbox, { true }, { visible })
        val list = Json.parseToJsonElement(queue.execute("list_queued", arguments())).jsonObject
        assertEquals(1, list["messages"]!!.jsonArray.size)
        val result = Json.parseToJsonElement(queue.execute("steer_queued", arguments("msg_alpha"))).jsonObject
        assertEquals("ok", result["status"]!!.jsonPrimitive.content)
        assertEquals("steer", inbox.items.single().delivery)
        assertEquals(1, inbox.writes)
        val again = Json.parseToJsonElement(queue.execute("steer_queued", arguments("msg_alpha"))).jsonObject
        assertEquals("mutation_already_attempted", again["reason"]!!.jsonPrimitive.content)
        assertEquals("ses_a", visible.sessionId)
        assertEquals(1, inbox.writes)
        queue.close()
    }

    @Test fun endedCallCanNeverCancelQueuedEntry() = runBlocking {
        val inbox = Inbox()
        var alive = true
        val queue = lease(inbox, { alive }, { null })
        queue.execute("list_queued", arguments())
        alive = false
        val result = Json.parseToJsonElement(queue.execute("cancel_queued", arguments("msg_alpha"))).jsonObject
        assertEquals("call_closed", result["reason"]!!.jsonPrimitive.content)
        assertEquals(0, inbox.writes)
        assertEquals(1, inbox.items.size)
    }
}
