package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.SessionDetails
import dev.minios.ocremote.domain.model.ToolState
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.serialization.json.*

data class SessionDetailsTarget(
    val sessionId: String,
    val directory: String,
    val workspaceId: String?,
    val configurationRevision: Long,
    val locationRevision: Long,
)

data class InstructionDraft(
    val key: String = "",
    val text: String = "",
    val advanced: Boolean = false,
    val jsonText: String = "\"\"",
    val originalKey: String? = null,
)

enum class InstructionIssue { KEY, JSON, TOO_LARGE }
internal data class InstructionValidation(val value: JsonElement? = null, val issue: InstructionIssue? = null)

internal fun validateInstruction(draft: InstructionDraft, json: Json): InstructionValidation {
    if (!draft.key.matches(Regex("^[a-z0-9][a-z0-9._-]*$")) ||
        draft.originalKey?.let { it != draft.key } == true) return InstructionValidation(issue = InstructionIssue.KEY)
    return validateInstructionValue(draft, json)
}

internal fun validateInstructionValue(draft: InstructionDraft, json: Json): InstructionValidation {
    val input = if (draft.advanced) draft.jsonText else draft.text
    if (input.toByteArray(Charsets.UTF_8).size > 256 * 1024) return InstructionValidation(issue = InstructionIssue.TOO_LARGE)
    val value = if (draft.advanced) {
        // The injected Json is lenient for server compatibility. The shared bounded reader validates
        // editor JSON strictly without constructing another Json instance or accepting duplicate keys.
        try { readV2Response(json, StringReader(input), "/details-instruction-value", V2ResponseLimits(
            maxNodes = 100_000, maxRetainedChars = 256 * 1024, maxDepth = 64,
            maxLiteralChars = 256 * 1024, rejectDuplicateKeys = true,
        )) }
        catch (_: IOException) { return InstructionValidation(issue = InstructionIssue.JSON) }
    } else JsonPrimitive(input)
    if (value.toString().toByteArray(Charsets.UTF_8).size > 256 * 1024) {
        return InstructionValidation(issue = InstructionIssue.TOO_LARGE)
    }
    return InstructionValidation(value)
}

internal fun instructionDraft(entry: SessionDetails.Instruction): InstructionDraft {
    val primitive = entry.value as? JsonPrimitive
    return InstructionDraft(key = entry.key, originalKey = entry.key,
        text = primitive?.takeIf { it.isString }?.content.orEmpty(),
        advanced = primitive?.isString != true, jsonText = entry.value.toString())
}

/** Strings are displayed as text; structured entries retain their JSON shape. */
internal fun instructionText(entry: SessionDetails.Instruction): String =
    (entry.value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: entry.value.toString()

enum class ContextContentKind { TEXT, REASONING, TOOL, FILE, TASK, PATCH, NOTE }
internal data class ContextContent(val kind: ContextContentKind, val text: String, val title: String? = null)

/** No data-class dumps, raw source objects, inline base64, or identifiers as preview content. */
internal fun contextContent(message: MessageWithParts): List<ContextContent> = message.parts.mapNotNull { part ->
    when (part) {
        is Part.Text -> ContextContent(ContextContentKind.TEXT, part.text)
        is Part.Reasoning -> ContextContent(ContextContentKind.REASONING, part.text)
        is Part.Tool -> {
            val text = when (val state = part.state) {
                is ToolState.Completed -> state.output.ifBlank { state.title.orEmpty() }
                is ToolState.Error -> state.error
                is ToolState.Running -> state.title.orEmpty()
                is ToolState.Pending -> ""
            }
            ContextContent(ContextContentKind.TOOL, text, part.tool)
        }
        is Part.File -> ContextContent(ContextContentKind.FILE,
            part.filename?.takeIf { it.isNotBlank() } ?: part.mime)
        is Part.Subtask -> ContextContent(ContextContentKind.TASK, part.prompt, part.description)
        is Part.Patch -> ContextContent(ContextContentKind.PATCH, part.files.joinToString("\n"))
        is Part.Permission -> ContextContent(ContextContentKind.NOTE, part.message)
        is Part.Question -> ContextContent(ContextContentKind.NOTE, part.question)
        is Part.Abort -> ContextContent(ContextContentKind.NOTE, part.reason)
        is Part.Agent -> ContextContent(ContextContentKind.NOTE, part.name)
        else -> null // Structural/unknown parts have no displayable text in this projection.
    }
}.filter { it.text.isNotBlank() || it.title?.isNotBlank() == true }

internal fun contextPreview(message: MessageWithParts): String = contextContent(message)
    .sortedBy { if (it.kind == ContextContentKind.REASONING) 1 else 0 }
    .firstOrNull()?.let { it.text.ifBlank { it.title.orEmpty() } }
    .orEmpty().replace(Regex("\\s+"), " ").trim().take(240)

internal data class ReferencePresentation(val type: String?, val location: String?, val branch: String?)
internal fun referencePresentation(reference: SessionDetails.Reference): ReferencePresentation {
    fun string(key: String) = (reference.source[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return when (val type = string("type")) {
        "local" -> ReferencePresentation(type, string("path"), null)
        "git" -> ReferencePresentation(type, string("repository"), string("branch"))
        else -> ReferencePresentation(null, null, null)
    }
}

/** Display only the endpoint authority/path; never user info, query or fragment. */
internal fun detailsServerLabel(baseUrl: String): String = runCatching {
    val uri = URI(baseUrl)
    URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toString()
}.getOrDefault("")

internal fun detailsDate(time: Long, zone: ZoneId = ZoneId.systemDefault()): String = runCatching {
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withZone(zone).format(Instant.ofEpochMilli(time))
}.getOrDefault(time.toString())

internal fun detailsTextPageStarts(text: String, size: Int = 12_000): List<Int> {
    require(size >= 2)
    val starts = mutableListOf(0)
    while (starts.last() + size < text.length) {
        var next = starts.last() + size
        if (text[next - 1].isHighSurrogate() && text[next].isLowSurrogate()) next--
        starts += next
    }
    return starts
}

data class DetailsStatisticsDraft(
    val from: String = "",
    val to: String = "",
    val timezone: String = "UTC",
    val project: String = "",
)

internal fun statisticsRange(from: String, to: String, timezone: String): Pair<Long?, Long?> {
    val zone = ZoneId.of(timezone.ifBlank { "UTC" })
    fun parse(value: String): Long? = value.trim().takeIf { it.isNotEmpty() }
        ?.let { java.time.LocalDate.parse(it).atStartOfDay(zone).toInstant().toEpochMilli() }
    val start = parse(from)
    val end = parse(to)
    require(start == null || end == null || start < end)
    return start to end
}
