package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceBackendAnswerProjectionTest {
    private fun typed(history: VoiceTranscript, id: String, text: String = "request $id", replyInText: Boolean = false) =
        history.accept(VoiceTranscriptUpdate(VoiceTranscriptRole.USER, text, VoiceTranscriptChange.FINAL,
            itemId = id, origin = VoiceTranscriptOrigin.TEXT, replyInText = replyInText))

    private fun voice(history: VoiceTranscript, role: VoiceTranscriptRole, text: String, start: Long, end: Long) =
        history.accept(VoiceTranscriptUpdate(role, text, startMs = start, endMs = end))

    private fun answer(
        id: String, text: String = "exact answer $id", typed: Boolean = true,
        start: Long? = null, end: Long? = null,
    ) = VoiceBackendAnswer(id, "Frozen model", "request $id", text,
        typedItemId = id.takeIf { typed }, inputStartMs = start, inputEndMs = end)

    @Test fun typedFinalKeepsItsExactInputOwnerAndCopyableTextWithoutAddingAnAssistantTranscript() {
        val history = VoiceTranscript()
        val user = typed(history, "one").single()
        val exact = "  Final answer\n🙂\t  "
        history.acceptBackend(answer("one", exact))
        val result = history.backendAnswers().single()
        assertEquals(user.id, result.requestMessageId)
        assertEquals(exact, result.text)
        assertEquals("Frozen model", result.modelLabel)
        assertEquals("request one", result.requestText)
        val messages = voice(history, VoiceTranscriptRole.ASSISTANT, "Spoken answer", 100, 200)
        assertEquals(listOf("request one", "Spoken answer"), visibleVoiceTranscript(messages).map { it.text })
        typed(history, "two")
        voice(history, VoiceTranscriptRole.ASSISTANT, "Another reply", 300, 400)
        assertEquals(result, history.backendAnswers().single())
        assertFalse(result.toString().contains("Final answer"))
        assertFalse(answer("secret-id", "secret-text").toString().contains("secret"))
    }

    @Test fun spokenRequestUsesItsCapturedIntervalEvenWhenAYoungerRequestAlreadyExists() {
        val history = VoiceTranscript()
        val original = voice(history, VoiceTranscriptRole.USER, "request spoken", 100, 200).single()
        typed(history, "later")
        history.acceptBackend(answer("spoken", typed = false, start = 100, end = 250))
        assertEquals(original.id, history.backendAnswers().single().requestMessageId)
        assertEquals("request spoken", history.backendAnswers().single().requestText)
    }

    @Test fun reverseCompletionRetainsOriginalRequestGroupsRatherThanTheLatestBubble() {
        val history = VoiceTranscript()
        val first = typed(history, "one").last()
        val second = typed(history, "two").last()
        history.acceptBackend(answer("two"))
        history.acceptBackend(answer("one"))
        voice(history, VoiceTranscriptRole.ASSISTANT, "Combined or reordered speech", 100, 200)
        val answers = history.backendAnswers()
        assertEquals(listOf("two", "one"), answers.map { it.requestId })
        assertEquals(listOf(second.id, first.id), answers.map { it.requestMessageId })
        assertEquals(listOf("exact answer two", "exact answer one"), answers.map { it.text })
    }

    @Test fun interruptedAndAutonomousSpeechCannotChangeTheExactRequestOwner() {
        val history = VoiceTranscript()
        voice(history, VoiceTranscriptRole.ASSISTANT, "Autonomous greeting begins", 100, 200)
        val first = typed(history, "one").last()
        history.acceptBackend(answer("one"))
        voice(history, VoiceTranscriptRole.ASSISTANT, "Greeting continues", 201, 300)
        val second = typed(history, "two").last()
        history.acceptBackend(answer("two"))
        voice(history, VoiceTranscriptRole.ASSISTANT, "Still an earlier reply", 301, 400)
        assertEquals(listOf(first.id, second.id), history.backendAnswers().map { it.requestMessageId })
        assertEquals(listOf("request one", "request two"), history.backendAnswers().map { it.requestText })
    }

    @Test fun missingOrCrossingInputMetadataRetainsTheRequestWithoutInventingAnAnchor() {
        val crossing = VoiceTranscript()
        voice(crossing, VoiceTranscriptRole.USER, "request crosses the delegation", 100, 300)
        crossing.acceptBackend(answer("crossing", typed = false, start = 100, end = 250))
        voice(crossing, VoiceTranscriptRole.ASSISTANT, "reply", 400, 500)
        assertNull(crossing.backendAnswers().single().requestMessageId)
        assertEquals("request crossing", crossing.backendAnswers().single().requestText)

        val missing = VoiceTranscript()
        typed(missing, "other")
        missing.acceptBackend(answer("missing"))
        assertNull(missing.backendAnswers().single().requestMessageId)
        assertEquals("exact answer missing", missing.backendAnswers().single().text)
    }

    @Test fun boundedStorageEvictsWholeRecordsWithoutShorteningExactTextOrReacceptingAReplay() {
        val bounded = VoiceTranscript(maxBackendAnswers = 2, maxBackendCharacters = 1000)
        for (id in listOf("one", "two", "three")) {
            typed(bounded, id)
            bounded.acceptBackend(answer(id, "🙂 exact $id \n"))
        }
        assertEquals(listOf("two", "three"), bounded.backendAnswers().map { it.requestId })
        bounded.acceptBackend(answer("one", "replayed"))
        assertEquals(listOf("two", "three"), bounded.backendAnswers().map { it.requestId })
        assertEquals("🙂 exact three \n", bounded.backendAnswers().last().text)

        val characters = VoiceTranscript(maxBackendCharacters = 70)
        typed(characters, "one")
        characters.acceptBackend(answer("one", "x".repeat(30)))
        typed(characters, "two")
        characters.acceptBackend(answer("two", "y".repeat(30)))
        assertEquals(listOf("two"), characters.backendAnswers().map { it.requestId })
        assertEquals("y".repeat(30), characters.backendAnswers().single().text)
        characters.acceptBackend(answer("oversized", "z".repeat(100)))
        assertEquals("y".repeat(30), characters.backendAnswers().single().text)
    }

    @Test fun answerRetiresWithItsOriginalInputInsteadOfBecomingAnOrphanedTailCard() {
        val history = VoiceTranscript(maxMessages = 2)
        typed(history, "one")
        history.acceptBackend(answer("one"))
        voice(history, VoiceTranscriptRole.ASSISTANT, "spoken", 100, 200)
        typed(history, "two")
        assertTrue(history.backendAnswers().isEmpty())
        history.acceptBackend(answer("one", "replayed"))
        assertTrue(history.backendAnswers().isEmpty())
    }

    @Test fun replyArrivingBeforeTheLocalBubbleUsesItsExactTypedIdOnceAndRetiresWithItsInput() {
        val history = VoiceTranscript(maxMessages = 2)
        typed(history, "different", replyInText = true)
        val result = answer("early", "A real completed answer")
        history.acceptBackend(result)
        assertFalse(history.backendAnswers().single().replyInText)
        val original = typed(history, "early", replyInText = true).last()
        history.acceptBackend(result)
        val reply = history.backendAnswers().single()
        assertTrue(reply.replyInText)
        assertEquals(original.id, reply.requestMessageId)
        assertEquals(result.text, reply.text)
        typed(history, "awake")
        val next = typed(history, "newest")
        assertTrue(history.backendAnswers().isEmpty())
        assertTrue(next.all { it.role == VoiceTranscriptRole.USER })
    }
}
