package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable

/** Read-only V1 diagnostics. Tool IDs and model-specific schemas are separate catalogs. */
data class LegacyToolSchema(
    val id: String,
    val description: String,
    val preview: String,
    val truncated: Boolean,
)

@Serializable
data class LegacyLspStatus(
    val id: String,
    val name: String,
    val root: String,
    val status: String,
)

@Serializable
data class LegacyFormatterStatus(
    val name: String,
    val extensions: List<String>,
    val enabled: Boolean,
)
