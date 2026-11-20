package dev.minios.ocremote.voice

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.data.voice.VoiceAppReadTools
import dev.minios.ocremote.data.voice.VoiceSessionActions
import dev.minios.ocremote.data.voice.VoiceSessionActionsGateway
import dev.minios.ocremote.data.voice.VoiceSessionDraftLocation
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceSessionActionsContractTest {
    private val source = Session("ses_original", directory = "/sample",
        serverId = "one", time = Session.Time(1, 2))
    private class Api : VoiceSessionActionsGateway {
        var writes = 0
        override suspend fun create(location: VoiceSessionDraftLocation, title: String): Session {
            writes++
            return Session("ses_new", title = title, directory = location.directory,
                projectId = location.projectId.orEmpty(), time = Session.Time(1, 2))
        }
        override suspend fun models(scope: VoiceAppReadTools.Scope) =
            ProviderCatalogResponse(emptyList())
        override suspend fun protocol(scope: VoiceAppReadTools.Scope) = ServerProtocol.V2
        override suspend fun model(scope: VoiceAppReadTools.Scope, provider: String, id: String, variant: String?) {
            writes++
        }
        override suspend fun session(scope: VoiceAppReadTools.Scope) = scope.session
        override suspend fun abort(scope: VoiceAppReadTools.Scope): Boolean {
            writes++
            return true
        }
    }
    @Test fun creationRequiresLiveCallAndNeverDuplicatesAfterAcknowledgement() = runBlocking {
        val api = Api()
        var alive = true
        val actions = VoiceSessionActions(api, { id ->
            if (id == "ses_original") VoiceAppReadTools.Scope(
                "one", source, ServerConnection("https://fixture.invalid", null),
                ServerConnectionSnapshot(true, true, 1, 1)) else null
        }, { true }, "ses_original", { alive }, showDraft = { _, _, _ -> true })
        fun args(key: String, value: JsonElement) =
            buildJsonObject { put(key, value) }
        val draft = Json.parseToJsonElement(actions.execute(
            "new_session_draft", args("title", JsonPrimitive("Example")))).jsonObject
        assertEquals(0, api.writes)
        val id = draft.getValue("draft_id")
        val created = Json.parseToJsonElement(actions.execute("create_session", args("draft_id", id))).jsonObject
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        assertEquals(1, api.writes)
        val again = Json.parseToJsonElement(actions.execute("create_session", args("draft_id", id))).jsonObject
        assertEquals("creation_already_attempted", again["reason"]!!.jsonPrimitive.content)
        alive = false
        assertEquals("call_closed", Json.parseToJsonElement(
            actions.execute("list_models", args("session_id", JsonNull))).jsonObject["reason"]!!.jsonPrimitive.content)
    }
}
