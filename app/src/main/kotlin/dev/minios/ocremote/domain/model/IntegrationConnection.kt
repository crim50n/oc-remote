package dev.minios.ocremote.domain.model

/** Secret-free identity/status published by the integration connection catalog. */
data class IntegrationConnection(
    val type: String,
    val id: String? = null,
    val label: String? = null,
    val method: String? = null,
    val name: String? = null,
    val status: IntegrationConnectionStatus? = null,
)
