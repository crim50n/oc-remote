package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ServerProtocol

data class ServerSettingsCapabilities(val protocol: ServerProtocol? = null) {
    val v1: Boolean get() = protocol == ServerProtocol.V1
    val v2: Boolean get() = protocol == ServerProtocol.V2
}
