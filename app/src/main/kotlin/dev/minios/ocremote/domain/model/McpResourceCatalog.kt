package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class McpResourceCatalog(val resources: List<Resource>, val templates: List<Template>) {
    @Serializable data class Resource(val server: String, val name: String, val uri: String,
        val description: String? = null, val mimeType: String? = null)
    @Serializable data class Template(val server: String, val name: String, val uriTemplate: String,
        val description: String? = null, val mimeType: String? = null)
}
