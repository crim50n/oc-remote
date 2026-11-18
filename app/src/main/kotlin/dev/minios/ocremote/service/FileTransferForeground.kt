package dev.minios.ocremote.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.repository.TransferForeground
import kotlinx.coroutines.CompletableDeferred
import javax.inject.Inject
import javax.inject.Singleton

/** Start acknowledgement gate: no stream/network work before startForeground succeeds. */
@Singleton
class FileTransferForeground @Inject constructor(@ApplicationContext private val context: Context) : TransferForeground {
    private val pending = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val owners = mutableMapOf<String, String>()
    @Synchronized override fun start(id: String) {
        pending[id] = CompletableDeferred()
        try {
            ContextCompat.startForegroundService(context, Intent(context, FileTransferService::class.java)
                .putExtra(FileTransferService.EXTRA_TRANSFER_ID, id))
        } catch (e: Exception) { pending.remove(id); throw e }
    }
    override suspend fun awaitReady(id: String) {
        val ready = synchronized(this) { pending[id] } ?: error("Transfer admission retired")
        ready.await()
    }
    @Synchronized internal fun ready(id: String, owner: String) {
        if (pending.containsKey(id)) { owners[id] = owner; pending[id]?.complete(Unit) }
    }
    @Synchronized internal fun ownedBy(owner: String): Set<String> = owners.filterValues { it == owner }.keys.toSet()
    @Synchronized internal fun rejected(id: String, error: Exception) { pending[id]?.completeExceptionally(error) }
    @Synchronized override fun finished(id: String) { pending.remove(id); owners.remove(id) }
}
