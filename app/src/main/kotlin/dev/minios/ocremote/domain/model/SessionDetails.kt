package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

object SessionDetails {
    @Serializable data class Instruction(val key: String, val value: JsonElement)
    @Serializable data class Reference(val name: String, val path: String, val description: String? = null, val source: JsonObject)
    @Serializable data class Goal(val id: String, val objective: String, val status: String, val reason: String? = null,
        val rounds: Long, val maxRounds: Long, val stalls: Long? = null, val updatedAt: Long)
}
