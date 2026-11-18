package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray

@Serializable
data class McpOAuthMethod(val id: String, val label: String, val form: JsonArray? = null, val type: String = "oauth")
data class McpOAuthMethods(val integrationId: String?, val methods: List<McpOAuthMethod>)
data class McpOAuthChallenge(val url: String, val mode: String, val instructions: String = "",
    val attemptId: String? = null, val state: String? = null)
@Serializable
data class McpOAuthStatus(val status: String, val message: String? = null)
