package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.mediaReferenceHash
import dev.minios.ocremote.data.api.PromptQuote
import dev.minios.ocremote.data.api.promptQuotes
import dev.minios.ocremote.data.repository.DraftImageDetails
import dev.minios.ocremote.data.repository.DraftQuote
import dev.minios.ocremote.data.repository.imageExtensionForMime
import dev.minios.ocremote.data.repository.readBytesLimited
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class RevertedDraftPayload(
    val text: String,
    val attachmentUris: List<String> = emptyList(),
    val imageDetails: List<DraftImageDetails?> = emptyList(),
    val quotes: List<DraftQuote> = emptyList(),
)

internal val ChatMessage.isRevertibleUserPrompt: Boolean
    get() = (message as? Message.User)?.role == "user" && pendingInboxDelivery == null

internal fun revertedPromptText(message: ChatMessage): String = message.parts
    .filterIsInstance<Part.Text>()
    .filter { it.sessionId == message.message.sessionId && it.messageId == message.message.id }
    .filter { it.synthetic != true && it.ignored != true }
    .joinToString("\n") { it.text }

internal fun ChatMessage.repliedQuotes(): List<PromptQuote> = parts.filterIsInstance<Part.Text>()
    .filter { it.sessionId == message.sessionId && it.messageId == message.id && it.synthetic != true && it.ignored != true }
    .flatMap { it.metadata.promptQuotes() }

/** History can hold inline bytes, a client-generated file cache URI, or a V2 media reference. */
internal suspend fun snapshotRevertedDraft(
    message: ChatMessage,
    appCacheDirectory: File,
): RevertedDraftPayload = withContext(Dispatchers.IO) {
    check(message.isRevertibleUserPrompt)
    val attachments = message.parts.filterIsInstance<Part.File>().mapNotNull { part ->
        ensureActive()
        if (part.sessionId != message.message.sessionId || part.messageId != message.message.id ||
            !part.mime.startsWith("image/", ignoreCase = true)
        ) return@mapNotNull null

        val original = part.url?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val source = part.source as? JsonObject
        // A server workspace file/mention is not an uploaded image, even when history contains its bytes.
        val sourceUri = (source?.get("uri") as? JsonPrimitive)?.contentOrNull
        val sourceType = (source?.get("type") as? JsonPrimitive)?.contentOrNull
        if (sourceType in setOf("file", "symbol", "resource") || source?.get("path") != null || source?.get("text") != null ||
            sourceUri?.startsWith("file:", ignoreCase = true) == true
        ) return@mapNotNull null

        val uri = when {
            mediaReferenceHash(original) != null -> original
            original.startsWith("data:image/", ignoreCase = true) ->
                original.takeIf { it.substringAfter(',', "").isNotBlank() } ?: return@mapNotNull null
            original.startsWith("file:", ignoreCase = true) -> {
                // Only read the app's message image cache, never a path supplied by the server.
                val cached = resolveCachedMessageImage(original, appCacheDirectory) ?: return@mapNotNull null
                val bytes = cached.inputStream().use { readBytesLimited(it, MAX_REVERT_IMAGE_BYTES) }
                    ?: throw IOException("Cached message image exceeds the attachment limit")
                "data:${part.mime};base64,${Base64.getEncoder().encodeToString(bytes)}"
            }
            else -> return@mapNotNull null
        }
        uri to DraftImageDetails(part.mime, part.filename ?: "image.${imageExtensionForMime(part.mime)}", part.source)
    }
    val quotes = message.repliedQuotes().map { DraftQuote(java.util.UUID.randomUUID().toString(), it.text, it.comment) }
    RevertedDraftPayload(revertedPromptText(message), attachments.map { it.first }, attachments.map { it.second }, quotes)
}

// The V2 prompt endpoint accepts up to 20 MB per attachment.
private const val MAX_REVERT_IMAGE_BYTES = 20 * 1024 * 1024
