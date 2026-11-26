package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import java.io.IOException

internal sealed interface SavedServerRegistry {
    data object Unavailable : SavedServerRegistry
    data class Available(val profiles: List<ServerConfig>) : SavedServerRegistry
}

/** A single observation for Home's list and the graph's Retry UI; null means the first read is pending. */
internal fun Flow<SavedServerRegistry>.shareHomeRegistry(scope: CoroutineScope): StateFlow<SavedServerRegistry?> =
    stateIn(scope, SharingStarted.Eagerly, null)

/** A failed observation waits for a new read request, without mistaking failure for an empty registry. */
internal fun observeSavedServerRegistry(
    source: Flow<List<ServerConfig>>,
    retries: StateFlow<Long>,
): Flow<SavedServerRegistry> = flow {
    var generation = retries.value
    emitAll(source.map<List<ServerConfig>, SavedServerRegistry> { SavedServerRegistry.Available(it) }
        .retryWhen { error, _ ->
            if (error !is IOException) return@retryWhen false
            Log.e("SavedServerRegistry", "Unable to read saved servers", IOException(error.javaClass.simpleName))
            emit(SavedServerRegistry.Unavailable)
            generation = retries.first { it != generation }
            true
        })
}
