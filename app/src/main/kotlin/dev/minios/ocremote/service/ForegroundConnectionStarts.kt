package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.*

internal fun exactSavedConnectionOwner(requested: ServerConfig, saved: Collection<ServerConfig>): ServerConfig? =
    saved.firstOrNull { current ->
        requested.id.isNotBlank() && current.id == requested.id &&
            // Navigation serializes an absent password as an empty Intent string.
            ServerConnection.from(current.url, current.username, current.password.orEmpty()) ==
            ServerConnection.from(requested.url, requested.username, requested.password.orEmpty()) &&
            DistributionPolicy.allowsTransport(current.url)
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
    private val configurationTimeoutMs: Long = 15_000,
) {
    private val pending = mutableMapOf<Job, String?>()

    fun start(requested: ServerConfig?, afterConfiguration: suspend () -> Unit = {}) = synchronized(lock) {
        acknowledge()
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (requested == null || requested.id.isNotBlank()) {
                    withTimeout(configurationTimeoutMs) {
                        awaitConfigurations()
                        afterConfiguration()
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
        pending[job] = requested?.id
        job.start()
        Unit
    }

    fun cancelPending(serverId: String? = null) = synchronized(lock) {
        val retired = pending.filterValues { serverId == null || it == serverId }.keys.toList()
        retired.forEach { pending.remove(it); it.cancel() }
    }

    fun finishIfIdle() = synchronized(lock) { if (pending.isEmpty()) stopIfIdle() }
}
