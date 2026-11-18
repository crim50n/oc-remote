package dev.minios.ocremote.domain.model

data class ServerFileChange(val serverId: String, val directory: String, val file: String, val event: String)
