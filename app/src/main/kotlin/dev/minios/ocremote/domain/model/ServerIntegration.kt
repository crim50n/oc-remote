package dev.minios.ocremote.domain.model

/** Public connection metadata only; never credential values, manifest or command arguments. */
data class ServerIntegration(
    val id: String,
    val name: String,
    val methods: List<McpOAuthMethod>,
    val source: String? = null,
    val connectionTypes: Set<String> = emptySet(),
    val connections: List<IntegrationConnection> = emptyList(),
)
