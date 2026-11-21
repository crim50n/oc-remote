package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class VoiceModelChoicesTest {
    private fun model(id: String, ready: Boolean = true) = VoiceModel(id, "openai", listOf("webrtc"), ready)
    @Test fun normalPickerShowsCurrentRoutesWithoutPretendingOtherCandidatesHaveBeenTested() {
        val candidates = listOf(model("gpt-realtime"), model("gpt-live-1"), model("gpt-realtime-2.1"), model("gpt-realtime-mini"))
        assertEquals(listOf("gpt-live-1"), primaryVoiceModels(candidates, null, emptyMap()).map { it.model })
        assertEquals(4, candidates.size)
        assertEquals(2, primaryVoiceModels(candidates, "gpt-realtime-mini", emptyMap()).size)
        assertEquals(2, primaryVoiceModels(candidates, null, mapOf("gpt-realtime" to VoiceModelCallStatus.CONNECTED)).size)
    }
    @Test fun brokerWithoutOurPreferredModelsStillShowsItsOwnChoices() {
        val custom = listOf(model("gpt-realtime-1.5"), model("gpt-realtime-mini"))
        assertEquals(custom, primaryVoiceModels(custom, null, emptyMap()))
        assertTrue(primaryVoiceModels(emptyList(), null, emptyMap()).isEmpty())
    }
    @Test fun transportOrProtocolProblemsCannotDisableAModelAsIfProviderDeniedAccess() {
        for (error in listOf(IOException(), VoiceFailure(VoiceFailure.Reason.CONNECTION),
            VoiceFailure(VoiceFailure.Reason.PROTOCOL), VoiceFailure(VoiceFailure.Reason.MICROPHONE))) {
            assertEquals(VoiceModelCallStatus.FAILED, voiceModelCallFailure(error))
            assertFalse(voiceModelCallFailure(error).blocked())
        }
        assertEquals(VoiceModelCallStatus.ACCESS_DENIED, voiceModelCallFailure(VoiceFailure(VoiceFailure.Reason.MODEL_ACCESS_DENIED)))
        assertTrue(VoiceModelCallStatus.ACCESS_DENIED.blocked())
        assertTrue(VoiceModelCallStatus.UNAVAILABLE.blocked())
        assertFalse(VoiceModelCallStatus.CONNECTED.blocked())
    }
    @Test fun deniedModelCannotStartFromSavedSelectionButNetworkFailureStillAllowsExplicitRetry() {
        val initial = VoiceUiState(visible = true, loaded = true, credentialReady = true, selected = "gpt-live-1", models = listOf(model("gpt-live-1")))
        assertTrue(initial.canStart)
        assertFalse(initial.copy(modelCallStatus = mapOf("gpt-live-1" to VoiceModelCallStatus.ACCESS_DENIED)).canStart)
        assertTrue(initial.copy(modelCallStatus = mapOf("gpt-live-1" to VoiceModelCallStatus.FAILED)).canStart)
    }
    @Test fun allUnavailableCatalogStillExplainsTheActualDisabledModel() {
        val model = dev.minios.ocremote.data.voice.VoiceModel("gpt-realtime", "openai", listOf("webrtc"), false)
        assertEquals(listOf(model), primaryVoiceModels(listOf(model), null, emptyMap()))
        assertFalse(primaryVoiceModels(listOf(model), null, emptyMap()).single().available)
    }

}
