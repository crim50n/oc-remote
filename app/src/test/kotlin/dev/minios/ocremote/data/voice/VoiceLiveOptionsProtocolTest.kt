package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceLiveOptionsProtocolTest {
    @Test fun chosenVoiceAndWakePolicySurviveEmbeddedResponsesConfiguration() {
        val options = VoiceOptions("willow", standbyEnabled = true, standbyIdleTimeoutSeconds = 15)
        val session = VoiceLiveResponsesConfig(
            instructions = { "Use the application tools." },
            tools = JsonArray(emptyList()),
            execute = { _, _, _ -> "ok" },
        ).session(voiceSession(VoiceEngine.LIVE, "Speak naturally.", options))
        assertEquals(JsonPrimitive("willow"), session["audio"]?.jsonObject
            ?.get("output")?.jsonObject?.get("voice"))
        assertEquals(JsonPrimitive("speech"), session["wake_policy"]?.jsonObject?.get("type"))
        assertEquals(JsonPrimitive(15), session["idle_timeout_s"])
        assertEquals(JsonPrimitive("responses"), session["delegation"]?.jsonObject?.get("type"))
        assertNull(session["model"]) // The API binds the explicit selected model at creation.
        assertNull(session["type"])
    }

    @Test fun disablingStandbyKeepsSelectedVoiceAndRestoresImmediateInferenceConfiguration() {
        val options = VoiceOptions("quartz", standbyEnabled = false)
        val session = voiceSession(VoiceEngine.LIVE, "", options)
        assertEquals(JsonPrimitive("quartz"), session["audio"]?.jsonObject
            ?.get("output")?.jsonObject?.get("voice"))
        assertNull(session["wake_policy"])
        assertNull(session["idle_timeout_s"])
        val realtime = voiceSession(VoiceEngine.REALTIME, "", options)
        assertNull(realtime["wake_policy"])
        assertEquals(JsonPrimitive("marin"), realtime["audio"]?.jsonObject
            ?.get("output")?.jsonObject?.get("voice"))
    }

    @Test fun textFirstOmitsSpeechWakeAndIdleTimeoutWithoutChangingSavedOptionsOrManualStart() {
        val savedOptions = VoiceOptions("willow", standbyEnabled = true, standbyIdleTimeoutSeconds = 15)
        val textFirst = voiceSession(VoiceEngine.LIVE, "", savedOptions.forCallStart(sendDraft = true))
        assertEquals(JsonPrimitive("willow"), textFirst["audio"]?.jsonObject?.get("output")?.jsonObject?.get("voice"))
        assertNull(textFirst["wake_policy"])
        assertNull(textFirst["idle_timeout_s"])
        assertNull(textFirst["input"]) // A draft must never be part of startup/signaling data.

        val manualStart = voiceSession(VoiceEngine.LIVE, "", savedOptions.forCallStart(sendDraft = false))
        assertEquals(JsonPrimitive("speech"), manualStart["wake_policy"]?.jsonObject?.get("type"))
        assertEquals(JsonPrimitive(15), manualStart["idle_timeout_s"])
        assertTrue(savedOptions.standbyEnabled)
    }
}
