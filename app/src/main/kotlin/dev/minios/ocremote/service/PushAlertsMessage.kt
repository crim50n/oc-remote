package dev.minios.ocremote.service

import dev.minios.ocremote.data.repository.AssistantReply
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal sealed interface PushAlertsMessage {
    val time: Long

    data class Clear(override val time: Long, val ids: Set<String>) : PushAlertsMessage

    data class Show(
        override val time: Long,
        val id: String,
        val sessionId: String?,
        val directory: String?,
        val title: String?,
        val body: String,
        val content: Content,
    ) : PushAlertsMessage {
        fun assistantReply(): AssistantReply? {
            val turn = content as? Content.Turn ?: return null
            val session = sessionId ?: return null
            if (turn.outcome != "succeeded" || (turn.detail == null && turn.messageId == null)) return null
            return AssistantReply(session, time, turn.messageId)
        }
    }

    sealed interface Content {
        data class Turn(val outcome: String, val detail: String?, val messageId: String? = null) : Content
        data class Permission(val resources: List<String>) : Content
        data class Form(val question: String?) : Content
        data object Other : Content
    }

    companion object {
        fun parse(root: JsonObject): PushAlertsMessage? {
            val version = root.number("v")?.intOrNull?.takeIf { it > 0 } ?: return null
            val type = root.string("type") ?: return null
            // IDs and times are always supplied by the sender. Without both, replay protection is impossible.
            val time = root.number("time")?.longOrNull?.takeIf { it > 0 } ?: return null
            if (version == 1 && type == "clear") {
                val ids = root.strings("ids").filter(::validPushId).toSet()
                return ids.takeIf { it.isNotEmpty() }?.let { Clear(time, it) }
            }
            val id = root.string("id")?.takeIf(::validPushId) ?: return null
            val body = root.string("body")?.let(::pushDisplayText) ?: return null
            val sessionId = root.string("sessionID")?.takeIf(::validPushSessionId)
            val data = root["data"] as? JsonObject
            val content = if (version != 1) Content.Other else when (type) {
                "turn" -> when (val outcome = data?.string("outcome")) {
                    "succeeded" -> Content.Turn(
                        outcome,
                        data?.string("text")?.let(::pushDisplayText),
                        data?.string("messageID")?.takeIf(::validPushSessionId),
                    )
                    "failed" -> Content.Turn(outcome, (data?.get("error") as? JsonObject)?.string("message")?.let(::pushDisplayText))
                    "interrupted" -> return null
                    else -> Content.Other
                }
                "permission" -> Content.Permission(data?.strings("resources").orEmpty().mapNotNull(::pushDisplayText).toList())
                "form" -> {
                    val field = (data?.get("fields") as? JsonArray)?.firstOrNull() as? JsonObject
                    Content.Form(field?.string("description")?.let(::pushDisplayText)
                        ?: field?.string("title")?.let(::pushDisplayText))
                }
                else -> Content.Other
            }
            return Show(
                time = time,
                id = id,
                sessionId = sessionId,
                directory = root.string("directory")?.takeIf {
                    it.isNotBlank() && it.length <= 2048 && it.none(Char::isISOControl)
                },
                title = root.string("title")?.let(::pushDisplayText),
                body = body,
                content = content,
            )
        }
    }
}

private val PUSH_SESSION_ID = Regex("[A-Za-z0-9_-]{1,256}")

internal fun validPushSessionId(value: String): Boolean = PUSH_SESSION_ID.matches(value)

private fun validPushId(value: String): Boolean =
    value.isNotBlank() && value.length <= 2600 && value.none(Char::isISOControl)

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.stringValue()

private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }

private fun JsonObject.strings(key: String) = (this[key] as? JsonArray)
    .orEmpty().asSequence().take(128).mapNotNull { (it as? JsonPrimitive)?.stringValue() }

private fun JsonPrimitive.stringValue() = content.takeIf { isString }

/** Leave real right-to-left script intact, but strip control characters and directional overrides. */
internal fun pushDisplayText(value: String): String? =
    value.take(1500).dropLastWhile(Char::isHighSurrogate).filter {
        (it == '\n' || it == '\t' || !it.isISOControl()) && it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069'
    }.trim().takeIf(String::isNotEmpty)
