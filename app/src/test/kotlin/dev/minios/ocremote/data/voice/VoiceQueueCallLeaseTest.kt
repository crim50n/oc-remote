package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.V2InboxItem
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceQueueCallLeaseTest {
    private val conn = ServerConnection("https://example.invalid", "Bearer FIXTURE")
    private var appCurrent = true
    private var scopeCurrent = true
    private var viewed: VoiceViewedSession? = null
    private var resolved = mutableListOf<String>()
    private var targetServer = "server-one"

    private val sessionA = Session("ses_a", serverId = "server-one", directory = "/project",
        time = Session.Time(1, 2))
    private val sessionB = sessionA.copy(id = "ses_b")

    private class FakeInbox : VoiceInboxGateway {
        var v2 = true
        var steerWrites = 0
        var cancelWrites = 0
        var reads = 0
        var failAfterSteer = false
        var failAfterCancel = false
        var mutateBeforeSteer: (() -> Unit)? = null
        val rows = mutableMapOf<String, MutableList<V2InboxItem>>()

        override suspend fun supportsQueue(connection: ServerConnection): Boolean = v2
        override suspend fun list(connection: ServerConnection, sessionId: String): List<V2InboxItem> {
            reads++
            return rows[sessionId]?.toList().orEmpty()
        }

        override suspend fun steer(connection: ServerConnection, sessionId: String, messageId: String) {
            steerWrites++
            mutateBeforeSteer?.invoke()
            rows[sessionId]?.replaceAll {
                if (it.id == messageId) it.copy(delivery = "steer") else it
            }
            if (failAfterSteer) throw IllegalStateException("unknown transport response")
        }

        override suspend fun cancel(connection: ServerConnection, sessionId: String, messageId: String) {
            cancelWrites++
            rows[sessionId]?.removeAll { it.id == messageId }
            if (failAfterCancel) throw IllegalStateException("unknown transport response")
        }
    }

    private fun row(id: String, sessionId: String = "ses_a", delivery: String = "queue",
        kind: String = "user", text: String = "Original task") = V2InboxItem(
        id, sessionId, kind, buildJsonObject { put("text", text) }, delivery, TimeInfo(100)
    )

    private fun fixture(
        backend: FakeInbox, current: () -> Boolean = { appCurrent },
    ) = VoiceQueueCallLease(backend, { sessionId ->
        resolved += sessionId
        val session = when (sessionId) { "ses_a" -> sessionA; "ses_b" -> sessionB; else -> null }
        session?.let {
            VoiceAppReadTools.Scope(targetServer, it, conn, ServerConnectionSnapshot(true, true, 1, 3))
        }
    }, { scope -> scopeCurrent && scope.serverId == "server-one" },
        { viewed }, "server-one", "ses_a", current)

    private fun args(session: String? = null, message: String? = null) = buildJsonObject {
        put("session_id", session?.let(::JsonPrimitive) ?: JsonNull)
        if (message != null) put("message_id", message)
    }

    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun status(value: String) = json(value)["status"]!!.jsonPrimitive.content
    private fun reason(value: String) = json(value)["reason"]!!.jsonPrimitive.content

    @Test fun listIsReadOnlyAndDefaultsToViewedSessionWithoutLeaks() = runBlocking {
        val remote = FakeInbox()
        remote.rows["ses_a"] = mutableListOf(row("msg_a"))
        remote.rows["ses_b"] = mutableListOf(
            row("msg_b", "ses_b", text = "private".repeat(100)),
            row("msg_tool", "ses_b", kind = "assistant", text = "do not expose"))
        viewed = VoiceViewedSession("server-one", "ses_b", "/project")
        val lease = fixture(remote)
        val list = json(lease.execute("list_queued", args()))
        assertEquals("ok", list["status"]!!.jsonPrimitive.content)
        assertEquals("ses_b", list["session_id"]!!.jsonPrimitive.content)
        val messages = list["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("msg_b", messages.single().jsonObject["message_id"]!!.jsonPrimitive.content)
        assertEquals(260, messages.single().jsonObject["preview"]!!.jsonPrimitive.content.length)
        assertFalse(list.toString().contains("msg_tool"))
        assertEquals(0, remote.cancelWrites + remote.steerWrites)
        viewed = VoiceViewedSession("another-server", "ses_b", "/project")
        val original = json(lease.execute("list_queued", args()))
        assertEquals("ses_a", original["session_id"]!!.jsonPrimitive.content)
    }

    @Test fun queueMustBeListedAndFreshlyUnchangedBeforeSteering() = runBlocking {
        val remote = FakeInbox().apply { rows["ses_a"] = mutableListOf(row("msg_a")) }
        val lease = fixture(remote)
        assertEquals("list_queued_required", reason(lease.execute("steer_queued", args("ses_a", "msg_a"))))
        assertEquals(0, remote.steerWrites)
        assertEquals("ok", status(lease.execute("list_queued", args("ses_a"))))
        remote.rows["ses_a"]!![0] = row("msg_a", text = "Changed while model was reasoning")
        assertEquals("queue_item_changed", reason(lease.execute("steer_queued", args("ses_a", "msg_a"))))
        assertEquals(0, remote.steerWrites)
        assertEquals("ok", status(lease.execute("list_queued", args("ses_a"))))
        val result = json(lease.execute("steer_queued", args("ses_a", "msg_a")))
        assertEquals("ok", result["status"]!!.jsonPrimitive.content)
        assertEquals("steer", result["delivery"]!!.jsonPrimitive.content)
        assertEquals(1, remote.steerWrites)
        assertEquals("mutation_already_attempted",
            reason(lease.execute("steer_queued", args("ses_a", "msg_a"))))
        assertEquals(1, remote.steerWrites)
    }

    @Test fun cancellationNeverClaimsUndeliveredOrAbortsWorkAndCannotReplay() = runBlocking {
        val remote = FakeInbox().apply { rows["ses_a"] = mutableListOf(row("msg_a")) }
        val lease = fixture(remote)
        lease.execute("list_queued", args("ses_a"))
        val result = json(lease.execute("cancel_queued", args("ses_a", "msg_a")))
        assertEquals("unconfirmed", result["status"]!!.jsonPrimitive.content)
        assertEquals("absent_from_queue", result["reason"]!!.jsonPrimitive.content)
        assertEquals(1, remote.cancelWrites)
        assertEquals("mutation_already_attempted",
            reason(lease.execute("cancel_queued", args("ses_a", "msg_a"))))
        assertEquals(1, remote.cancelWrites)
    }

    @Test fun confirmedSteeringCanBeCancelledOnlyAfterAnotherExplicitFreshList() = runBlocking {
        val remote = FakeInbox().apply { rows["ses_a"] = mutableListOf(row("msg_a")) }
        val lease = fixture(remote)
        lease.execute("list_queued", args("ses_a"))
        assertEquals("ok", status(lease.execute("steer_queued", args("ses_a", "msg_a"))))
        assertEquals("list_queued_required",
            reason(lease.execute("cancel_queued", args("ses_a", "msg_a"))))
        assertEquals("ok", status(lease.execute("list_queued", args("ses_a"))))
        val cancellation = json(lease.execute("cancel_queued", args("ses_a", "msg_a")))
        assertEquals("unconfirmed", cancellation["status"]!!.jsonPrimitive.content)
        assertEquals(1, remote.steerWrites)
        assertEquals(1, remote.cancelWrites)
        assertEquals("mutation_already_attempted",
            reason(lease.execute("cancel_queued", args("ses_a", "msg_a"))))
    }

    @Test fun concurrentPromotionAfterSteeringRequestCannotBeClaimedAsSucceeded() = runBlocking {
        val remote = FakeInbox().apply {
            rows["ses_a"] = mutableListOf(row("msg_a"))
            mutateBeforeSteer = { rows["ses_a"]?.clear() }
        }
        val lease = fixture(remote)
        lease.execute("list_queued", args("ses_a"))
        val result = json(lease.execute("steer_queued", args("ses_a", "msg_a")))
        assertEquals("unconfirmed", result["status"]!!.jsonPrimitive.content)
        assertEquals("queue_item_moved_or_changed", result["reason"]!!.jsonPrimitive.content)
        lease.execute("list_queued", args("ses_a"))
        assertEquals("mutation_already_attempted",
            reason(lease.execute("cancel_queued", args("ses_a", "msg_a"))))
        assertEquals(1, remote.steerWrites)
        assertEquals(0, remote.cancelWrites)
    }

    @Test fun ambiguousWriteIsQuarantinedEvenAfterSubsequentListAndAcrossActions() = runBlocking {
        val remote = FakeInbox().apply {
            rows["ses_a"] = mutableListOf(row("msg_a"))
            failAfterSteer = true
        }
        val lease = fixture(remote)
        lease.execute("list_queued", args("ses_a"))
        assertEquals("mutation_unconfirmed",
            reason(lease.execute("steer_queued", args("ses_a", "msg_a"))))
        lease.execute("list_queued", args("ses_a"))
        assertEquals("mutation_already_attempted",
            reason(lease.execute("cancel_queued", args("ses_a", "msg_a"))))
        assertEquals(1, remote.steerWrites)
        assertEquals(0, remote.cancelWrites)
    }

    @Test fun oldScopeAndV1NeverCallMutationEndpoints() = runBlocking {
        val remote = FakeInbox().apply { rows["ses_a"] = mutableListOf(row("msg_a")) }
        val lease = fixture(remote)
        remote.v2 = false
        assertEquals("requires_v2", reason(lease.execute("list_queued", args("ses_a"))))
        assertEquals(0, remote.reads)
        remote.v2 = true
        lease.execute("list_queued", args("ses_a"))
        scopeCurrent = false
        assertEquals("stale_scope", reason(lease.execute("steer_queued", args("ses_a", "msg_a"))))
        assertEquals(0, remote.steerWrites)
        scopeCurrent = true
        appCurrent = false
        assertEquals("call_closed", reason(lease.execute("cancel_queued", args("ses_a", "msg_a"))))
        assertEquals(0, remote.cancelWrites)
    }

    @Test fun foreignSessionOrDuplicateServerSnapshotIsNotAnExecutableTarget() = runBlocking {
        val remote = FakeInbox().apply { rows["ses_a"] = mutableListOf(row("msg_a")) }
        val lease = fixture(remote)
        assertEquals("unknown_or_disconnected_session",
            reason(lease.execute("list_queued", args("ses_unknown"))))
        lease.execute("list_queued", args("ses_a"))
        targetServer = "other-server"
        assertEquals("scope_denied", reason(lease.execute("cancel_queued", args("ses_a", "msg_a"))))
        assertEquals(0, remote.cancelWrites)
    }

    @Test fun modelSchemasRequireExactQueueNamesIdsAndNothingMore() {
        for (name in listOf("steer_queued", "cancel_queued")) {
            VoiceAssistantProtocol.validate(name, args("ses_a", "msg_abc"))
            assertThrows(IllegalArgumentException::class.java) {
                VoiceAssistantProtocol.validate(name, buildJsonObject {
                    put("session_id", "ses_a"); put("message_id", "not_msg")
                })
            }
            assertThrows(IllegalArgumentException::class.java) {
                VoiceAssistantProtocol.validate(name, buildJsonObject {
                    put("session_id", "ses_a"); put("message_id", "msg_abc"); put("text", "bad")
                })
            }
        }
        VoiceAssistantProtocol.validate("list_queued", args())
        VoiceAssistantProtocol.validate("list_queued", buildJsonObject {
            put("session_id", JsonNull); put("server_id", "someone_else")
        }) // The schema routes an explicit server; each bound handler still enforces its own server.
    }
    @Test fun explicitForeignServerIsRejectedBeforeResolutionReadOrMutation() = runBlocking {
        val remote = FakeInbox()
        val lease = fixture(remote)
        for (name in listOf("list_queued", "steer_queued", "cancel_queued")) {
            val params = buildJsonObject {
                put("server_id", "someone_else"); put("session_id", "ses_a")
                if (name != "list_queued") put("message_id", "msg_a")
            }
            assertEquals("scope_denied", reason(lease.execute(name, params)))
        }
        assertTrue(resolved.isEmpty())
        assertEquals(0, remote.reads + remote.steerWrites + remote.cancelWrites)
        assertEquals("ok", status(lease.execute("list_queued", buildJsonObject {
            put("server_id", "server-one"); put("session_id", "ses_a")
        })))
    }

    @Test fun resolverCannotSubstituteAnotherServerEvenWhenItsCurrentCheckPasses() = runBlocking {
        val remote = FakeInbox()
        val lease = VoiceQueueCallLease(remote, {
            VoiceAppReadTools.Scope("other", sessionA, conn, ServerConnectionSnapshot(true, true, 1, 3))
        }, { true }, { null }, "server-one", "ses_a", { true })
        assertEquals("scope_denied", reason(lease.execute("list_queued", args("ses_a"))))
        assertEquals(0, remote.reads + remote.steerWrites + remote.cancelWrites)
    }

}
