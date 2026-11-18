package dev.minios.ocremote.files

import android.content.Context
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.GlobalFileTransferManager
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.TransferForeground
import kotlinx.coroutines.CoroutineScope

/** Explicit fixture gate, not evidence of Android foreground-service admission. */
internal fun fixtureFileTransfers(context: Context, api: OpenCodeApi,
    connections: ServerConnectionStateRepository, scope: CoroutineScope) = GlobalFileTransferManager(
    context, api, connections, object : TransferForeground {
        override fun start(id: String) = Unit
        override suspend fun awaitReady(id: String) = Unit
        override fun finished(id: String) = Unit
    }, scope,
)
