package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.*
import org.junit.Assert.*
import org.junit.Test

class VoiceScopeSetupTest {
    private val launch = VoiceSessionLaunch("original", "ses_original", "/repo", null, 1, 1,
        sessionCreatedAt = 1, sessionProjectId = "project")
    private val audio = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
    private val state = VoiceUiState(loaded = true, selected = audio.model, models = listOf(audio),
        credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY, credentialReady = true)
    private val ready = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
    private fun application() = VoiceSetupState(preferencesLoaded = true, preferredModel = audio.model)

    @Test fun bothGlobalAndSessionEntryStartTheApplicationAssistantWithOnlyAnApiKey() {
        for (setup in listOf(application(), application().copy(launch = launch))) {
            assertTrue(voiceCanFinishSetup(setup, state, ready))
            assertFalse(voiceShowsSetup(setup, state, attempted = false))
            assertEquals(VoiceAssistantScope.APPLICATION, voiceSetupGrant().scope)
            assertTrue(voiceSetupGrant().allowsSession("another-server", "ses_another"))
        }
        assertNull(application().launch)
        assertSame(launch, application().copy(launch = launch).launch)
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
            assertTrue(voiceCanFinishSetup(setup, state, ready))
            assertEquals(selection, setup.reasoning)
        }
    }

    @Test fun serverAccessCannotReplaceTheApiCredential() {
        assertFalse(voiceCanFinishSetup(application(), state, VoicePhoneAccessState()))
        assertFalse(voiceCanFinishSetup(application(), state.copy(credentialReady = false), ready))
        assertFalse(voiceCanFinishSetup(application(),
            state.copy(credentialSource = VoiceCredentialSource.SERVER_BROKER), ready))
        assertFalse(voiceCanFinishSetup(application(), state, ready.copy(saved = VoiceSavedKeyStatus.CORRUPT)))
    }

    @Test fun staleOriginalSessionDoesNotNarrowApplicationAccessOrBlockSetup() {
        val setup = application().copy(launch = launch, targetProblem = VoiceCodingProblem.DELETED)
        assertTrue(voiceCanFinishSetup(setup, state, ready))
        val grant = voiceSetupGrant()
        assertTrue(grant.allowsSession("original", "ses_other"))
        assertTrue(grant.allowsSession("other", "ses_other"))
        assertNull(grant.serverId)
        assertNull(grant.sessionId)
    }

    @Test fun enginesWithoutApplicationToolsCannotFinishSetupEvenFromASession() {
        val model = VoiceModel("gpt-realtime", "openai", listOf("webrtc"), true)
        val realtime = state.copy(selected = model.model, models = listOf(model))
        for (setup in listOf(application(), application().copy(launch = launch))) {
            assertFalse(voiceCanFinishSetup(setup.copy(preferredModel = model.model), realtime, ready))
        }
    }
}
