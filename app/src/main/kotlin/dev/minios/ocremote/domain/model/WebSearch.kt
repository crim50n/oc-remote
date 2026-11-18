package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class WebSearchProvider(val id: String, val name: String)

@Serializable
data class WebSearchInput(
    val query: String,
    @SerialName("providerID") val providerId: String? = null,
)

@Serializable
data class WebSearchResponse(
    @SerialName("providerID") val providerId: String,
    val results: List<WebSearchResult>,
)

@Serializable
data class WebSearchResult(
    val url: String,
    val title: String? = null,
    val content: String? = null,
    val time: WebSearchTime,
)

@Serializable
data class WebSearchTime(
    /** Milliseconds since Unix epoch; the upstream contract permits fractional finite values. */
    val published: Double? = null,
)
