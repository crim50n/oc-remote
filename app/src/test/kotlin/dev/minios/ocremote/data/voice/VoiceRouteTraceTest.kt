package dev.minios.ocremote.data.voice

import dev.minios.ocremote.logging.AppLogger
import org.junit.Assert.*
import org.junit.Test

class VoiceRouteTraceTest {
    @Test fun idsRemainCorrelatableWithoutExposingRawSessionOrRequest() {
        val first = VoiceRouteTrace.entry(VoiceRouteStage.INPUT_RECEIVED, VoiceRouteOutcome.ACCEPTED,
            request = "sentinel-request-123", call = "sentinel-call-123",
            server = "https://user:secret@private.example", session = "ses_sensitive",
            model = "personal-model", source = VoiceReasoningSource.PHONE_SUBSCRIPTION)
        val second = VoiceRouteTrace.entry(VoiceRouteStage.CODING_ACK, VoiceRouteOutcome.COMPLETED,
            request = "sentinel-request-123", call = "sentinel-call-123",
            server = "https://user:secret@private.example", session = "ses_sensitive")
        assertEquals(first.details["request"], second.details["request"])
        assertEquals(first.details["session"], second.details["session"])
        assertNotEquals(first.details["request"], first.details["session"])
        assertEquals("VoiceRoute", first.category)
        assertEquals("DEBUG", first.level)
        assertEquals("CODING_ACK:COMPLETED", second.message)
        val serialized = first.toString() + second.toString()
        for (private in listOf("sentinel-request", "sentinel-call", "secret", "ses_sensitive", "personal-model", "private.example"))
            assertFalse(private, serialized.contains(private))
    }

    @Test fun modelControlledToolNamesNeverAppearInLogs() {
        val malicious = "delegate\nAuthorization: Bearer secret-token /home/user"
        val entry = VoiceRouteTrace.entry(VoiceRouteStage.TOOL_REJECTED, VoiceRouteOutcome.FAILED,
            request = "request", tool = malicious,
            reason = VoiceDelegationFailure.Reason.INVALID_TOOL)
        assertEquals("other", entry.details["tool"])
        assertEquals("INVALID_TOOL", entry.details["reason"])
        assertFalse(entry.toString().contains("secret-token"))
        for (tool in listOf("delegate", "read_session", "session_status"))
            assertEquals(tool, VoiceRouteTrace.entry(VoiceRouteStage.TOOL_STARTED, VoiceRouteOutcome.STARTED, tool = tool).details["tool"])
    }

    @Test fun responsesCorrelationExposesOnlyEnumsAndHashedIdentifiers() {
        val entry = VoiceRouteTrace.entry(VoiceRouteStage.RESPONSES_BOUND, VoiceRouteOutcome.ACCEPTED,
            request = "private-typed-id", delegation = "private-provider-id", response = "private-response-id",
            correlation = VoiceResponsesCorrelation.EXACT_CLIENT)
        assertEquals("RESPONSES_BOUND:ACCEPTED", entry.message)
        assertEquals("EXACT_CLIENT", entry.details["correlation"])
        assertEquals(setOf("request", "delegation", "response", "correlation"), entry.details.keys)
        for (field in listOf("request", "delegation", "response"))
            assertTrue(requireNotNull(entry.details[field]).matches(Regex("[0-9a-f]{16}")))
        assertFalse(entry.toString().contains("private-"))
        val repeated = VoiceRouteTrace.entry(VoiceRouteStage.TURN_FINISHED, VoiceRouteOutcome.COMPLETED,
            request = "private-typed-id", response = "private-response-id")
        assertEquals(entry.details["request"], repeated.details["request"])
        assertEquals(entry.details["response"], repeated.details["response"])
    }

    @Test fun structuredResponsesTracePassesTheRealLoggerValidator() {
        for (correlation in VoiceResponsesCorrelation.entries) {
            val entry = VoiceRouteTrace.entry(VoiceRouteStage.RESPONSES_BOUND, VoiceRouteOutcome.ACCEPTED,
                request = "typed-private", prompt = "prompt-private", call = "call-private",
                server = "server-private", session = "session-private", model = "model-private",
                tool = "read_session", source = VoiceReasoningSource.PHONE_SUBSCRIPTION,
                reason = VoiceDelegationFailure.Reason.INVALID_TOOL,
                delegation = "delegation-private", response = "response-private", correlation = correlation)
            assertEquals(12, entry.details.size)
            // This invokes the production validator even when DEBUG persistence is disabled.
            AppLogger.voiceRoute(entry)
            VoiceRouteTrace.record(VoiceRouteStage.RESPONSES_BOUND, VoiceRouteOutcome.ACCEPTED,
                request = "typed-private", delegation = "delegation-private", response = "response-private",
                correlation = correlation)
        }
    }

    @Test fun realLoggerRejectsRawProviderIdsArbitraryCorrelationAndUnexpectedContent() {
        val valid = VoiceRouteTrace.entry(VoiceRouteStage.RESPONSES_BOUND, VoiceRouteOutcome.ACCEPTED,
            request = "typed-private", delegation = "delegation-private", response = "response-private",
            correlation = VoiceResponsesCorrelation.EXACT_CLIENT)
        val invalidDetails = listOf(
            valid.details + ("delegation" to "raw_provider_id"),
            valid.details + ("response" to "raw_response_id"),
            valid.details + ("response" to "0123456789ABCDEF"),
            valid.details + ("correlation" to "ARBITRARY_VALUE"),
            valid.details + ("payload" to "private_content"),
            valid.details + ("tool" to "private\ncontent"),
            valid.details + ("source" to "x".repeat(41)),
        )
        for (details in invalidDetails) {
            assertThrows(IllegalArgumentException::class.java) {
                AppLogger.voiceRoute(valid.copy(details = details))
            }
        }
        for (entry in listOf(
            valid.copy(category = "Other"),
            valid.copy(level = "INFO"),
            valid.copy(message = "raw content"),
        )) assertThrows(IllegalArgumentException::class.java) { AppLogger.voiceRoute(entry) }
    }

    @Test fun requestIdsAreDifferentAndFingerprintsBounded() {
        assertNotEquals(VoiceRouteTrace.newRequestId(), VoiceRouteTrace.newRequestId())
        assertTrue(VoiceRouteTrace.fingerprint("id").matches(Regex("[0-9a-f]{16}")))
    }
}
