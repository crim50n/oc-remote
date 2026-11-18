package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.SessionDetails
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.domain.model.ToolState
import java.time.Instant
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SessionDetailsPresentationTest {
    // Production Json accepts lenient server values; the editor must still enforce strict JSON.
    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    @Test fun commonTextNeedsNoJsonQuotingAndRoundTripsNewlinesAndUnicode() {
        val text = "Keep \"quotes\"\nРусский \\ path"
        val draft = InstructionDraft(key = "my.notes", text = text)
        val result = validateInstruction(draft, json)
        assertNull(result.issue)
        assertEquals(text, (result.value as JsonPrimitive).content)
        val entry = SessionDetails.Instruction(draft.key, result.value!!)
        assertEquals(text, instructionText(entry))
        assertEquals(text, instructionDraft(entry).text)
        assertFalse(instructionDraft(entry).advanced)
    }

    @Test fun advancedAcceptsAllJsonValuesIncludingNullWithoutConvertingObjectsToText() {
        for (input in listOf("null", "false", "42", "[]", "{}", "\"value\"", "{\"steps\":[1,2]}")) {
            val result = validateInstruction(InstructionDraft(key = "entry", advanced = true, jsonText = input), json)
            assertNull(input, result.issue)
            assertEquals(json.parseToJsonElement(input), result.value)
        }
        assertTrue(instructionDraft(SessionDetails.Instruction("entry", buildJsonObject { put("x", 1) })).advanced)
    }

    @Test fun editorRejectsLenientJsonDuplicateKeysAndExcessiveNesting() {
        val invalid = listOf("{unquoted:value}", "{\"a\":1,\"a\":2}", "NaN", "1 2", "[1,]",
            "[".repeat(66) + "0" + "]".repeat(66))
        invalid.forEach { input ->
            assertEquals(input.take(80), InstructionIssue.JSON,
                validateInstruction(InstructionDraft(key = "entry", advanced = true, jsonText = input), json).issue)
        }
    }

    @Test fun validatesExactKeyGrammarAndSerializedUtf8ValueBudget() {
        for (key in listOf("", "Upper", "a/b", "api/key", "_bad", " key", "key ")) {
            assertEquals(InstructionIssue.KEY, validateInstruction(InstructionDraft(key = key), json).issue)
        }
        assertNull(validateInstruction(InstructionDraft(key = "a-1._"), json).issue)
        assertEquals(InstructionIssue.KEY, validateInstruction(InstructionDraft(key = "new", originalKey = "old"), json).issue)
        // Serialization adds quotes and escaping, rather than counting only user-entered characters.
        assertEquals(InstructionIssue.TOO_LARGE,
            validateInstruction(InstructionDraft(key = "a", text = "\n".repeat(131_072)), json).issue)
        assertEquals(InstructionIssue.TOO_LARGE,
            validateInstruction(InstructionDraft(key = "a", text = "€".repeat(100_000)), json).issue)
    }

    @Test fun contextPreviewUsesAllRealTextPartsAndReadableToolResultsNotObjectDumpsOrIds() {
        val message = MessageWithParts(Message.User("secret-message-id", "s", time = TimeInfo(1)), listOf(
            Part.Reasoning("r", "s", "m", "Thinking"),
            Part.Text("t", "s", "m", "Explain\n  the failure and recover"),
            Part.Text("t2", "s", "m", "Second paragraph"),
            Part.Tool("tool", "s", "m", "call", "bash", ToolState.Completed(output = "actual result")),
            Part.File("file", "s", "m", "image/png", "diagram.png", "data:image/png;base64,SECRET"),
            Part.Unknown("unknown", "s", "m"),
        ))
        assertEquals("Explain the failure and recover", contextPreview(message))
        val content = contextContent(message)
        assertTrue(content.any { it.text == "Second paragraph" })
        assertTrue(content.any { it.text == "actual result" && it.title == "bash" })
        assertTrue(content.any { it.text == "diagram.png" })
        assertFalse(content.toString().contains("SECRET"))
        assertFalse(content.toString().contains("secret-message-id"))
        assertFalse(content.any { it.text.contains("Completed(") })
    }

    @Test fun referencesAreTypedAndUnknownSourcesNeverBecomeRawJson() {
        val git = SessionDetails.Reference("docs", "/resolved/docs", source = buildJsonObject {
            put("type", "git"); put("repository", "https://example/repo"); put("branch", "main"); put("future", "secret")
        })
        assertEquals(ReferencePresentation("git", "https://example/repo", "main"), referencePresentation(git))
        assertEquals(ReferencePresentation(null, null, null), referencePresentation(git.copy(source = buildJsonObject { put("future", "secret") })))
    }

    @Test fun serverLabelDropsUserInfoQueryAndFragment() {
        assertEquals("https://server.example:443/base", detailsServerLabel("https://user:password@server.example:443/base?token=secret#secret"))
    }

    @Test fun dateRangeUsesExplicitZoneAndExclusiveEndAcrossDst() {
        val range = statisticsRange("2026-03-08", "2026-03-09", "America/New_York")
        assertEquals(Instant.parse("2026-03-08T05:00:00Z").toEpochMilli(), range.first)
        assertEquals(Instant.parse("2026-03-09T04:00:00Z").toEpochMilli(), range.second)
        assertEquals(null to null, statisticsRange("", "", "UTC"))
        assertTrue(runCatching { statisticsRange("2026-11-03", "2026-11-03", "UTC") }.isFailure)
        assertTrue(runCatching { statisticsRange("", "", "not/a-zone") }.isFailure)
    }

    @Test fun longTextPagesKeepEveryCharacterAndNeverSplitEmojiSurrogates() {
        val text = "abc😀def😀ghi"
        val starts = detailsTextPageStarts(text, 4)
        val pages = starts.mapIndexed { index, start -> text.substring(start, starts.getOrElse(index + 1) { text.length }) }
        assertEquals(text, pages.joinToString(""))
        assertTrue(pages.all { !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
    }
}
