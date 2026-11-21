package dev.minios.ocremote.ui.screens.server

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
    private fun application() = VoiceSetupState(
        preferencesLoaded = true, preferredModel = audio.model, scopeServerId = "broker",
        availableServers = listOf(VoiceScopeServer("broker", "Broker", true)))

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
        assertTrue(voiceCanFinishSetup(setup, state, VoicePhoneAccessState()))
        assertFalse(voiceShowsSetup(setup, state, attempted = false))
        assertFalse(voiceCanFinishSetup(setup.copy(scopeServerId = null), state, VoicePhoneAccessState()))
        assertFalse(voiceCanFinishSetup(setup.copy(availableServers = emptyList()), state, VoicePhoneAccessState()))
    }

    @Test fun embeddedLiveReadinessIgnoresEveryLegacyTextRouteAndItsLoadingState() {
        val selections = listOf(
            VoiceReasoningSelection(),
            VoiceReasoningSelection(source = VoiceReasoningSource.SERVER_MODEL,
                serverProvider = "old-provider", serverModel = "old-text-model"),
            VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_RESPONSES, phoneModel = "old-text-model"),
            VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_SUBSCRIPTION,
                subscriptionAccount = "signed-out-account",
                subscriptionModels = mapOf("signed-out-account" to "old-text-model")),
        )
        for (selection in selections) {
            val setup = application().copy(reasoning = selection, reasoningLoaded = false,
                reasoningModels = VoiceReasoningModels(),
                subscription = PhoneSubscriptionState(busy = true, loadingModels = true))
            assertTrue(voiceScopeReady(setup))
            assertTrue(voiceCanFinishSetup(setup, state, VoicePhoneAccessState()))
            assertEquals(selection, setup.reasoning)
        }
    }

    @Test fun phoneLiveNeedsOnlyItsVoiceKeyWithoutAServerOrTextAccount() {
        val setup = application().copy(scopeServerId = null, availableServers = emptyList(),
            reasoning = VoiceReasoningSelection(source = VoiceReasoningSource.SERVER_MODEL))
        val phone = state.copy(credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY)
        assertTrue(voiceCanFinishSetup(setup, phone, ready))
        assertFalse(voiceCanFinishSetup(setup, phone, VoicePhoneAccessState()))
        assertFalse(voiceCanFinishSetup(setup, phone.copy(credentialReady = false), ready))
        assertNull(setup.launch)
        assertNull(setup.scopeServerId)
    }

    @Test fun serverAssistantRequiresAKnownServerWithoutAReasoningProjectOrSession() {
        val setup = application().copy(scope = VoiceAssistantScope.SERVER,
            reasoning = VoiceReasoningSelection(source = VoiceReasoningSource.SERVER_MODEL,
                serverProvider = "old-provider", serverModel = "old-text-model"))
        assertNull(setup.launch)
        assertNull(setup.scopeDirectory)
        assertTrue(setup.availableProjects.isEmpty())
        assertTrue(voiceCanFinishSetup(setup, state, VoicePhoneAccessState()))
        assertEquals(VoiceAssistantGrant(VoiceAssistantScope.SERVER, "broker"), voiceSetupGrant(setup))
        assertTrue(voiceCanFinishSetup(setup.copy(scopeDirectory = "/retired-project"), state, VoicePhoneAccessState()))
        assertFalse(voiceCanFinishSetup(setup.copy(scopeServerId = "unsaved"), state, VoicePhoneAccessState()))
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
            realtime, VoicePhoneAccessState()))
        assertTrue(voiceCanFinishSetup(application().copy(launch = launch,
            scope = VoiceAssistantScope.SESSION, preferredModel = model.model),
            realtime, VoicePhoneAccessState()))
    }
}
