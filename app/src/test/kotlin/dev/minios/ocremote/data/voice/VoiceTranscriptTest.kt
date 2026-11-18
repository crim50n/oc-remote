package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceTranscriptTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val user = VoiceTranscriptRole.USER
    private val assistant = VoiceTranscriptRole.ASSISTANT
    private fun live(type: String, id: String, text: String, start: Long = 10, end: Long = 20) =
        voiceEvent(json, VoiceEngine.LIVE, buildJsonObject { put("type", "session.${type}_transcript.delta")
            put("event_id", id); put("delta", text); put("start_ms", start); put("end_ms", end) }.toString()).transcript.single()

    @Test fun liveStreamingRetainsRolesWhitespaceAndEventIdentity() {
        val history = VoiceTranscript()
        val first = live("input", "u1", "Привет ")
        history.accept(first)
        history.accept(live("input", "u2", "мир!", 20, 30))
        history.accept(first) // Same event, not the legitimate repetition of a word.
        history.accept(live("output", "a1", "Здравствуйте!", 40, 60))
        val messages = history.accept(live("input", "u3", "Спасибо", 70, 90))
        assertEquals(listOf(user, assistant, user), messages.map { it.role })
        assertEquals(listOf("Привет мир!", "Здравствуйте!", "Спасибо"), messages.map { it.text })
        assertEquals(3, messages.map { it.id }.distinct().size)
    }
    @Test fun lateRealtimeRecognitionReplacesPartialInItsOriginalPositionWithoutDuplicatingFinal() {
        val history = VoiceTranscript()
        fun feed(raw: String): List<VoiceTranscriptMessage> {
            var result = emptyList<VoiceTranscriptMessage>()
            voiceEvent(json, VoiceEngine.REALTIME, raw).transcript.forEach { result = history.accept(it) }
            return result
        }
        feed("""{"type":"input_audio_buffer.speech_started","item_id":"u"}""")
        feed("""{"type":"response.output_audio_transcript.delta","item_id":"a","delta":"Answer"}""")
        feed("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"u","delta":"Quest"}""")
        val final = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"Question?"}"""
        feed(final)
        val messages = feed(final)
        assertEquals(listOf("Question?", "Answer"), messages.map { it.text })
        assertEquals(listOf(user, assistant), messages.map { it.role })
        assertEquals(messages, feed("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"u","delta":"late"}"""))
    }
    @Test fun grokSnapshotsReplaceInsteadOfAppendingTheWholePhraseTwice() {
        val history = VoiceTranscript()
        fun partial(text: String) = history.accept(voiceEvent(json, VoiceEngine.GROK,
            """{"type":"conversation.item.input_audio_transcription.updated","item_id":"u","transcript":"$text"}""").transcript.single())
        partial("Please")
        assertEquals("Please inspect", partial("Please inspect").single().text)
    }
    @Test fun geminiSeparatesInputOutputAndNeverExposesThoughtText() {
        val events = voiceEvent(json, VoiceEngine.GEMINI, """{"serverContent":{"inputTranscription":{"text":"Question"},"outputTranscription":{"text":"Answer"},"modelTurn":{"parts":[{"text":"PRIVATE_THOUGHT","thought":true},{"text":"fallback"}]},"turnComplete":true}}""").transcript
        val history = VoiceTranscript()
        var messages = emptyList<VoiceTranscriptMessage>()
        events.forEach { messages = history.accept(it) }
        assertEquals(listOf("Question", "Answer"), messages.map { it.text })
        assertEquals(listOf(user, assistant), messages.map { it.role })
        assertEquals(3, history.accept(VoiceTranscriptUpdate(user, "Next question")).size)
        val noOutput = voiceEvent(json, VoiceEngine.GEMINI,
            """{"serverContent":{"modelTurn":{"parts":[{"text":"PRIVATE_THOUGHT","thought":true}]}}}""")
        assertTrue(noOutput.transcript.isEmpty())
    }
    @Test fun boundedHistoryDropsOldItemsAndNeverSplitsSurrogatePairs() {
        val history = VoiceTranscript(maxCharacters = 7, maxMessages = 2)
        history.accept(VoiceTranscriptUpdate(user, "old", itemId = "old"))
        history.accept(VoiceTranscriptUpdate(assistant, "later", itemId = "later"))
        val messages = history.accept(VoiceTranscriptUpdate(user, "😀😀😀😀", itemId = "new"))
        assertEquals("😀😀😀", messages.single().text)
        assertFalse(messages.single().text.first().isLowSurrogate())
        assertEquals(messages, history.accept(VoiceTranscriptUpdate(user, "replay", itemId = "old")))
    }
    @Test fun sameRoleAfterVisualGapIsSeparateButRepeatedWordsAreNotDiscarded() {
        val history = VoiceTranscript()
        history.accept(live("input", "one", "да", 0, 500))
        history.accept(live("input", "two", " да", 500, 1000))
        assertEquals(listOf("да да", "да"), history.accept(live("input", "three", "да", 4000, 5000)).map { it.text })
    }
    @Test fun backendAndUnknownEventsCannotInventSpeakerText() {
        for (raw in listOf("""{"type":"session.thinking.appended","content":"PRIVATE"}""",
            """{"type":"session.input_transcript.done","transcript":"PRIVATE"}""",
            """{"type":"response.event","event":{"type":"response.output_text.delta","delta":"PRIVATE"}}"""))
            assertTrue(voiceEvent(json, VoiceEngine.LIVE, raw).transcript.isEmpty())
        assertFalse(VoiceTranscriptMessage(1, user, "PRIVATE").toString().contains("PRIVATE"))
        assertFalse(VoiceTranscriptUpdate(user, "PRIVATE", itemId = "SECRET").toString().contains("SECRET"))
    }
    @Test fun overlappingFullDuplexDeltasDoNotCreateOneBubblePerToken() {
        val history = VoiceTranscript()
        history.accept(live("output", "a1", "I can ", 0, 500))
        history.accept(live("input", "u1", "Подожди, ", 400, 700))
        history.accept(live("output", "a2", "help.", 500, 900))
        val result = history.accept(live("input", "u2", "есть уточнение.", 700, 1100))
        assertEquals(listOf(assistant, user), result.map { it.role })
        assertEquals(listOf("I can help.", "Подожди, есть уточнение."), result.map { it.text })
    }

}
