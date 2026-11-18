package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceTypedTranscriptTest {
    @Test fun timestampedVoiceSegmentsDoNotMergeAcrossATypedMessageBoundary() {
        val transcript = VoiceTranscript()
        transcript.accept(VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "Earlier voice reply",
            startMs = 10, endMs = 100))
        transcript.accept(VoiceTranscriptUpdate(VoiceTranscriptRole.USER, "Typed follow-up",
            VoiceTranscriptChange.FINAL, itemId = "text_1", origin = VoiceTranscriptOrigin.TEXT))
        val messages = transcript.accept(VoiceTranscriptUpdate(VoiceTranscriptRole.ASSISTANT, "Later voice reply",
            startMs = 110, endMs = 200))
        assertEquals(listOf("Earlier voice reply", "Typed follow-up", "Later voice reply"), messages.map { it.text })
        assertEquals(listOf(VoiceTranscriptOrigin.VOICE, VoiceTranscriptOrigin.TEXT, VoiceTranscriptOrigin.VOICE), messages.map { it.origin })
    }
    @Test fun lateKeyedAsrFinalStillUpdatesItsOwnMessageWithoutDuplicatingTypedText() {
        val transcript = VoiceTranscript()
        transcript.accept(VoiceTranscriptUpdate(VoiceTranscriptRole.USER, "Spoken partial", itemId = "asr_1"))
        transcript.accept(VoiceTranscriptUpdate(VoiceTranscriptRole.USER, "Typed clarification",
            VoiceTranscriptChange.FINAL, itemId = "text_1", origin = VoiceTranscriptOrigin.TEXT))
        val messages = transcript.accept(VoiceTranscriptUpdate(VoiceTranscriptRole.USER, "Spoken final",
            VoiceTranscriptChange.FINAL, itemId = "asr_1"))
        assertEquals(listOf("Spoken final", "Typed clarification"), messages.map { it.text })
        assertEquals(VoiceTranscriptOrigin.TEXT, messages.last().origin)
    }
}
