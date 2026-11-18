package dev.minios.ocremote.data.voice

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

    @Test fun requestIdsAreDifferentAndFingerprintsBounded() {
        assertNotEquals(VoiceRouteTrace.newRequestId(), VoiceRouteTrace.newRequestId())
        assertTrue(VoiceRouteTrace.fingerprint("id").matches(Regex("[0-9a-f]{16}")))
    }
}
