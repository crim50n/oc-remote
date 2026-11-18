package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SavedPermission(
    val id: String,
    @SerialName("projectID") val projectId: String,
    val action: String,
    val resource: String,
    val time: Time,
) {
    @Serializable data class Time(val created: Long, val updated: Long)
}
