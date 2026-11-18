package dev.minios.ocremote.data.repository

import kotlinx.coroutines.flow.StateFlow

interface ClientMcpBridge {
    val state: StateFlow<Map<String, ClientMcpState>>
    fun enable(serverId: String, directory: String?)
    fun disable(serverId: String)
}
