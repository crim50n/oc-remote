package dev.minios.ocremote.domain.model

/** Generation and owner distinguish a terminal event from any other run of the same job ID. */
internal data class BackgroundJobRun(val id: String, val ownerSessionId: String, val started: Long)
