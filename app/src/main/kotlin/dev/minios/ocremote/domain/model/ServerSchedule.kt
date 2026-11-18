package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class ServerSchedule(
    val id: String,
    @SerialName("sessionID") val sessionId: String? = null,
    val name: String? = null,
    @SerialName("when") val timing: JsonObject,
    val tz: String,
    val status: String,
    val action: JsonObject,
    val nextDueAt: Long? = null,
    val remainingRuns: Long? = null,
    val runCount: Long,
    val lastOutcome: String? = null,
    val lastOutput: String? = null,
)
