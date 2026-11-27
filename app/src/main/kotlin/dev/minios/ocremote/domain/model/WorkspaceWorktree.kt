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
    fun windowsPath(value: String): Boolean = value.startsWith("\\\\") ||
        (value.getOrNull(1) == ':' && value.firstOrNull()?.let { it in 'A'..'Z' || it in 'a'..'z' } == true)
    val windows = windowsPath(first) || windowsPath(second)
    fun key(value: String): String = if (windows) value.replace('\\', '/').trimEnd('/').lowercase()
        else value.trimEnd('/')
    return key(first) == key(second)
}
