package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.data.voice.*
import org.junit.Assert.*
import org.junit.Test

class VoiceScopeSetupTest {
    private val launch = VoiceSessionLaunch("original", "ses_original", "/repo", null, 1, 1,
        sessionCreatedAt = 1, sessionProjectId = "project")
    private val audio = VoiceModel("gpt-live", "fixture", listOf("webrtc"), true)
    private val state = VoiceUiState(loaded = true, selected = audio.model, models = listOf(audio),
        transport = "webrtc", credentialSource = VoiceCredentialSource.SERVER_BROKER)
    private val ready = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
    private val catalog = VoiceReasoningModels(listOf(ProviderInfo("openai", "OpenAI",
        models = mapOf("text-model" to ProviderModel("text-model", "openai", "Text model")))), loaded = true)
    private fun application() = VoiceSetupState(
        preferencesLoaded = true, preferredModel = audio.model, scopeServerId = "broker",
        availableServers = listOf(VoiceScopeServer("broker", "Broker", true)),
        reasoning = VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_RESPONSES,
            phoneModel = "text-model"), reasoningLoaded = true, reasoningModels = catalog)

    @Test fun defaultsFollowEntryButGlobalHasNoInventedSessionOrServer() {
        val global = VoiceSetupState()
        assertEquals(VoiceAssistantScope.APPLICATION, global.scope)
        assertNull(global.launch)
        assertNull(global.scopeServerId)
        assertEquals(VoiceAssistantGrant(VoiceAssistantScope.APPLICATION), voiceSetupGrant(global))
        val session = VoiceSetupState(launch = launch)
        assertEquals(VoiceAssistantScope.SESSION, session.scope)
        assertEquals(VoiceAssistantGrant(VoiceAssistantScope.SESSION, "original", "ses_original"), voiceSetupGrant(session))
    }

    @Test fun globalSetupCanFinishAndShowCallWithoutAnOriginalSession() {
        val setup = application()
        assertTrue(voiceCanFinishSetup(setup, state, VoicePhoneAccessState(), ready))
        assertFalse(voiceShowsSetup(setup, state, attempted = false))
        assertFalse(voiceCanFinishSetup(setup.copy(scopeServerId = null), state, VoicePhoneAccessState(), ready))
        assertFalse(voiceCanFinishSetup(setup.copy(availableServers = emptyList()), state, VoicePhoneAccessState(), ready))
    }

    @Test fun applicationNeverSilentlyUsesOrReplacesServerReasoning() {
        val choice = VoiceReasoningSelection(source = VoiceReasoningSource.SERVER_MODEL,
            serverProvider = "openai", serverModel = "text-model")
        val setup = application().copy(reasoning = choice)
        assertFalse(voiceScopeReasoningReady(setup))
        assertFalse(voiceCanFinishSetup(setup, state, VoicePhoneAccessState(), ready))
        assertEquals(choice, setup.reasoning)
        assertFalse(voiceCanFinishSetup(application().copy(reasoning = VoiceReasoningSelection()),
            state, VoicePhoneAccessState(), ready))
    }

    @Test fun serverOnlyAssistantRequiresExplicitKnownServerAndProjectButNoSession() {
        val setup = application().copy(scope = VoiceAssistantScope.SERVER,
            reasoning = VoiceReasoningSelection(source = VoiceReasoningSource.SERVER_MODEL,
                serverProvider = "openai", serverModel = "text-model"),
            scopeDirectory = "/repo", availableProjects = listOf(VoiceScopeProject("/repo", "Project")))
        assertNull(setup.launch)
        assertTrue(voiceCanFinishSetup(setup, state, VoicePhoneAccessState()))
        assertEquals(VoiceAssistantGrant(VoiceAssistantScope.SERVER, "broker"), voiceSetupGrant(setup))
        assertFalse(voiceCanFinishSetup(setup.copy(scopeDirectory = "/other"), state, VoicePhoneAccessState()))
        assertFalse(voiceCanFinishSetup(setup.copy(availableProjects = emptyList()), state, VoicePhoneAccessState()))
        assertNull(voiceSetupGrant(setup.copy(scopeServerId = "unsaved")))
    }

    @Test fun capturedGrantCannotFollowSetupChangesOrBorrowAnotherLaunch() {
        val setup = VoiceSetupState(launch = launch)
        val captured = requireNotNull(voiceSetupGrant(setup))
        val widened = setup.copy(scope = VoiceAssistantScope.APPLICATION)
        assertEquals(VoiceAssistantScope.APPLICATION, voiceSetupGrant(widened)?.scope)
        assertFalse(captured.allowsSession("other", "ses_original"))
        assertFalse(captured.allowsSession("original", "ses_other"))
        assertTrue(captured.allowsSession("original", "ses_original"))
        assertNull(voiceSetupGrant(setup.copy(launch = null)))
        assertNull(voiceSetupGrant(setup.copy(launch = launch.copy(sessionId = "malformed"))))
    }

    @Test fun broaderScopesCannotFinishWithAnEngineThatHasNoAppToolRoute() {
        val model = VoiceModel("gpt-realtime", "fixture", listOf("webrtc"), true)
        val realtime = state.copy(selected = model.model, models = listOf(model))
        assertFalse(voiceCanFinishSetup(application().copy(preferredModel = model.model),
            realtime, VoicePhoneAccessState(), ready))
        assertTrue(voiceCanFinishSetup(application().copy(launch = launch,
            scope = VoiceAssistantScope.SESSION, preferredModel = model.model),
            realtime, VoicePhoneAccessState(), ready))
    }
}
