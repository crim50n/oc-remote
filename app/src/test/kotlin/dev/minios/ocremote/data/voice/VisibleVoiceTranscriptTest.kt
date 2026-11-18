package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test

class VisibleVoiceTranscriptTest {
    @Test fun helperRepliesAreHiddenNotRenamedOrTextDeduplicated() {
        val messages = listOf(
            VoiceTranscriptMessage(1,VoiceTranscriptRole.USER,"Hello",VoiceTranscriptOrigin.TEXT),
            VoiceTranscriptMessage(2,VoiceTranscriptRole.ASSISTANT,"Hi",VoiceTranscriptOrigin.TEXT),
            VoiceTranscriptMessage(3,VoiceTranscriptRole.ASSISTANT,"Hi"),
            VoiceTranscriptMessage(4,VoiceTranscriptRole.USER,"Hello"),
            VoiceTranscriptMessage(5,VoiceTranscriptRole.ASSISTANT,"Hi"))
        assertEquals(listOf(1L,3L,4L,5L), visibleVoiceTranscript(messages).map { it.id })
        assertEquals(5,messages.size)
        // Repeated real turns are not accidental helper duplicates.
        assertEquals(2,visibleVoiceTranscript(messages).count { it.role == VoiceTranscriptRole.ASSISTANT })
    }
}
