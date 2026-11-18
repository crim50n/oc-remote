package dev.minios.ocremote.data.repository

interface TransferForeground {
    /** Called synchronously by the user action, before any operation can run. */
    fun start(id: String)
    suspend fun awaitReady(id: String)
    fun finished(id: String)
}
