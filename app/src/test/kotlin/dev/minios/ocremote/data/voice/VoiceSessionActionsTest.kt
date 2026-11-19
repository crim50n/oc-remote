package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceSessionActionsTest {
    private val original = Session("ses_original", directory = "/original", projectId = "prj_one",
        serverId = "server-one", time = Session.Time(1, 2))
    private val other = original.copy(id = "ses_other")
    private val conn = ServerConnection("https://fixture.invalid", "Bearer SECRET")
    private class Gateway : VoiceSessionActionsGateway {
        var creates = 0
        var switches = 0
        var aborts = 0
        var abortFailure = false
        var throwCreate = false
        var throwSwitch = false
        var v2 = true
        var returned: Session? = null
        var catalog = ProviderCatalogResponse(listOf(ProviderInfo("p", "Provider",
            models = mapOf("m" to ProviderModel("m", "p", "Model",
                variants = mapOf("high" to JsonObject(emptyMap())))))), connected = listOf("p"))
        override suspend fun create(scope: VoiceAppReadTools.Scope, title: String): Session {
            creates++
            if (throwCreate) throw IllegalStateException("Lost ACK")
            return scope.session.copy(id = "ses_created", title = title, parentId = null)
        }
        override suspend fun models(scope: VoiceAppReadTools.Scope) = catalog
        override suspend fun protocol(scope: VoiceAppReadTools.Scope) =
            if (v2) ServerProtocol.V2 else ServerProtocol.V1
        override suspend fun model(scope: VoiceAppReadTools.Scope, provider: String, id: String, variant: String?) {
            switches++
            returned = scope.session.copy(model = Session.Model(id, provider, variant))
            if (throwSwitch) throw IllegalStateException("Lost ACK")
        }
        override suspend fun session(scope: VoiceAppReadTools.Scope): Session =
            returned ?: scope.session
        override suspend fun abort(scope: VoiceAppReadTools.Scope): Boolean {
            aborts++
            if (abortFailure) throw IllegalStateException("Lost abort acknowledgement")
            return true
        }
    }
    private var alive = true
    private var current = true
    private var busy = true
    private var approval = true
    private val scopes = mutableListOf<String>()
    private fun fixture(api: Gateway) = VoiceSessionActions(api, { id ->
        scopes += id
        (when (id) {
            "ses_original" -> original
            "ses_other" -> other
            else -> null
        })?.let {
            VoiceAppReadTools.Scope("server-one", it, conn,
                ServerConnectionSnapshot(true, true, 1L, 1L))
        }
    }, { current }, "ses_original", { alive }, { busy }, { approval })
    private fun args(vararg p: Pair<String, JsonElement>) = buildJsonObject { p.forEach { (k, v) -> put(k, v) } }
    private fun result(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun reason(s: String) = result(s)["reason"]!!.jsonPrimitive.content

    @Test fun draftsDoNotMutateAndCreationOnlyOnce() = runBlocking {
        val api = Gateway()
        val actions = fixture(api)
        val draft = result(actions.execute("new_session_draft", args("title" to JsonPrimitive("New one"))))
        assertEquals("draft_ready", draft["status"]!!.jsonPrimitive.content)
        assertEquals(0, api.creates)
        val id = draft["draft_id"]!!
        val created = result(actions.execute("create_session", args("draft_id" to id)))
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        assertEquals("ses_created", created["session_id"]!!.jsonPrimitive.content)
        assertEquals(1, api.creates)
        assertEquals("creation_already_attempted",
            reason(actions.execute("create_session", args("draft_id" to id))))
    }

    @Test fun creationFailureNeverSubmitsDuplicateOrPretendsSuccess() = runBlocking {
        val api = Gateway().apply { throwCreate = true }
        val actions = fixture(api)
        val id = result(actions.execute("new_session_draft",
            args("title" to JsonPrimitive("A"))))["draft_id"]!!
        assertEquals("mutation_unconfirmed", reason(actions.execute("create_session", args("draft_id" to id))))
        api.throwCreate = false
        assertEquals("creation_already_attempted", reason(actions.execute("create_session", args("draft_id" to id))))
        assertEquals(1, api.creates)
    }

    @Test fun catalogContainsOnlyConnectedModelsWithoutAuth() = runBlocking {
        val api = Gateway().apply {
            catalog = catalog.copy(all = catalog.all + ProviderInfo("other", "Other",
                key = "DONT LEAK", models = mapOf("secret" to ProviderModel("secret", "other", "Secret"))))
        }
        val actions = fixture(api)
        val response = result(actions.execute("list_models", args("session_id" to JsonNull)))
        val models = response["models"]!!.jsonArray
        assertEquals(1, models.size)
        assertEquals("m", models.single().jsonObject["model_id"]!!.jsonPrimitive.content)
        assertFalse(response.toString().contains("DONT LEAK"))
    }

    @Test fun switchesTargetOnlyAfterConfirmingProviderAndVariant() = runBlocking {
        val api = Gateway()
        val actions = fixture(api)
        assertEquals("unknown_or_disconnected_model", reason(actions.execute("switch_model",
            args("session_id" to JsonPrimitive("ses_other"),
                "provider_id" to JsonPrimitive("wrong"), "model_id" to JsonPrimitive("m"),
                "variant" to JsonPrimitive("high")))))
        val response = result(actions.execute("switch_model", args(
            "session_id" to JsonPrimitive("ses_other"), "provider_id" to JsonPrimitive("p"),
            "model_id" to JsonPrimitive("m"), "variant" to JsonPrimitive("high"))))
        assertEquals("ok", response["status"]!!.jsonPrimitive.content)
        assertEquals("ses_other", response["session_id"]!!.jsonPrimitive.content)
        assertEquals(1, api.switches)
        assertEquals("model_change_already_attempted", reason(actions.execute("switch_model", args(
            "session_id" to JsonPrimitive("ses_other"), "provider_id" to JsonPrimitive("p"),
            "model_id" to JsonPrimitive("m"), "variant" to JsonPrimitive("high")))))
    }

    @Test fun switchRejectsV1AndLostAckNeverRetries() = runBlocking {
        val api = Gateway().apply { v2 = false }
        val actions = fixture(api)
        val parameters = args("session_id" to JsonPrimitive("ses_original"),
            "provider_id" to JsonPrimitive("p"), "model_id" to JsonPrimitive("m"), "variant" to JsonNull)
        assertEquals("requires_v2", reason(actions.execute("switch_model", parameters)))
        assertEquals(0, api.switches)
        api.v2 = true; api.throwSwitch = true
        assertEquals("mutation_unconfirmed", reason(actions.execute("switch_model", parameters)))
        api.throwSwitch = false
        assertEquals("model_change_already_attempted", reason(actions.execute("switch_model", parameters)))
        assertEquals(1, api.switches)
    }

    @Test fun interruptRequiresActiveSessionVisibleConfirmationAndExactServer() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        val targetArgs = args("server_id" to JsonPrimitive("server-one"),
            "session_id" to JsonPrimitive("ses_other"))
        assertEquals("wrong_server", reason(tool.execute("interrupt_session", args(
            "server_id" to JsonPrimitive("wrong"), "session_id" to JsonPrimitive("ses_other")))))
        busy = false
        assertEquals("session_not_running", reason(tool.execute("interrupt_session", targetArgs)))
        busy = true; approval = false
        assertEquals("confirmation_denied", reason(tool.execute("interrupt_session", targetArgs)))
        assertEquals(0, api.aborts)
        approval = true
        val result = result(tool.execute("interrupt_session", targetArgs))
        assertEquals("interrupt_requested", result["status"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("ses_other"), result["session_id"])
        assertEquals("interrupt_already_attempted", reason(tool.execute("interrupt_session", targetArgs)))
        assertEquals(1, api.aborts)
    }

    @Test fun lostInterruptAckIsNeverRetriedAndDoesNotPretendCompletion() = runBlocking {
        val api = Gateway().apply { abortFailure = true }
        val tool = fixture(api)
        val targetArgs = args("server_id" to JsonPrimitive("server-one"),
            "session_id" to JsonPrimitive("ses_other"))
        assertEquals("mutation_unconfirmed", reason(tool.execute("interrupt_session", targetArgs)))
        api.abortFailure = false
        assertEquals("interrupt_already_attempted", reason(tool.execute("interrupt_session", targetArgs)))
        assertEquals(1, api.aborts)
        current = false
        assertEquals("stale_scope", reason(tool.execute("interrupt_session", args(
            "server_id" to JsonPrimitive("server-one"), "session_id" to JsonPrimitive("ses_original")))))
        current = true
    }

    @Test fun staleCallAndDisconnectedScopeCannotWrite() = runBlocking {
        val api = Gateway()
        val actions = fixture(api)
        val draft = result(actions.execute("new_session_draft", args("title" to JsonPrimitive("New"))))
        current = false
        assertEquals("stale_scope", reason(actions.execute("create_session", args("draft_id" to draft["draft_id"]!!))))
        current = true
        alive = false
        assertEquals("call_closed", reason(actions.execute("create_session", args("draft_id" to draft["draft_id"]!!))))
        assertEquals(0, api.creates)
    }
}
