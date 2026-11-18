package dev.minios.ocremote.ui.screens.server

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.voice.OpenAiPhoneVoiceApi
import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.data.voice.voiceEngineFactory
import dev.minios.ocremote.data.voice.voiceSession
import dev.minios.ocremote.data.voice.voiceSetup
import dev.minios.ocremote.data.voice.voiceRealtimeRtcSession
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceModelSelectionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val phone = VoiceCredentialSource.PHONE_OPENAI_KEY
    private val broker = VoiceCredentialSource.SERVER_BROKER
    private val chosen = "gpt-realtime-mini"
    private val old = "gpt-realtime-2.1"

    @Test fun lateCatalogThenDoneAndPreferenceReopenKeepExactChoiceThroughActualPhoneRequest() = runTest {
        val json = Json { ignoreUnknownKeys = true }
        val now = 2_000_000_000_000L
        val file = temporary.root.resolve("selection.preferences_pb")
        val storeOwner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(storeOwner + Dispatchers.IO)) { file }
        val preferences = VoicePreferences(store)
        val catalog = CompletableDeferred<VoiceModels>()
        var reads = 0
        val first = VoiceController(this, {
            if (++reads == 1) phoneModels() else catalog.await()
        }, { _, _, _, _, _, _, _ -> error("No call before Done") }, { true }, { 1 })
        try {
            preferences.source(phone)
            preferences.model(phone, old)
            preferences.model(broker, "gpt-live-1")
            val saved = preferences.read()
            first.credentialSource(saved.source, saved.model(saved.source))
            first.open(); runCurrent()
            first.refresh(); runCurrent()
            // The already-open dropdown can deliver a click before the late catalog completes.
            first.select(chosen)
            assertEquals(chosen, first.state.value.selected)
            catalog.complete(phoneModels()); runCurrent()
            assertEquals(chosen, first.state.value.selected)
            // Done persists the controller's accepted selection, never an older preferred label.
            preferences.source(phone)
            preferences.model(phone, requireNotNull(first.state.value.selected))
            first.close(); runCurrent()
        } finally {
            first.close()
            storeOwner.cancelAndJoin()
        }

        val reopenedOwner = SupervisorJob()
        val reopenedStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(reopenedOwner + Dispatchers.IO),
        ) { file }
        try {
            val saved = VoicePreferences(reopenedStore).read()
            assertEquals(chosen, saved.phoneModel)
            assertEquals("gpt-live-1", saved.serverModel)
            var requests = 0
            val fixture = FixtureEngine { request ->
                requests++
                when (request.url.encodedPath) {
                    "/v1/realtime/client_secrets" -> {
                        assertEquals(chosen, request.jsonBody(json)["session"]!!.jsonObject["model"]!!.jsonPrimitive.content)
                        FixtureResponse("""{"value":"ek_SYNTHETIC","expires_at":2000000060,"session":{"id":"sess_fixture","type":"realtime","model":"$chosen"}}""")
                    }
                    "/v1/realtime/calls" -> {
                        assertEquals("Bearer ek_SYNTHETIC", request.headers[HttpHeaders.Authorization])
                        FixtureResponse("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n", 201,
                            headersOf(HttpHeaders.ContentType, "application/sdp"))
                    }
                    else -> error("No other endpoint")
                }
            }
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(fixture)) { now }.use { api ->
                PhoneVoiceKey.fromUserInput("sk_SYNTHETIC".toCharArray()).use { key ->
                    val snapshot = CompletableDeferred<VoiceModel>()
                    val reopened = VoiceController(this, { phoneModels() },
                        { model, _, _, _, _, ready, _ ->
                            snapshot.complete(model)
                            ready()
                            awaitCancellation()
                        }, { true }, { 1 })
                    reopened.credentialSource(saved.source, saved.model(saved.source))
                    reopened.credentialReady(true)
                    reopened.open(); runCurrent()
                    assertEquals(chosen, reopened.state.value.selected)
                    reopened.permissionResult(reopened.permissionRequest()!!, true); runCurrent()
                    // Exercise the exact immutable model handed to the media adapter, without audio IO.
                    val model = snapshot.await()
                    val base = voiceRealtimeRtcSession(voiceSession(VoiceEngine.REALTIME, ""))
                    val ticket = api.session(key, model.model, base, "webrtc",
                        "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n") { true }
                    assertEquals("webrtc", ticket.type)
                    val update = voiceSetup(VoiceEngine.REALTIME, model.model, base)
                    // The model is bound at token minting, not a later session.update override.
                    assertNull(update["session"]!!.jsonObject["model"])
                    assertEquals(2, requests)
                    reopened.close(); runCurrent()
                }
            }
        } finally { reopenedOwner.cancelAndJoin() }
    }

    @Test fun rememberedChoiceIsSeededBeforeDelayedCatalogAndDoesNotBecomeItsDefault() = runTest {
        val catalog = CompletableDeferred<VoiceModels>()
        val controller = VoiceController(this, { catalog.await() },
            { _, _, _, _, _, _, _ -> error("No calls") }, { true }, { 1 })
        controller.credentialSource(phone, chosen)
        controller.open(); runCurrent()
        assertEquals(chosen, controller.state.value.selected)
        catalog.complete(phoneModels()); runCurrent()
        assertEquals(chosen, controller.state.value.selected)
        controller.refresh(); runCurrent()
        assertEquals(chosen, controller.state.value.selected)
        controller.close(); controller.open(); runCurrent()
        assertEquals(chosen, controller.state.value.selected)
        controller.close(); runCurrent()
    }

    @Test fun sourceSwitchesRestoreOnlyTheirOwnChoiceAndUnavailableChoiceNeverFallsBack() = runTest {
        var source = phone
        var revision = 1L
        val controller = VoiceController(this, {
            if (source == phone) phoneModels()
            else VoiceModels(listOf(VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)), "gpt-live-1")
        }, { _, _, _, _, _, _, _ -> error("No calls") }, { true }, { revision })
        controller.credentialSource(phone, chosen)
        controller.open(); runCurrent()
        assertEquals(chosen, controller.state.value.selected)
        source = broker; revision++
        controller.credentialSource(broker, "gpt-live-1")
        controller.environmentChanged(); controller.refresh(); runCurrent()
        assertEquals("gpt-live-1", controller.state.value.selected)
        source = phone; revision++
        controller.credentialSource(phone, chosen)
        controller.environmentChanged(); controller.refresh(); runCurrent()
        assertEquals(chosen, controller.state.value.selected)
        controller.credentialSource(phone, "gpt-realtime-unavailable")
        controller.refresh(); runCurrent()
        assertEquals("gpt-realtime-unavailable", controller.state.value.selected)
        assertFalse(controller.state.value.canStart)
        assertNull(controller.permissionRequest())
        controller.close(); runCurrent()
    }

    @Test fun selectionCannotChangeAnActiveCallsCapturedModel() = runTest {
        val captured = mutableListOf<String>()
        val controller = VoiceController(this, { phoneModels() }, { model, _, _, _, _, ready, _ ->
            captured += model.model
            ready()
            awaitCancellation()
        }, { true }, { 1 })
        controller.credentialSource(phone, old)
        controller.credentialReady(true)
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.select(chosen)
        assertEquals(old, controller.state.value.selected)
        assertEquals(listOf(old), captured)
        controller.stop(); runCurrent()
        controller.select(chosen)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(listOf(old, chosen), captured)
        controller.close(); runCurrent()
    }
}
