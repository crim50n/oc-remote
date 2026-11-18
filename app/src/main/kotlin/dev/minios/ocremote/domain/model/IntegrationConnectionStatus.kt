package dev.minios.ocremote.domain.model

/** A URL means sign in externally without replacing the saved credential. */
data class IntegrationConnectionStatus(val status: String, val message: String, val url: String? = null)
