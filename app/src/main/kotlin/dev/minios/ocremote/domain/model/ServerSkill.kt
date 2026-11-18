package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class ServerSkill(
    val name: String, val content: String, val id: String? = null,
    val description: String? = null, val path: String = "", val location: String = "",
    val autoinvoke: Boolean? = null,
) {
    val sourcePath: String get() = path.ifBlank { location }
}
