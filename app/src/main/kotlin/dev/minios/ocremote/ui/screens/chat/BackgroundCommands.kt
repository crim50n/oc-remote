package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.BackgroundCommandsApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.ServerShellJob

internal data class BackgroundCommandKey(val sessionId: String, val shellId: String, val started: Long) {
    val saveableKey get() = "${sessionId.length}:$sessionId${shellId.length}:$shellId:$started"
}
internal val BackgroundCommand.key get() = BackgroundCommandKey(sessionId, shellId, started)

internal enum class BackgroundCommandStatus { RUNNING, COMPLETED, SUCCEEDED, FAILED, CANCELLED, UNKNOWN }

internal data class BackgroundCommandItem(
    val job: BackgroundCommand,
    val observed: Boolean = true,
    val shell: ServerShellJob? = null,
) {
    val status: BackgroundCommandStatus get() = when {
        shell?.status == "exited" -> when {
            shell.exit == null -> BackgroundCommandStatus.COMPLETED
            shell.exit == 0.0 -> BackgroundCommandStatus.SUCCEEDED
            else -> BackgroundCommandStatus.FAILED
        }
        shell?.status == "timeout" -> BackgroundCommandStatus.FAILED
        shell?.status == "killed" -> BackgroundCommandStatus.CANCELLED
        !observed -> BackgroundCommandStatus.UNKNOWN
        job.status == "running" && job.completed == null -> BackgroundCommandStatus.RUNNING
        job.status == "completed" -> BackgroundCommandStatus.COMPLETED
        job.status == "error" -> BackgroundCommandStatus.FAILED
        job.status == "cancelled" -> BackgroundCommandStatus.CANCELLED
        else -> BackgroundCommandStatus.UNKNOWN
    }
}

internal data class BackgroundCommandsBinding(
    val serverId: String,
    val parentSessionId: String,
    val connection: ServerConnection,
    val configurationRevision: Long,
    val directory: String,
)

internal data class BackgroundCommandsState(
    val items: List<BackgroundCommandItem> = emptyList(),
    val supported: Boolean? = null,
    val connected: Boolean = false,
    val refreshing: Boolean = false,
    val refreshFailed: Boolean = false,
    val open: Boolean = false,
    val selected: BackgroundCommandKey? = null,
    val detailLoading: Boolean = false,
    val outputUnavailable: Boolean = false,
    val output: ServerShellJob.Output? = null,
    val outputStart: Long = 0,
    val previousCursors: List<Long> = emptyList(),
) {
    val runningCount get() = if (connected && supported == true) items.count {
        it.status == BackgroundCommandStatus.RUNNING
    } else 0
}

/** Foreground/retry presentation keeps priority, without disguising commands as subagents. */
internal fun showBackgroundCommandActivity(sessionLoaded: Boolean, terminalMode: Boolean,
    foreground: Boolean, state: BackgroundCommandsState): Boolean =
    sessionLoaded && !terminalMode && !foreground && state.runningCount > 0

/** Missing jobs are not a completion event. Keep a bounded recent history with unknown status. */
internal fun mergeBackgroundCommands(previous: List<BackgroundCommandItem>, jobs: List<BackgroundCommand>) =
    jobs.distinctBy { it.key }.map { job ->
        BackgroundCommandItem(job, shell = previous.firstOrNull { it.job.key == job.key }?.shell)
    } + previous.filter { old -> jobs.none { it.key == old.job.key } }
        .sortedByDescending { it.job.started }.take(64).map { it.copy(observed = false) }

internal interface BackgroundCommandsBackend {
    suspend fun list(binding: BackgroundCommandsBinding): List<BackgroundCommand>?
    suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand): BackgroundCommandsApi.Target
    suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
        cursor: Long): ServerShellJob.Output
}

internal class ServerBackgroundCommandsBackend(private val api: BackgroundCommandsApi) : BackgroundCommandsBackend {
    override suspend fun list(binding: BackgroundCommandsBinding) =
        api.list(binding.connection, binding.parentSessionId)
    override suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand) =
        api.resolve(binding.connection, binding.parentSessionId, job)
    override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target, cursor: Long) =
        api.output(binding.connection, target, cursor)
}
