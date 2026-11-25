package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.V2Protocol
import dev.minios.ocremote.domain.model.Part
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatClipboardTextTest {
    @Test fun copyingATurnLeavesOutTheHiddenV2CompactionSummary() {
        val compaction = requireNotNull(V2Protocol.message(Json, Json.parseToJsonElement("""
            {"id":"compact","type":"compaction","summary":"## Objective\nInternal notes","recent":"Internal context"}
        """).jsonObject, "session"))
        val answer = requireNotNull(V2Protocol.message(Json, Json.parseToJsonElement("""
            {"id":"reply","type":"assistant","content":[{"type":"text","text":"1. **Finding**\n\nChecks passed."}]}
        """).jsonObject, "session"))

        assertEquals("1. **Finding**\n\nChecks passed.",
            chatClipboardText(sequenceOf(compaction, answer).flatMap { it.parts }))
    }

    @Test fun clipboardExcludesIgnoredAndBlankTextWithoutRewritingVisibleMarkdown() {
        fun part(text: String, ignored: Boolean? = null) = Part.Text(text, "session", "reply", text, ignored = ignored)
        assertEquals("First `line`\nSecond line", chatClipboardText(sequenceOf(
            part("First `line`"), part("Hidden", ignored = true), part("  "), part("Second line", ignored = false),
        )))
    }
}
