package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.ServerConnection

/** Immutable operation scope. Credentials never enter the public progress/notification state. */
class FileTransferScope internal constructor(
    internal val serverId: String,
    internal val connection: ServerConnection,
    internal val configurationRevision: Long,
    internal val directory: String,
    internal val workspaceId: String?,
)
