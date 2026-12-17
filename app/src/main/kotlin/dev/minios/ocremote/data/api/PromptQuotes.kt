package dev.minios.ocremote.data.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class PromptQuote(val text: String, val comment: String? = null)

internal fun Map<String, JsonElement>?.promptQuotes(): List<PromptQuote> =
    (this?.get("comments") as? JsonArray).orEmpty().mapNotNull { item ->
        val entry = item as? JsonObject ?: return@mapNotNull null
        if (entry.stringValue("type") != "quote") return@mapNotNull null
        val text = entry.stringValue("text")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        PromptQuote(text, entry.stringValue("comment")?.takeIf { it.isNotBlank() })
    }

internal fun Map<String, JsonElement>?.quotedDisplayText(): String? =
    this?.takeIf { it.promptQuotes().isNotEmpty() }?.stringValue("displayText")

internal fun quotePromptMetadata(
    displayText: String,
    quotes: List<PromptQuote>,
    existing: JsonObject? = null,
): JsonObject? {
    if (quotes.isEmpty()) return existing
    return buildJsonObject {
        existing?.forEach { (key, value) -> put(key, value) }
        put("displayText", displayText)
        val previous = (existing?.get("comments") as? JsonArray).orEmpty()
        put("comments", JsonArray(previous + quotes.map { quote ->
            buildJsonObject {
                put("type", "quote")
                put("text", quote.text)
                quote.comment?.trim()?.takeIf { it.isNotEmpty() }?.let { put("comment", it) }
            }
        }))
    }
}

/**
 * The official app's prose is known; use Markdown blockquote prefixes on every logical
 * line (including empty or already-prefixed lines). Metadata keeps the exact selected text.
 */
internal fun formatQuotedPrompt(displayText: String, quotes: List<PromptQuote>): String {
    if (quotes.isEmpty()) return displayText
    return buildString {
        if (displayText.isNotBlank()) append(displayText).append("\n\n")
        quotes.forEachIndexed { index, quote ->
            if (index != 0) append("\n\n")
            append("The user quoted the following from earlier in the conversation:\n")
            append("> ").append(quoteLineBreak.replace(quote.text) { "${it.value}> " })
            quote.comment?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append("\n\nThe user made the following comment regarding this quote: ").append(it)
            }
        }
    }
}

internal fun v1QuotedPromptParts(parts: List<PromptPart>, metadata: JsonObject?): List<PromptPart> {
    val quotes = metadata.promptQuotes()
    if (quotes.isEmpty()) return parts
    val text = metadata.quotedDisplayText() ?: parts.filter { it.type == "text" }.mapNotNull { it.text }.joinToString("\n")
    return listOf(PromptPart(type = "text", text = formatQuotedPrompt(text, quotes))) + parts.filter { it.type != "text" }
}

private val quoteLineBreak = Regex("\r\n|[\n\r\u000B\u000C\u0085\u2028\u2029]")

private fun Map<String, JsonElement>.stringValue(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
