package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.DraftQuote
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatQuoteDraftTest {
    @Test
    fun `selected fragments preserve contiguous Unicode and whitespace with either handle order`() {
        val fragment = " 🖖🏽 e\u0301\n\nПоследнее"
        val text = "begin$fragment end"
        assertEquals(fragment, selectedQuoteFragment(text, 5, 5 + fragment.length))
        assertEquals(fragment, selectedQuoteFragment(text, 5 + fragment.length, 5))
        assertNull(selectedQuoteFragment(text, 5, 5))
        assertNull(selectedQuoteFragment(text, 5, text.length + 1))
    }

    @Test
    fun `quote-only drafts are nonempty and the full quote survives serialization`() {
        val draft = Draft(quotes = listOf(
            DraftQuote("one", "Exact 🖖🏽\n\n fragment ", "Optional\ncomment"),
            DraftQuote("two", "Second"),
        ))
        assertFalse(draft.isEmpty)
        assertEquals(draft, Json.decodeFromString<Draft>(Json.encodeToString(Draft.serializer(), draft)))
        assertTrue(draft.copy(quotes = emptyList()).isEmpty)
    }

    @Test
    fun `existing serialized text and attachments remain unchanged without a quote`() {
        val draft = Json.decodeFromString<Draft>("""{"text":"Existing reply","imageUris":["content://fixture"]}""")
        val quoted = draft.copy(quotes = listOf(DraftQuote("one", "checked")))
        assertTrue(draft.quotes.isEmpty())
        assertEquals(draft.text, quoted.text)
        assertEquals(draft.imageUris, quoted.imageUris)
        assertEquals(draft, quoted.copy(quotes = emptyList()))
    }

    @Test
    fun `only accepted unchanged draft content is consumed and repeated acceptance is harmless`() {
        val first = DraftQuote("1", "same")
        val second = DraftQuote("2", "same")
        val sent = Draft(text = "reply", imageUris = listOf("content://fixture"), quotes = listOf(first))
        val appended = sent.copy(quotes = sent.quotes + second)
        val accepted = consumeAcceptedQuoteDraft(appended, sent)
        assertEquals(Draft(quotes = listOf(second)), accepted)
        assertEquals(accepted, consumeAcceptedQuoteDraft(accepted, sent))

        val newerInput = appended.copy(text = "new reply")
        assertEquals(newerInput.copy(quotes = listOf(second)), consumeAcceptedQuoteDraft(newerInput, sent))
        val editedQuote = sent.copy(quotes = listOf(first.copy(comment = "not submitted")))
        assertEquals(editedQuote, consumeAcceptedQuoteDraft(editedQuote, sent))
    }

    @Test
    fun `quoted fence cannot be closed by selected code`() {
        assertEquals("````kt\nα ``` 🖖🏽\n````", fencedQuoteFragment("α ``` 🖖🏽", "kt"))
        assertEquals("```\nx\n```", fencedQuoteFragment("x", "non-language\nquoted"))
    }
}
