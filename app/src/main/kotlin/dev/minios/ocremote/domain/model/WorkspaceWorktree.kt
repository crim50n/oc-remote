package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class WorkspaceWorktree(
    val directory: String,
    val name: String? = null,
    val branch: String? = null,
    val strategy: String? = null,
)

internal fun sameWorktreeDirectory(first: String, second: String): Boolean {
    fun key(value: String): String {
        val normalized = value.replace('\\', '/').trimEnd('/')
        return if (normalized.startsWith("//") || normalized.getOrNull(1) == ':') normalized.lowercase() else normalized
    }
    return key(first) == key(second)
}
