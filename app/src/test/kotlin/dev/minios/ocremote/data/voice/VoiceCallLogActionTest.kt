package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.repository.DiagnosticLogEntry
import org.junit.Assert.*
import org.junit.Test

class VoiceCallLogActionTest {
    @Test fun localShareReportDropsNonVoiceEntriesAndRedactsKeysAndUrls() {
        val entries = listOf(
            DiagnosticLogEntry(1, "DEBUG", "Chat", "private user request"),
            DiagnosticLogEntry(2, "DEBUG", "VoiceRoute", "CODING_ACK:ACCEPTED",
                details = mapOf("credential" to "sk-secretpassword123",
                    "link" to "https://example.com/?access_token=supersecret")),
            DiagnosticLogEntry(3, "ERROR", "Voice", "Connection failed Bearer VERY_PRIVATE_TOKEN"),
            DiagnosticLogEntry(4, "INFO", "Voice", "ordinary voice text to omit")
        )
        val report = voiceCallLogText(entries)
        assertTrue(report.contains("CODING_ACK:ACCEPTED"))
        assertTrue(report.contains("Connection failed"))
        for (secret in listOf("private user request", "sk-secretpassword123",
            "supersecret", "VERY_PRIVATE_TOKEN", "ordinary voice text to omit")) {
            assertFalse("Leaked: " + secret, report.contains(secret))
        }
        assertTrue(report.contains("Transcripts, coding prompts"))
    }

    @Test fun emptyOrOversizedCallLogRemainsBounded() {
        assertTrue(voiceCallLogText(emptyList()).contains("No voice diagnostics recorded"))
        val entries = (1..500).map {
            DiagnosticLogEntry(it.toLong(), "DEBUG", "VoiceRoute", "accepted",
                mapOf("other" to "a".repeat(2000)))
        }
        val report = voiceCallLogText(entries)
        assertTrue(report.contains("Entries: 80"))
        assertTrue(report.length <= 52 * 1024)
    }
}
