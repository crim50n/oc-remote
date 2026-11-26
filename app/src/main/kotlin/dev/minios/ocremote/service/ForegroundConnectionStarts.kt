package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.*

internal const val CONFIGURATION_ADMISSION_TIMEOUT_MS = 15_000L

internal fun exactSavedConnectionById(serverId: String, saved: Collection<ServerConfig>): ServerConfig? =
    serverId.takeIf { it.isNotBlank() }?.let { id ->
        saved.singleOrNull { it.id == id }?.takeIf { DistributionPolicy.allowsTransport(it.url) }
    }

internal fun exactSavedConnectionOwner(requested: ServerConfig, saved: Collection<ServerConfig>): ServerConfig? =
    exactSavedConnectionById(requested.id, saved)?.takeIf { current ->
        requested.localConnectionRevision == current.localConnectionRevision &&
            ServerConnection.from(current.url, current.username, current.password) ==
            ServerConnection.from(requested.url, requested.username, requested.password)
    }

/** Acknowledge synchronously, then resolve against the current configuration under the service lock.
 * Pending admissions count as work; a rejected/older start cannot tear down another connection/start.
 */
internal class ForegroundConnectionStarts(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val acknowledge: () -> Unit,
    private val awaitConfigurations: suspend () -> Unit,
    private val accept: (ServerConfig) -> Unit,
    private val stopIfIdle: () -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val configurationTimeoutMs: Long = CONFIGURATION_ADMISSION_TIMEOUT_MS,
) {
    private val pending = mutableMapOf<Job, String?>()

    fun start(requested: ServerConfig?, afterConfiguration: suspend () -> Unit = {}) =
        enqueue(requested?.id) {
            afterConfiguration()
            requested
        }

    fun startSaved(
        serverId: String,
        onFinished: () -> Unit = {},
        resolve: suspend (String) -> ServerConfig?,
    ) = enqueue(serverId, onFinished) { resolve(serverId)?.takeIf { it.id == serverId } }

    private fun enqueue(
        serverId: String?,
        onFinished: () -> Unit = {},
        resolve: suspend () -> ServerConfig?,
    ) = synchronized(lock) {
        acknowledge()
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (serverId == null || serverId.isNotBlank()) {
                    val requested = withTimeout(configurationTimeoutMs) {
                        awaitConfigurations()
                        resolve()
                    }
                    synchronized(lock) {
                        ensureActive()
                        requested?.let(accept)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                onFailure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(e)
            } finally {
                synchronized(lock) {
                    pending.remove(job)
                    if (pending.isEmpty()) stopIfIdle()
                }
            }
        }
        pending[job] = serverId
        // Also completes the requester when a lazy admission is canceled before its body starts.
        job.invokeOnCompletion { onFinished() }
        job.start()
        Unit
    }

    fun cancelPending(serverId: String? = null) = synchronized(lock) {
        val retired = pending.filterValues { serverId == null || it == serverId }.keys.toList()
        retired.forEach { pending.remove(it); it.cancel() }
    }

    fun finishIfIdle() = synchronized(lock) { if (pending.isEmpty()) stopIfIdle() }
}
