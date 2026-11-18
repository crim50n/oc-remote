package dev.minios.ocremote.data.api

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.minios.ocremote.domain.model.WebSearchProvider
import dev.minios.ocremote.domain.model.WebSearchResponse
import dev.minios.ocremote.domain.model.WebSearchResult
import dev.minios.ocremote.domain.model.WebSearchTime
import java.io.Reader

/** Streaming whitelist: ignored settings, credentials and metadata never enter the retained DTOs. */
internal fun readWebSearchProviders(input: Reader): List<WebSearchProvider> = webSearchEnvelope(input) { reader ->
    reader.items(256) {
        var id: String? = null
        var name: String? = null
        reader.fields { key -> when (key) {
            "id" -> id = reader.text(1024).also { require(it.isNotBlank()) }
            "name" -> name = reader.text(4096)
            else -> reader.skipValue()
        } }
        WebSearchProvider(requireNotNull(id), requireNotNull(name))
    }.also { providers -> require(providers.map { it.id }.distinct().size == providers.size) }
}

internal fun readWebSearchResponse(input: Reader): WebSearchResponse = webSearchEnvelope(input) { reader ->
    var providerId: String? = null
    var results: List<WebSearchResult>? = null
    reader.fields { key -> when (key) {
        "providerID" -> providerId = reader.text(1024).also { require(it.isNotBlank()) }
        "results" -> results = reader.items(1024) { reader.result() }
        else -> reader.skipValue()
    } }
    WebSearchResponse(requireNotNull(providerId), requireNotNull(results))
}

private fun JsonReader.result(): WebSearchResult {
    var url: String? = null
    var title: String? = null
    var content: String? = null
    var time: WebSearchTime? = null
    fields { key -> when (key) {
        "url" -> url = text(8192)
        "title" -> title = optionalText(8192)
        "content" -> content = optionalText(2 * 1024 * 1024)
        "time" -> {
            var published: Double? = null
            fields { field ->
                if (field != "published") skipValue()
                else if (peek() == JsonToken.NULL) nextNull()
                else {
                    require(peek() == JsonToken.NUMBER)
                    published = nextDouble().also { require(it.isFinite()) }
                }
            }
            time = WebSearchTime(published)
        }
        else -> skipValue()
    } }
    return WebSearchResult(requireNotNull(url), title, content, requireNotNull(time))
}

private fun <T> webSearchEnvelope(input: Reader, decode: (JsonReader) -> T): T {
    val reader = JsonReader(WebSearchStructureGuard(input)).apply { strictness = Strictness.STRICT }
    var data: T? = null
    reader.fields { key -> if (key == "data") data = decode(reader) else reader.skipValue() }
    require(reader.peek() == JsonToken.END_DOCUMENT)
    return requireNotNull(data)
}

private inline fun JsonReader.fields(read: (String) -> Unit) {
    beginObject()
    val seen = HashSet<String>()
    while (hasNext()) {
        val key = nextName()
        require(key.length <= 1024 && seen.size < 1024 && seen.add(key))
        read(key)
    }
    endObject()
}

private inline fun <T> JsonReader.items(max: Int, read: () -> T): List<T> {
    beginArray()
    val items = ArrayList<T>()
    while (hasNext()) {
        require(items.size < max)
        items += read()
    }
    endArray()
    return items
}

private fun JsonReader.text(max: Int): String {
    require(peek() == JsonToken.STRING)
    return nextString().also { require(it.length <= max) }
}

private fun JsonReader.optionalText(max: Int): String? = if (peek() == JsonToken.NULL) {
    nextNull(); null
} else text(max)

/** Bounds skipped nesting and raw literals too, before Gson allocates a large value. */
private class WebSearchStructureGuard(private val input: Reader) : Reader() {
    private var depth = 0
    private var inString = false
    private var escaped = false
    private var literalChars = 0

    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        val count = input.read(buffer, offset, length)
        for (index in offset until offset + count.coerceAtLeast(0)) {
            val char = buffer[index]
            if (inString) {
                if (!escaped && char == '"') { inString = false; continue }
                if (++literalChars > 4 * 1024 * 1024) throw V2ResponseLimitException()
                escaped = !escaped && char == '\\'
            } else {
                if (char in "\"{}[],: \t\r\n") literalChars = 0
                else if (++literalChars > 128) throw V2ResponseLimitException()
                when (char) {
                    '"' -> { inString = true; escaped = false }
                    '{', '[' -> if (++depth > 48) throw V2ResponseLimitException()
                    '}', ']' -> depth--
                }
            }
        }
        return count
    }

    override fun close() = input.close()
}
