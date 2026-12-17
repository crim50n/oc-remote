package dev.minios.ocremote.service

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Push changes survive an ordinary SSE service teardown. Preserve the order of operations for
 * each ID (including an edit's unregister followed by Connect), without blocking other profiles.
 */
@Singleton
internal class ConnectionPushOperations @Inject constructor(private val push: PushTransport) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()

    fun sync(server: ServerConfig) = enqueue(server.id) { push.sync(server) }

    fun disconnect(serverId: String, onDropped: () -> Unit) = enqueue(serverId) {
        push.disconnect(serverId)
        onDropped()
    }

    @Synchronized
    private fun enqueue(serverId: String, operation: suspend () -> Unit) {
        val previous = jobs[serverId]
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Registration failures leave the SSE fallback in place.
                Log.e("ConnectionPush", "Could not update push registration", IllegalStateException(e.javaClass.simpleName))
            }
        }
        jobs[serverId] = job
        job.invokeOnCompletion { synchronized(this) { jobs.remove(serverId, job) } }
        job.start()
    }
}
