package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.V2InboxItem
import dev.minios.ocremote.data.api.promptQuotes
import dev.minios.ocremote.data.api.quotedDisplayText
import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.data.repository.PromptDeliveryInfo
import dev.minios.ocremote.data.repository.PromptDeliveryState
import dev.minios.ocremote.data.repository.V2InboxInfo
import dev.minios.ocremote.data.repository.V2InboxState
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class PendingInboxDelivery(val wireValue: String) {
    QUEUE("queue"),
    STEER("steer");

    val alternative: PendingInboxDelivery get() = if (this == QUEUE) STEER else QUEUE
}

internal fun V2InboxInfo.queuedUserDelivery(sessionId: String): PendingInboxDelivery? =
    if (this.sessionId == sessionId && state == V2InboxState.QUEUED && itemType == "user") {
        if (delivery == "steer") PendingInboxDelivery.STEER else PendingInboxDelivery.QUEUE
    } else null

internal fun PromptDeliveryInfo.isPromotedIn(sessionId: String): Boolean =
    this.sessionId == sessionId && state == PromptDeliveryState.PROMOTED

/** Preview only: incomplete payloads must never become restorable prompt records on disk. */
internal fun V2InboxInfo.toInboxPreview(inboxId: String): PendingPromptRecord {
    val payload = payload as? JsonObject
    val time = TimeInfo(timestamp)
    if (payload != null) {
        V2InboxItem(inboxId, sessionId, itemType.orEmpty(), payload, delivery.orEmpty(), time)
            .toPendingPromptRecord()?.let { return it }
    }
    val text = (payload?.get("text") as? JsonPrimitive)?.takeIf { it.isString }?.content
    return PendingPromptRecord(
        messageId = inboxId,
        sessionId = sessionId,
        parts = text?.takeIf { it.isNotBlank() }?.let { listOf(PromptPart(type = "text", text = it)) }.orEmpty(),
        createdAt = timestamp,
        metadata = payload?.get("metadata") as? JsonObject,
    )
}

internal fun V2InboxItem.toPendingPromptRecord(): PendingPromptRecord? {
    if (type != "user") return null

    // PromptPart cannot preserve skill semantics; never restore only part of such a prompt.
    val skills = payload["skills"]
    if (skills != null && skills != JsonNull && skills != JsonArray(emptyList())) return null

    fun JsonElement.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    val parts = mutableListOf<PromptPart>()
    val metadata = payload["metadata"] as? JsonObject
    val text = payload["text"]
    if (text != null && text != JsonNull) {
        val value = metadata.quotedDisplayText() ?: text.stringOrNull() ?: return null
        if (value.isNotBlank()) parts += PromptPart(type = "text", text = value)
    }
    val files = payload["files"]
    if (files != null && files != JsonNull) {
        if (files !is JsonArray) return null
        for (element in files) {
            val file = element as? JsonObject ?: return null
            val uri = file["uri"]?.stringOrNull()?.takeIf { it.isNotBlank() } ?: return null
            val name = file["name"]
            val filename = if (name == null || name == JsonNull) null else name.stringOrNull() ?: return null
            val mime = file["mime"]
            val mimeType = if (mime == null || mime == JsonNull) {
                "application/octet-stream"
            } else {
                mime.stringOrNull()?.takeIf { it.isNotBlank() } ?: return null
            }
            parts += PromptPart(type = "file", url = uri, filename = filename, mime = mimeType, source = file["source"]?.takeUnless { it == JsonNull })
        }
    }
    val agents = payload["agents"]
    if (agents != null && agents != JsonNull) {
        if (agents !is JsonArray) return null
        for (element in agents) {
            val agent = element as? JsonObject ?: return null
            val name = agent["name"]?.stringOrNull()?.takeIf { it.isNotBlank() } ?: return null
            parts += PromptPart(type = "agent", text = name)
        }
    }
    if (parts.isEmpty() && metadata.promptQuotes().isEmpty()) return null

    return PendingPromptRecord(
        messageId = id,
        sessionId = sessionId,
        parts = parts,
        createdAt = time.created,
        metadata = metadata,
    )
}
