package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceModelAccessTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val message = "Project `proj_synthetic_fixture` does not have access to model `text-synthetic`"

    private fun envelope(
        text: String = message,
        code: String? = "invalid_request_error",
        type: String = "invalid_request_error",
    ) = buildJsonObject {
        put("type", "error")
        putJsonObject("error") {
            put("type", type)
            put("code", code?.let(::JsonPrimitive) ?: JsonNull)
            put("message", text)
            put("param", JsonNull)
        }
    }

    @Test fun exactBoundedProjectDenialRetainsOnlySafeCategoryAndNotIdentifiers() {
        for (text in listOf(message, "$message.", message.replace("`proj_synthetic_fixture`", "proj_synthetic_fixture"))) {
            val root = envelope(text)
            val failure = voiceProviderFailure(root)
            val rejection = requireNotNull(voiceClientRejection(VoiceEngine.LIVE, root, true))
                .atStage(VoiceStage.RTC_RECEIVE)
            assertEquals(VoiceFault.AUTH, failure.diagnostic.fault)
            assertEquals(VoiceProviderReason.MODEL_ACCESS_DENIED, failure.diagnostic.providerDetail?.reason)
            assertEquals(VoiceProviderReasonSource.MESSAGE, failure.diagnostic.providerDetail?.reasonSource)
            assertEquals(VoiceStage.RTC_RECEIVE, rejection.diagnostic.stage)
            assertEquals(VoiceErrorParameter.ABSENT, rejection.correlation.parameter)
            assertNull(rejection.requestId)
            val safe = failure.stackTraceToString() + failure.diagnostic.fields() + rejection.toString()
            assertTrue(safe.contains("MODEL_ACCESS_DENIED"))
            for (secret in listOf("proj_synthetic_fixture", "text-synthetic", text))
                assertFalse(safe.contains(secret))
            assertNull(failure.cause)
        }
    }

    @Test fun similarWordingWrongClassesAndOversizedMessagesDoNotActivatePolicy() {
        val roots = listOf(
            envelope("prefix $message"),
            envelope("$message extra text"),
            envelope("Project `proj_synthetic_fixture` might not have access to model `text-synthetic`"),
            envelope("You do not have access to the model text-synthetic"),
            envelope(code = null),
            envelope(code = "unsupported_model"),
            envelope(type = "server_error"),
            envelope(" ".repeat(1025) + message),
            envelope(message.replace("text-synthetic", "x".repeat(257))),
        )
        for (root in roots) assertNotEquals(VoiceProviderReason.MODEL_ACCESS_DENIED,
            voiceProviderFailure(root).diagnostic.providerDetail?.reason)
    }

    @Test fun liveHandshakeDenialIsActionableAndKeepsOriginalReceiveStage() {
        try {
            voiceBoundary(VoiceStage.RTC_RECEIVE) {
                voiceEvent(json, VoiceEngine.LIVE, envelope().toString())
            }
            fail()
        } catch (error: VoiceFailure) {
            assertEquals(VoiceFailure.Reason.MODEL_ACCESS_DENIED, error.reason)
            assertEquals(VoiceFault.AUTH, error.diagnostic.fault)
            assertEquals(VoiceStage.RTC_RECEIVE, error.diagnostic.stage)
            assertFalse(error.stackTraceToString().contains("proj_synthetic_fixture"))
        }
    }

    @Test fun malformedCorrelationStillFailsClosedBeforeAccessPolicyAndOtherEnginesKeepTheirPolicy() {
        val root = envelope()
        val malformed = JsonObject(root + ("client_event_id" to JsonPrimitive(42)))
        try {
            voiceClientRejection(VoiceEngine.LIVE, malformed, true)
            fail()
        } catch (error: VoiceFailure) {
            assertEquals(VoiceFailure.Reason.PROTOCOL, error.reason)
        }
        try {
            voiceClientRejection(VoiceEngine.REALTIME, root, true)
            fail()
        } catch (error: VoiceFailure) {
            assertEquals(VoiceFailure.Reason.CONNECTION, error.reason)
        }
    }
}
