package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class ServerPlugin(val id: String? = null, val source: Source, val features: Features, val state: State) {
    @Serializable data class Source(val type: String, val target: String? = null, val version: String? = null,
        val path: String? = null, val outdated: Boolean = false, val updating: Boolean = false)
    @Serializable data class Features(val server: Boolean = false, val tui: Boolean = false,
        val rpc: Boolean = false, val gui: Boolean = false)
    @Serializable data class State(val status: String, val error: String? = null, val ref: String? = null)
}
