package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ServerArtifact(
    val id: String,
    val provider: String,
    @SerialName("sessionID") val sessionId: String? = null,
    val title: String,
    val entry: String,
    val url: String,
    val time: Time,
) {
    @Serializable data class Time(val created: Long, val updated: Long)
    @Serializable data class Content(val info: ServerArtifact, val files: Map<String, String>)
    @Serializable data class Provider(val id: String, val name: String, val capabilities: List<String>, val default: Boolean)
}
